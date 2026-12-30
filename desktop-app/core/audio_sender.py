"""Cross-platform low-latency UDP audio sender (`audio_out`).

- Linux  : PipeWire/PulseAudio monitor capture via `parec` (preferred) or `pw-record`.
- Windows: WASAPI loopback capture via `PyAudioWPatch` (preferred) or `soundcard`.
"""

from __future__ import annotations

import hashlib
import os
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from typing import Callable, Optional

SAMPLE_RATE = 48_000
CHANNELS = 2
BYTES_PER_SAMPLE = 2
FRAME_BYTES = CHANNELS * BYTES_PER_SAMPLE  # 4 bytes
BYTES_PER_MS = (SAMPLE_RATE * FRAME_BYTES) // 1000  # 192 bytes/ms
MAX_UDP_PAYLOAD_BYTES = 1400
HEADER_STRUCT = struct.Struct(">8sII")
AUDIO_TAG_LEN = 8


def derive_audio_session_tag(session_token: str) -> bytes:
    return hashlib.sha256(f"hb-audio:{session_token}".encode("utf-8")).digest()[:AUDIO_TAG_LEN]


def list_audio_loopback_devices() -> tuple[list[tuple[str, str]], Optional[str]]:
    """Return ([(id, label), ...], notice_or_none)."""
    if sys.platform == "win32":
        try:
            import pyaudiowpatch as pyaudio  # type: ignore

            pa = pyaudio.PyAudio()
            devices: list[tuple[str, str]] = []
            try:
                wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
                default_idx = wasapi.get("defaultOutputDevice", -1)
                default_name = pa.get_device_info_by_index(default_idx)["name"] if default_idx >= 0 else ""
                for dev in pa.get_loopback_device_info_generator():
                    label = dev["name"]
                    if default_name and default_name in label:
                        label = f"{label} (default)"
                    devices.append((str(dev["index"]), label))
            finally:
                pa.terminate()
            if devices:
                return devices, None
            return [], "No WASAPI loopback devices found."
        except ImportError:
            return [], "Install PyAudioWPatch on Windows for system audio loopback: pip install PyAudioWPatch"
        except Exception as exc:
            return [], f"Windows audio enumeration error: {exc}"

    # Linux (PipeWire / PulseAudio)
    if not shutil.which("pactl"):
        return [], "Install `libpulse` and `pipewire-pulse` to list monitor sources."
    try:
        default_sink = subprocess.check_output(
            ["pactl", "get-default-sink"], text=True, stderr=subprocess.DEVNULL
        ).strip()
    except (OSError, subprocess.CalledProcessError):
        default_sink = ""
    try:
        out = subprocess.check_output(
            ["pactl", "list", "short", "sources"], text=True, stderr=subprocess.DEVNULL
        )
    except (OSError, subprocess.CalledProcessError):
        return [], "PipeWire/PulseAudio is not running."
    devices = []
    for line in out.splitlines():
        cols = line.split("\t")
        if len(cols) >= 2 and cols[1].endswith(".monitor"):
            name = cols[1]
            label = f"{name} (default)" if default_sink and name == f"{default_sink}.monitor" else name
            devices.append((name, label))
    devices.sort(key=lambda item: (0 if "(default)" in item[1] else 1, item[1]))
    return devices, None if devices else "No monitor sources found."


class AudioOutSender:
    """Streams raw 48 kHz s16le stereo PCM over UDP in single-MTU chunks."""

    def __init__(
        self,
        on_stats: Callable[[int, int, float, str], None],
        on_error: Callable[[str], None],
    ) -> None:
        self._on_stats = on_stats
        self._on_error = on_error
        self._stop_event = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._proc: Optional[subprocess.Popen[bytes]] = None
        self._udp_sock: Optional[socket.socket] = None

    @property
    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(
        self,
        host: str,
        udp_port: int,
        session_token: str,
        device_id: str,
        chunk_ms: int = 5,
        capture_latency_ms: int = 10,
    ) -> None:
        self.stop()
        self._stop_event.clear()
        max_chunk = (MAX_UDP_PAYLOAD_BYTES - HEADER_STRUCT.size) // BYTES_PER_MS
        safe_chunk_ms = max(2, min(chunk_ms, max_chunk))
        tag = derive_audio_session_tag(session_token)

        target = self._run_windows if sys.platform == "win32" else self._run_linux
        self._thread = threading.Thread(
            target=target,
            args=(host, udp_port, tag, device_id, safe_chunk_ms, max(5, capture_latency_ms)),
            daemon=True,
        )
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if self._proc is not None and self._proc.poll() is None:
            self._proc.terminate()
            try:
                self._proc.wait(timeout=1.0)
            except subprocess.TimeoutExpired:
                self._proc.kill()
        self._proc = None
        if self._udp_sock is not None:
            try:
                self._udp_sock.close()
            except OSError:
                pass
        self._udp_sock = None
        self._on_stats(0, 0, 0.0, "Stopped")

    def _run_linux(
        self,
        host: str,
        udp_port: int,
        tag: bytes,
        device_id: str,
        chunk_ms: int,
        capture_latency_ms: int,
    ) -> None:
        sink = device_id
        if not sink:
            devs, err = list_audio_loopback_devices()
            if not devs:
                self._on_error(err or "No Linux monitor source found.")
                return
            sink = devs[0][0]

        if shutil.which("parec"):
            cmd = [
                "parec",
                f"--device={sink}",
                "--format=s16le",
                f"--rate={SAMPLE_RATE}",
                f"--channels={CHANNELS}",
                f"--latency-msec={capture_latency_ms}",
                f"--process-time-msec={chunk_ms}",
                "--raw",
            ]
        elif shutil.which("pw-record"):
            target = sink[: -len(".monitor")] if sink.endswith(".monitor") else sink
            cmd = [
                "pw-record",
                "--raw",
                "--format=s16",
                f"--rate={SAMPLE_RATE}",
                f"--channels={CHANNELS}",
                f"--latency={capture_latency_ms}ms",
                f"--target={target}",
                "-P", "stream.capture.sink=true",
                "-",
            ]
        else:
            self._on_error("Neither `parec` nor `pw-record` found. Install `libpulse` and `pipewire-pulse`.")
            return

        try:
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
            self._proc = proc
            assert proc.stdout is not None
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 128 * 1024)
            except OSError:
                pass
            self._udp_sock = sock

            chunk_bytes = chunk_ms * BYTES_PER_MS
            fd = proc.stdout.fileno()
            seq = 0
            start_mono = time.monotonic()
            last_stats = start_mono
            last_send: Optional[float] = None
            max_gap = 0.0
            pkts = 0
            win_bytes = 0

            while not self._stop_event.is_set():
                buf = bytearray()
                while len(buf) < chunk_bytes and not self._stop_event.is_set():
                    part = os.read(fd, chunk_bytes - len(buf))
                    if not part:
                        if not self._stop_event.is_set():
                            self._on_error("Audio capture stream ended.")
                        return
                    buf.extend(part)
                if len(buf) < chunk_bytes:
                    break

                now = time.monotonic()
                if last_send is not None:
                    max_gap = max(max_gap, (now - last_send) * 1000.0)
                last_send = now

                ts_ms = int((now - start_mono) * 1000) & 0xFFFFFFFF
                sock.sendto(HEADER_STRUCT.pack(tag, seq & 0xFFFFFFFF, ts_ms) + bytes(buf), (host, udp_port))
                seq = (seq + 1) & 0xFFFFFFFF
                pkts += 1
                win_bytes += len(buf)

                elapsed = now - last_stats
                if elapsed >= 1.0:
                    kbps = int((win_bytes * 8) / (elapsed * 1000))
                    self._on_stats(pkts, kbps, max_gap, "Streaming")
                    pkts = 0
                    win_bytes = 0
                    max_gap = 0.0
                    last_stats = now
        except Exception as exc:
            if not self._stop_event.is_set():
                self._on_error(str(exc))
        finally:
            self.stop()

    def _run_windows(
        self,
        host: str,
        udp_port: int,
        tag: bytes,
        device_id: str,
        chunk_ms: int,
        _capture_latency_ms: int,
    ) -> None:
        try:
            import pyaudiowpatch as pyaudio  # type: ignore
        except ImportError:
            self._on_error("Missing PyAudioWPatch. Run: pip install PyAudioWPatch")
            return

        pa = pyaudio.PyAudio()
        stream = None
        try:
            if device_id.isdigit():
                dev_info = pa.get_device_info_by_index(int(device_id))
            else:
                wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
                default_out = pa.get_device_info_by_index(wasapi["defaultOutputDevice"])
                dev_info = next(
                    (d for d in pa.get_loopback_device_info_generator() if default_out["name"] in d["name"]),
                    None,
                )
            if not dev_info:
                self._on_error("No WASAPI loopback device available.")
                return

            frames_per_chunk = (SAMPLE_RATE * chunk_ms) // 1000
            stream = pa.open(
                format=pyaudio.paInt16,
                channels=min(CHANNELS, int(dev_info.get("maxInputChannels", 2))),
                rate=SAMPLE_RATE,
                frames_per_buffer=frames_per_chunk,
                input=True,
                input_device_index=int(dev_info["index"]),
            )
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self._udp_sock = sock

            seq = 0
            start_mono = time.monotonic()
            last_stats = start_mono
            last_send: Optional[float] = None
            max_gap = 0.0
            pkts = 0
            win_bytes = 0

            while not self._stop_event.is_set():
                data = stream.read(frames_per_chunk, exception_on_overflow=False)
                now = time.monotonic()
                if last_send is not None:
                    max_gap = max(max_gap, (now - last_send) * 1000.0)
                last_send = now

                ts_ms = int((now - start_mono) * 1000) & 0xFFFFFFFF
                sock.sendto(HEADER_STRUCT.pack(tag, seq & 0xFFFFFFFF, ts_ms) + data, (host, udp_port))
                seq = (seq + 1) & 0xFFFFFFFF
                pkts += 1
                win_bytes += len(data)

                elapsed = now - last_stats
                if elapsed >= 1.0:
                    kbps = int((win_bytes * 8) / (elapsed * 1000))
                    self._on_stats(pkts, kbps, max_gap, "Streaming")
                    pkts = 0
                    win_bytes = 0
                    max_gap = 0.0
                    last_stats = now
        except Exception as exc:
            if not self._stop_event.is_set():
                self._on_error(str(exc))
        finally:
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass
            pa.terminate()
            self.stop()

