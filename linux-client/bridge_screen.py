#!/usr/bin/env python3
"""HotspotBridge Arch Linux dual-mode screen viewer & input controller (`screen_control`).

Reuses the exact same TLS + SHA-256 certificate pinning + PIN/password + manual
on-phone approval flow as `bridge_audio.py`.

Modes (`--mode`):
  - auto (default): Use scrcpy/ADB if scrcpy is installed AND an ADB device matches
                    the phone IP; otherwise fall back to Standalone mode.
  - scrcpy        : Require scrcpy/ADB (lowest latency, 60 fps, full input).
  - standalone    : Require MediaProjection + MediaCodec H.264 TCP stream +
                    AccessibilityService input over TLS (works hotspot-only).

Revoking the device, toggling off `screen_control`, or stopping HotspotBridge on
Android immediately terminates scrcpy / the Standalone H.264 viewer and input forwarding.
"""

from __future__ import annotations

import argparse
import getpass
import json
import os
import re
import shutil
import signal
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Optional

# Reuse TLS/auth/network helpers from sibling bridge_audio.py to avoid duplication.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import bridge_audio as hb_common  # noqa: E402

FRAME_HEADER_STRUCT = struct.Struct(">IIQ")  # payload_len, flags, pts_us
FLAG_CONFIG = 1
FLAG_KEYFRAME = 2
DEFAULT_SCREEN_PORT = 5006


def find_matching_adb_serial(target_ip: str) -> Optional[str]:
    """Find an authorized ADB device serial matching target_ip via `adb devices` or mDNS."""
    if not shutil.which("adb"):
        return None
    try:
        out = subprocess.check_output(
            ["adb", "devices"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=3.0,
        )
    except (OSError, subprocess.SubprocessError):
        return None

    online_serials: list[str] = []
    for line in out.splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            online_serials.append(parts[0])

    # Direct IP:PORT match (e.g., 192.168.43.1:5555)
    for serial in online_serials:
        if serial.startswith(f"{target_ip}:") or serial == target_ip:
            return serial

    # Wireless Debugging mDNS service match (e.g., _adb-tls-connect._tcp)
    try:
        mdns_out = subprocess.check_output(
            ["adb", "mdns", "services"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=3.0,
        )
        for line in mdns_out.splitlines():
            if target_ip in line and "_adb-tls-connect._tcp" in line:
                service_name = line.split()[0]
                for serial in online_serials:
                    if service_name in serial:
                        return serial
                # Try matching host:port from mDNS line
                m = re.search(rf"({re.escape(target_ip)}:\d+)", line)
                if m:
                    return m.group(1)
    except (OSError, subprocess.SubprocessError):
        pass

    return None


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


def probe_h264_dimensions(sps_bytes: bytes) -> tuple[int, int]:
    """Use ffprobe to detect initial H.264 stream dimensions, falling back to 720x1280."""
    if not shutil.which("ffprobe"):
        return 720, 1280
    try:
        proc = subprocess.run(
            [
                "ffprobe",
                "-v", "error",
                "-f", "h264",
                "-select_streams", "v:0",
                "-show_entries", "stream=width,height",
                "-of", "csv=p=0:s=x",
                "pipe:0",
            ],
            input=sps_bytes,
            capture_output=True,
            timeout=2.0,
        )
        text = proc.stdout.decode("utf-8", errors="ignore").strip()
        if "x" in text:
            w_str, h_str = text.splitlines()[0].split("x", 1)
            w, h = int(w_str), int(h_str)
            if w > 0 and h > 0:
                return w, h
    except Exception:
        pass
    return 720, 1280


def send_input_event(
    ctrl: hb_common.ControlReader,
    session_token: str,
    event_payload: dict,
) -> bool:
    payload = {"action": "input", **event_payload}
    return ctrl.send_json(
        {
            "type": "module_control",
            "session_token": session_token,
            "module_id": "screen_control",
            "payload": payload,
        }
    )


def run_scrcpy_session(
    serial: str,
    stop_event: threading.Event,
    screen_enabled: threading.Event,
    with_audio: bool,
) -> int:
    cmd = ["scrcpy", f"--serial={serial}", "--window-title=HotspotBridge (scrcpy)"]
    if not with_audio:
        cmd.append("--no-audio")

    print(f"[screen] Launching scrcpy: {' '.join(cmd)}")
    proc = subprocess.Popen(cmd)
    try:
        while not stop_event.is_set() and screen_enabled.is_set():
            if proc.poll() is not None:
                return proc.returncode or 0
            time.sleep(0.15)
        return 0
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                proc.kill()


def run_standalone_ffplay(
    stream_sock: socket.socket,
    stop_event: threading.Event,
    screen_enabled: threading.Event,
) -> int:
    if not shutil.which("ffplay"):
        print("[error] `ffplay` not found. Install `ffmpeg` (and `python-pygame` for interactive input).", file=sys.stderr)
        return 1
    cmd = [
        "ffplay",
        "-fflags", "nobuffer",
        "-flags", "low_delay",
        "-framedrop",
        "-f", "h264",
        "-window_title", "HotspotBridge (Standalone view-only)",
        "-",
    ]
    print("[screen] Launching ffplay (view-only fallback; install `python-pygame` for touch/keyboard control)")
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stderr=subprocess.DEVNULL)
    assert proc.stdin is not None
    try:
        stream_sock.settimeout(0.5)
        while not stop_event.is_set() and screen_enabled.is_set() and proc.poll() is None:
            hdr = recv_exact(stream_sock, FRAME_HEADER_STRUCT.size, stop_event)
            if hdr is None:
                break
            length, _flags, _pts = FRAME_HEADER_STRUCT.unpack(hdr)
            if length <= 0 or length > 8 * 1024 * 1024:
                break
            payload = recv_exact(stream_sock, length, stop_event)
            if payload is None:
                break
            try:
                proc.stdin.write(payload)
                proc.stdin.flush()
            except OSError:
                break
        return 0
    finally:
        try:
            proc.stdin.close()
        except OSError:
            pass
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                proc.kill()


def run_standalone_pygame(
    stream_sock: socket.socket,
    ctrl: hb_common.ControlReader,
    session_token: str,
    stop_event: threading.Event,
    screen_enabled: threading.Event,
) -> int:
    import pygame  # type: ignore

    if not shutil.which("ffmpeg"):
        print("[error] `ffmpeg` not found. Install with: sudo pacman -S ffmpeg", file=sys.stderr)
        return 1

    stream_sock.settimeout(0.5)
    # Wait for first frame (typically SPS/PPS config) to detect resolution.
    first_hdr = recv_exact(stream_sock, FRAME_HEADER_STRUCT.size, stop_event)
    if not first_hdr:
        print("[error] Stream closed before first H.264 frame.", file=sys.stderr)
        return 1
    first_len, _first_flags, _first_pts = FRAME_HEADER_STRUCT.unpack(first_hdr)
    first_payload = recv_exact(stream_sock, first_len, stop_event)
    if not first_payload:
        return 1

    width, height = probe_h264_dimensions(first_payload)
    print(f"[screen] Standalone H.264 viewer started ({width}x{height})")

    # Fit comfortably inside desktop height while keeping aspect ratio.
    scale = min(1.0, 900.0 / max(height, 1))
    win_w, win_h = max(320, int(width * scale)), max(320, int(height * scale))

    ffmpeg_cmd = [
        "ffmpeg",
        "-loglevel", "error",
        "-fflags", "nobuffer",
        "-flags", "low_delay",
        "-f", "h264",
        "-i", "pipe:0",
        "-f", "rawvideo",
        "-pix_fmt", "rgb24",
        "pipe:1",
    ]
    ff = subprocess.Popen(
        ffmpeg_cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        bufsize=0,
    )
    assert ff.stdin is not None and ff.stdout is not None

    frame_size = width * height * 3
    latest_frame_lock = threading.Lock()
    latest_frame: list[Optional[bytes]] = [None]

    def socket_to_ffmpeg() -> None:
        try:
            ff.stdin.write(first_payload)
            while not stop_event.is_set() and screen_enabled.is_set():
                hdr = recv_exact(stream_sock, FRAME_HEADER_STRUCT.size, stop_event)
                if hdr is None:
                    break
                length, _flags, _pts = FRAME_HEADER_STRUCT.unpack(hdr)
                if length <= 0 or length > 8 * 1024 * 1024:
                    break
                payload = recv_exact(stream_sock, length, stop_event)
                if payload is None:
                    break
                ff.stdin.write(payload)
        except OSError:
            pass
        finally:
            try:
                ff.stdin.close()
            except OSError:
                pass
            stop_event.set()

    def ffmpeg_to_frames() -> None:
        fd = ff.stdout.fileno()
        try:
            while not stop_event.is_set():
                buf = bytearray()
                while len(buf) < frame_size and not stop_event.is_set():
                    chunk = os.read(fd, frame_size - len(buf))
                    if not chunk:
                        return
                    buf.extend(chunk)
                if len(buf) == frame_size:
                    with latest_frame_lock:
                        latest_frame[0] = bytes(buf)
        except OSError:
            pass

    threading.Thread(target=socket_to_ffmpeg, daemon=True).start()
    threading.Thread(target=ffmpeg_to_frames, daemon=True).start()

    pygame.init()
    pygame.display.set_caption("HotspotBridge (Standalone) — Esc=Back, Alt+H=Home, Alt+R=Recents")
    screen = pygame.display.set_mode((win_w, win_h), pygame.RESIZABLE)
    clock = pygame.time.Clock()

    drag_start: Optional[tuple[float, float, float]] = None

    def to_norm(pos: tuple[int, int]) -> tuple[float, float]:
        cw, ch = screen.get_size()
        nx = max(0.0, min(1.0, pos[0] / max(cw, 1)))
        ny = max(0.0, min(1.0, pos[1] / max(ch, 1)))
        return nx, ny

    try:
        while not stop_event.is_set() and screen_enabled.is_set():
            for ev in pygame.event.get():
                if ev.type == pygame.QUIT:
                    stop_event.set()
                    break
                if ev.type == pygame.MOUSEBUTTONDOWN:
                    if ev.button == 1:
                        nx, ny = to_norm(ev.pos)
                        drag_start = (nx, ny, time.monotonic())
                    elif ev.button == 3:
                        send_input_event(ctrl, session_token, {"event": "global_action", "name": "back"})
                    elif ev.button == 4:  # scroll up -> swipe down
                        send_input_event(
                            ctrl, session_token,
                            {"event": "swipe", "x1": 0.5, "y1": 0.35, "x2": 0.5, "y2": 0.70, "duration_ms": 180},
                        )
                    elif ev.button == 5:  # scroll down -> swipe up
                        send_input_event(
                            ctrl, session_token,
                            {"event": "swipe", "x1": 0.5, "y1": 0.70, "x2": 0.5, "y2": 0.35, "duration_ms": 180},
                        )
                elif ev.type == pygame.MOUSEBUTTONUP and ev.button == 1 and drag_start is not None:
                    x1, y1, t0 = drag_start
                    x2, y2 = to_norm(ev.pos)
                    drag_start = None
                    dist = ((x2 - x1) ** 2 + (y2 - y1) ** 2) ** 0.5
                    if dist < 0.02:
                        send_input_event(ctrl, session_token, {"event": "tap", "x": x2, "y": y2})
                    else:
                        dur = int(max(60, min(1200, (time.monotonic() - t0) * 1000)))
                        send_input_event(
                            ctrl, session_token,
                            {"event": "swipe", "x1": x1, "y1": y1, "x2": x2, "y2": y2, "duration_ms": dur},
                        )
                elif ev.type == pygame.KEYDOWN:
                    mods = pygame.key.get_mods()
                    if ev.key == pygame.K_ESCAPE:
                        send_input_event(ctrl, session_token, {"event": "global_action", "name": "back"})
                    elif (mods & pygame.KMOD_ALT) and ev.key == pygame.K_h:
                        send_input_event(ctrl, session_token, {"event": "global_action", "name": "home"})
                    elif (mods & pygame.KMOD_ALT) and ev.key == pygame.K_r:
                        send_input_event(ctrl, session_token, {"event": "global_action", "name": "recents"})
                    elif (mods & pygame.KMOD_ALT) and ev.key == pygame.K_n:
                        send_input_event(ctrl, session_token, {"event": "global_action", "name": "notifications"})
                    elif ev.key == pygame.K_RETURN:
                        send_input_event(ctrl, session_token, {"event": "text", "value": "\n"})
                    elif ev.unicode and ev.unicode.isprintable():
                        send_input_event(ctrl, session_token, {"event": "text", "value": ev.unicode})

            with latest_frame_lock:
                frame = latest_frame[0]
            if frame is not None:
                surf = pygame.image.frombuffer(frame, (width, height), "RGB")
                cw, ch = screen.get_size()
                if (cw, ch) != (width, height):
                    surf = pygame.transform.smoothscale(surf, (cw, ch))
                screen.blit(surf, (0, 0))
                pygame.display.flip()

            clock.tick(60)
        return 0
    finally:
        pygame.quit()
        if ff.poll() is None:
            ff.terminate()
            try:
                ff.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                ff.kill()


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="View and control Android over HotspotBridge (prefers scrcpy/ADB, falls back to Standalone H.264)."
    )
    host_group = parser.add_mutually_exclusive_group()
    host_group.add_argument("--host", help="Android hotspot/LAN IPv4 address.")
    host_group.add_argument("--auto-ip", action="store_true", help="Auto-detect hotspot gateway IP.")
    parser.add_argument("--port", type=int, default=hb_common.DEFAULT_CONTROL_PORT, help="Control port (default: 8765).")
    parser.add_argument("--device-name", default=socket.gethostname(), help="Device name shown on Android.")
    secret_group = parser.add_mutually_exclusive_group()
    secret_group.add_argument("--pin", help="6-digit pairing PIN.")
    secret_group.add_argument("--password", help="Custom bridge password.")
    parser.add_argument("--pin-cert", help="Expected SHA-256 TLS cert fingerprint.")
    parser.add_argument("--trust-store", type=Path, default=hb_common.TRUST_STORE_DEFAULT)
    parser.add_argument("--trust-on-first-use", action="store_true")
    parser.add_argument("--mode", choices=("auto", "scrcpy", "standalone"), default="auto")
    parser.add_argument("--with-scrcpy-audio", action="store_true", help="Allow scrcpy audio (disabled by default to avoid colliding with audio_out).")
    parser.add_argument("--viewer", choices=("auto", "pygame", "ffplay"), default="auto", help="Standalone viewer backend.")
    return parser.parse_args()


def main() -> int:
    args = parse_args()

    host = args.host
    if args.auto_ip or not host:
        detected = hb_common.detect_hotspot_gateway_ip()
        if detected:
            host = detected
            print(f"[net] Auto-detected hotspot gateway IP: {host}")
        elif not host:
            print("[error] Could not auto-detect hotspot IP. Pass --host <IP>.", file=sys.stderr)
            return 1

    secret = args.pin or args.password
    if not secret:
        if not sys.stdin.isatty():
            print("[error] Pass --pin or --password in non-interactive mode.", file=sys.stderr)
            return 1
        secret = getpass.getpass("Enter pairing PIN or password shown on Android: ").strip()
    if not secret:
        return 1

    scrcpy_installed = shutil.which("scrcpy") is not None
    adb_serial = find_matching_adb_serial(host) if scrcpy_installed else None
    scrcpy_available = scrcpy_installed and adb_serial is not None
    if args.mode in ("auto", "scrcpy"):
        print(
            f"[probe] scrcpy={'yes' if scrcpy_installed else 'no'}, "
            f"matching_adb={adb_serial or 'none'}"
        )

    tls_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    tls_ctx.check_hostname = False
    tls_ctx.verify_mode = ssl.CERT_NONE

    print(f"[net] Connecting over TLS to {host}:{args.port} ...")
    try:
        raw_sock = socket.create_connection((host, args.port), timeout=10.0)
        raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        tls_sock = tls_ctx.wrap_socket(raw_sock, server_hostname=host)
    except OSError as exc:
        print(f"[error] Connection failed: {exc}", file=sys.stderr)
        return 1

    stop_event = threading.Event()
    screen_enabled = threading.Event()
    projection_ready = threading.Event()
    negotiated_holder: list[Optional[dict]] = [None]
    response_event = threading.Event()
    ctrl = hb_common.ControlReader(tls_sock)
    stream_sock: Optional[socket.socket] = None

    def on_sig(_sig: int, _frame: object) -> None:
        stop_event.set()

    signal.signal(signal.SIGINT, on_sig)
    signal.signal(signal.SIGTERM, on_sig)

    try:
        der_cert = tls_sock.getpeercert(binary_form=True)
        if not der_cert or not hb_common.verify_server_fingerprint(
            host=host,
            port=args.port,
            der_cert=der_cert,
            explicit_pin=args.pin_cert,
            trust_store_path=args.trust_store,
            auto_trust=args.trust_on_first_use,
        ):
            return 1

        hello = ctrl.recv_json(timeout=10.0)
        if not hello or hello.get("type") != "hello":
            print("[error] Unexpected server greeting.", file=sys.stderr)
            return 1

        if not ctrl.send_json(
            {
                "type": "pair_request",
                "protocol_version": 1,
                "device_name": args.device_name,
                "pin": secret,
                "requested_modules": ["screen_control"],
            }
        ):
            return 1

        approved_msg: Optional[dict] = None
        while not stop_event.is_set():
            msg = ctrl.recv_json(timeout=70.0)
            if msg is None:
                print("[error] Server closed connection before pairing completed.", file=sys.stderr)
                return 1
            mtype = msg.get("type")
            if mtype == "pair_pending":
                print(
                    f"[auth] Waiting for manual Accept on Android "
                    f"(verification code: {msg.get('verification_code', '----')})..."
                )
            elif mtype == "pair_approved":
                approved_msg = msg
                break
            elif mtype == "pair_rejected":
                print(f"[auth] Pairing rejected: {msg.get('reason')}", file=sys.stderr)
                return 1
            elif mtype == "error":
                print(f"[auth] Error ({msg.get('code')}): {msg.get('message')}", file=sys.stderr)
                return 1

        if not approved_msg or stop_event.is_set():
            return 1

        session_token = str(approved_msg["session_token"])
        approved_modules = list(approved_msg.get("approved_modules", []))
        screen_port = int(approved_msg.get("screen_tcp_port", DEFAULT_SCREEN_PORT))
        if "screen_control" not in approved_modules:
            print("[auth] Server did not grant `screen_control` permission.", file=sys.stderr)
            return 1
        screen_enabled.set()

        # Background listener handles revoke, module_state, and module_response.
        def control_listener() -> None:
            while not stop_event.is_set():
                try:
                    msg = ctrl.recv_json(timeout=15.0)
                except socket.timeout:
                    if not ctrl.send_json({"type": "ping", "ts": int(time.time() * 1000)}):
                        stop_event.set()
                        break
                    continue
                if msg is None:
                    stop_event.set()
                    break

                mtype = msg.get("type")
                if mtype == "session_revoked":
                    print(f"\n[auth] Session revoked ({msg.get('reason', 'revoked')}).", file=sys.stderr)
                    stop_event.set()
                    break
                if mtype == "module_state" and msg.get("module_id") == "screen_control":
                    event = msg.get("event")
                    if event == "projection_ready":
                        projection_ready.set()
                    elif event == "projection_denied":
                        print("\n[screen] MediaProjection consent denied on phone.", file=sys.stderr)
                        stop_event.set()
                    elif "enabled" in msg:
                        if msg["enabled"]:
                            screen_enabled.set()
                        else:
                            print("\n[screen] `screen_control` disabled on phone.", file=sys.stderr)
                            screen_enabled.clear()
                            stop_event.set()
                elif mtype == "module_response" and msg.get("module_id") == "screen_control":
                    negotiated_holder[0] = msg.get("payload", {})
                    response_event.set()

        threading.Thread(target=control_listener, daemon=True).start()

        # Step 1: Negotiate mode with Android.
        response_event.clear()
        ctrl.send_json(
            {
                "type": "module_control",
                "session_token": session_token,
                "module_id": "screen_control",
                "payload": {
                    "action": "negotiate",
                    "client_mode": args.mode,
                    "scrcpy_available": scrcpy_available,
                },
            }
        )
        if not response_event.wait(timeout=10.0) or not negotiated_holder[0]:
            print("[error] Timed out waiting for mode negotiation.", file=sys.stderr)
            return 1

        neg = negotiated_holder[0]
        mode = neg.get("mode", "unavailable")
        screen_port = int(neg.get("stream_port", screen_port))
        print(f"[screen] Negotiated mode: {mode}")

        if mode == "scrcpy":
            assert adb_serial is not None
            return run_scrcpy_session(adb_serial, stop_event, screen_enabled, args.with_scrcpy_audio)

        if mode != "standalone":
            print("[error] Screen control mode unavailable (check phone mode & ADB/scrcpy).", file=sys.stderr)
            return 1

        # Step 2: Request Standalone MediaProjection stream.
        response_event.clear()
        projection_ready.clear()
        ctrl.send_json(
            {
                "type": "module_control",
                "session_token": session_token,
                "module_id": "screen_control",
                "payload": {"action": "start_standalone"},
            }
        )
        if not response_event.wait(timeout=10.0) or not negotiated_holder[0]:
            print("[error] Timed out starting standalone stream.", file=sys.stderr)
            return 1

        start_resp = negotiated_holder[0]
        if not start_resp.get("ok"):
            print(f"[error] Standalone start failed: {start_resp.get('error')}", file=sys.stderr)
            return 1
        if start_resp.get("state") == "awaiting_projection_consent":
            print("[screen] Please accept the screen capture prompt on your Android phone...")
            if not projection_ready.wait(timeout=60.0):
                print("[error] Timed out waiting for MediaProjection approval.", file=sys.stderr)
                return 1
        if stop_event.is_set():
            return 1

        # Wait for ScreenCaptureService TCP listener to bind (up to 5 s).
        stream_sock = None
        last_conn_err: Optional[OSError] = None
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline and not stop_event.is_set():
            try:
                sock_try = socket.create_connection((host, screen_port), timeout=2.0)
                sock_try.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                stream_sock = sock_try
                break
            except OSError as exc:
                last_conn_err = exc
                time.sleep(0.25)
        if stream_sock is None:
            raise last_conn_err or OSError(f"Could not connect to {host}:{screen_port}")
        stream_sock.sendall((json.dumps({"type": "screen_auth", "session_token": session_token}) + "\n").encode("utf-8"))

        if not start_resp.get("accessibility_enabled", False):
            print("[warn] Accessibility Service is not enabled on phone — viewing works, input requires enabling it in Android UI.")

        use_pygame = args.viewer == "pygame"
        if args.viewer == "auto":
            try:
                import pygame  # noqa: F401
                use_pygame = True
            except ImportError:
                use_pygame = False

        if use_pygame:
            return run_standalone_pygame(stream_sock, ctrl, session_token, stop_event, screen_enabled)
        return run_standalone_ffplay(stream_sock, stop_event, screen_enabled)
    except Exception as exc:
        print(f"[error] {exc}", file=sys.stderr)
        return 1
    finally:
        stop_event.set()
        if stream_sock is not None:
            try:
                stream_sock.close()
            except OSError:
                pass
        try:
            ctrl.send_json({"type": "disconnect"})
        except Exception:
            pass
        try:
            tls_sock.close()
        except OSError:
            pass


if __name__ == "__main__":
    raise SystemExit(main())

