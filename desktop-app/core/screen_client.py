"""Cross-platform scrcpy launcher and Standalone H.264 TCP stream decoder."""

from __future__ import annotations

import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from typing import Callable, Optional

FRAME_HEADER_STRUCT = struct.Struct(">IIQ")


def _creation_flags() -> int:
    if sys.platform == "win32":
        return getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
    return 0


def probe_h264_dimensions(h264_bytes: bytes) -> tuple[int, int]:
    ffprobe = shutil.which("ffprobe")
    if not ffprobe:
        return 720, 1600
    try:
        proc = subprocess.run(
            [
                ffprobe,
                "-v", "error",
                "-f", "h264",
                "-select_streams", "v:0",
                "-show_entries", "stream=width,height",
                "-of", "csv=p=0:s=x",
                "pipe:0",
            ],
            input=h264_bytes,
            capture_output=True,
            timeout=3.0,
            creationflags=_creation_flags(),
        )
        text = proc.stdout.decode("utf-8", errors="ignore").strip()
        if "x" in text:
            w_s, h_s = text.splitlines()[0].split("x", 1)
            w, h = int(w_s), int(h_s)
            if w > 0 and h > 0:
                return w, h
    except Exception:
        pass
    return 720, 1600


def recv_exact(sock: socket.socket, n: int, stop_event: threading.Event) -> Optional[bytes]:
    buf = bytearray()
    while len(buf) < n and not stop_event.is_set():
        try:
            chunk = sock.recv(n - len(buf))
        except socket.timeout:
            continue
        except OSError:
            return None
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf) if len(buf) == n else None


class ScrcpyRunner:
    """Manages a background `scrcpy` process with no console popup on Windows."""

    def __init__(self, on_exit: Callable[[int], None]) -> None:
        self._on_exit = on_exit
        self._proc: Optional[subprocess.Popen[bytes]] = None
        self._stop_event = threading.Event()

    @property
    def is_running(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def start(self, serial: str, with_audio: bool = False) -> bool:
        self.stop()
        scrcpy = shutil.which("scrcpy")
        if not scrcpy:
            return False
        cmd = [
            scrcpy,
            f"--serial={serial}",
            "--window-title=HotspotBridge (scrcpy)",
            "--mouse=uhid",
            "--keyboard=uhid",
        ]
        if not with_audio:
            cmd.append("--no-audio")
        self._stop_event.clear()
        self._proc = subprocess.Popen(
            cmd,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=_creation_flags(),
        )
        threading.Thread(target=self._watch, args=(self._proc,), daemon=True).start()
        return True

    def stop(self) -> None:
        self._stop_event.set()
        proc = self._proc
        self._proc = None
        if proc is not None and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                proc.kill()

    def _watch(self, proc: subprocess.Popen[bytes]) -> None:
        code = proc.wait()
        if not self._stop_event.is_set():
            self._on_exit(code)


class H264StreamReceiver:
    """Connects to token-gated H.264 TCP stream and decodes RGB24 frames via ffmpeg."""

    def __init__(
        self,
        on_frame: Callable[[bytes, int, int], None],
        on_status: Callable[[str], None],
        on_closed: Callable[[str], None],
    ) -> None:
        self._on_frame = on_frame
        self._on_status = on_status
        self._on_closed = on_closed
        self._stop_event = threading.Event()
        self._sock: Optional[socket.socket] = None
        self._ff: Optional[subprocess.Popen[bytes]] = None
        self._thread: Optional[threading.Thread] = None

    @property
    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(self, host: str, port: int, session_token: str) -> None:
        self.stop()
        self._stop_event.clear()
        self._thread = threading.Thread(
            target=self._run,
            args=(host, port, session_token),
            daemon=True,
        )
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
        self._sock = None
        if self._ff is not None and self._ff.poll() is None:
            self._ff.terminate()
            try:
                self._ff.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                self._ff.kill()
        self._ff = None

    def _run(self, host: str, port: int, session_token: str) -> None:
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            self._on_closed("`ffmpeg` not found on PATH.")
            return

        self._on_status(f"Connecting to H.264 stream {host}:{port}…")
        sock: Optional[socket.socket] = None
        deadline = time.monotonic() + 6.0
        last_err: Optional[Exception] = None
        while time.monotonic() < deadline and not self._stop_event.is_set():
            try:
                candidate = socket.create_connection((host, port), timeout=2.0)
                candidate.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock = candidate
                break
            except OSError as exc:
                last_err = exc
                time.sleep(0.25)

        if sock is None:
            self._on_closed(f"Stream connect failed: {last_err}")
            return

        self._sock = sock
        try:
            auth_line = (json.dumps({"type": "screen_auth", "session_token": session_token}) + "\n").encode("utf-8")
            sock.sendall(auth_line)
            sock.settimeout(0.5)

            # Collect initial SPS/PPS + first IDR keyframe so ffprobe detects the EXACT phone resolution.
            init_chunks: list[bytes] = []
            for _ in range(3):
                hdr = recv_exact(sock, FRAME_HEADER_STRUCT.size, self._stop_event)
                if not hdr:
                    break
                pkt_len, pkt_flags, _pts = FRAME_HEADER_STRUCT.unpack(hdr)
                if pkt_len <= 0 or pkt_len > 8 * 1024 * 1024:
                    break
                pkt = recv_exact(sock, pkt_len, self._stop_event)
                if not pkt:
                    break
                init_chunks.append(pkt)
                # Stop collecting once we have at least one non-config frame (IDR/P-frame)
                if (pkt_flags & 1) == 0:
                    break

            if not init_chunks:
                self._on_closed("Stream closed before first frame.")
                return

            first_payload = b"".join(init_chunks)
            width, height = probe_h264_dimensions(first_payload)
            frame_bytes = width * height * 3
            self._on_status(f"Streaming {width}×{height}")

            ff = subprocess.Popen(
                [
                    ffmpeg,
                    "-loglevel", "error",
                    "-fflags", "nobuffer",
                    "-flags", "low_delay",
                    "-flags2", "fast",
                    "-threads", "1",
                    "-f", "h264",
                    "-i", "pipe:0",
                    "-vf", f"scale={width}:{height}:flags=fast_bilinear",
                    "-f", "rawvideo",
                    "-pix_fmt", "rgb24",
                    "-flush_packets", "1",
                    "pipe:1",
                ],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                bufsize=0,
                creationflags=_creation_flags(),
            )
            self._ff = ff
            assert ff.stdin is not None and ff.stdout is not None

            def pump_input() -> None:
                try:
                    ff.stdin.write(first_payload)
                    while not self._stop_event.is_set():
                        hdr = recv_exact(sock, FRAME_HEADER_STRUCT.size, self._stop_event)
                        if not hdr:
                            break
                        length, _f, _p = FRAME_HEADER_STRUCT.unpack(hdr)
                        if length <= 0 or length > 8 * 1024 * 1024:
                            break
                        payload = recv_exact(sock, length, self._stop_event)
                        if not payload:
                            break
                        ff.stdin.write(payload)
                except OSError:
                    pass
                finally:
                    try:
                        ff.stdin.close()
                    except OSError:
                        pass

            threading.Thread(target=pump_input, daemon=True).start()

            fd = ff.stdout.fileno()
            while not self._stop_event.is_set():
                buf = bytearray()
                while len(buf) < frame_bytes and not self._stop_event.is_set():
                    part = os.read(fd, frame_bytes - len(buf))
                    if not part:
                        if not self._stop_event.is_set():
                            self._on_closed("H.264 stream ended.")
                        return
                    buf.extend(part)
                if len(buf) == frame_bytes:
                    self._on_frame(bytes(buf), width, height)
        except Exception as exc:
            if not self._stop_event.is_set():
                self._on_closed(str(exc))
        finally:
            self.stop()

