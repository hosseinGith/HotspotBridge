#!/usr/bin/env python3
"""HotspotBridge Arch Linux audio sender client (PipeWire / PulseAudio).

Zero third-party Python dependencies required — uses Python 3 stdlib + system
PipeWire/PulseAudio CLI tools (pactl, parec or pw-record).

Protocol:
  1. Connects to Android HotspotBridge TLS control server (default TCP :8765).
  2. Verifies/pins the server's self-signed X.509 SHA-256 fingerprint before
     sending any credentials (explicit --pin-cert or TOFU known_hosts.json).
  3. Sends pair_request with PIN/password, device name, and ["audio_out"].
  4. Waits for explicit on-phone Accept confirmation and receives CSPRNG session_token.
  5. Streams raw 48 kHz 16-bit LE stereo PCM chunks over UDP tagged with an
     8-byte SHA-256 session tag derived from session_token (single-MTU packets).
  6. Monitors the TLS control channel so revoking or toggling audio_out on the
     phone immediately stops capture/streaming.
"""

from __future__ import annotations

import argparse
import getpass
import hashlib
import ipaddress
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

SAMPLE_RATE = 48_000
CHANNELS = 2
BYTES_PER_SAMPLE = 2
FRAME_BYTES = CHANNELS * BYTES_PER_SAMPLE  # 4 bytes
BYTES_PER_MS = (SAMPLE_RATE * FRAME_BYTES) // 1000  # 192 bytes/ms
DEFAULT_CONTROL_PORT = 8765
DEFAULT_CHUNK_MS = 5  # 960 bytes PCM + 16-byte header = 976 bytes UDP (< 1400 MTU-safe limit)
MAX_UDP_PAYLOAD_BYTES = 1400
AUDIO_TAG_LEN = 8
HEADER_STRUCT = struct.Struct(">8sII")  # 8B session_tag, uint32 seq, uint32 ts_ms
TRUST_STORE_DEFAULT = Path.home() / ".config" / "hotspotbridge" / "known_hosts.json"


def normalize_fingerprint(fp: str) -> str:
    return re.sub(r"[^0-9A-Fa-f]", "", fp).upper()


def format_fingerprint(hex_no_colons: str) -> str:
    return ":".join(hex_no_colons[i : i + 2] for i in range(0, len(hex_no_colons), 2))


def detect_hotspot_gateway_ip() -> Optional[str]:
    """Detect default IPv4 gateway via `ip route`, preferring wireless interfaces."""
    try:
        out = subprocess.check_output(
            ["ip", "-4", "route", "show", "default"],
            text=True,
            stderr=subprocess.DEVNULL,
        )
    except (OSError, subprocess.CalledProcessError):
        return None

    candidates: list[tuple[int, str, str]] = []
    for line in out.splitlines():
        parts = line.split()
        if "via" not in parts:
            continue
        try:
            via_ip = parts[parts.index("via") + 1]
            ipaddress.IPv4Address(via_ip)
        except (IndexError, ValueError):
            continue
        iface = parts[parts.index("dev") + 1] if "dev" in parts and parts.index("dev") + 1 < len(parts) else ""
        is_wifi = (
            Path(f"/sys/class/net/{iface}/wireless").exists()
            or iface.startswith(("wl", "wlan", "wlp"))
        )
        priority = 0 if is_wifi else 1
        candidates.append((priority, iface, via_ip))

    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0])
    return candidates[0][2]


def run_pactl(*args: str) -> Optional[str]:
    if not shutil.which("pactl"):
        return None
    try:
        return subprocess.check_output(
            ["pactl", *args],
            text=True,
            stderr=subprocess.DEVNULL,
        ).strip()
    except (OSError, subprocess.CalledProcessError):
        return None


def list_monitor_sources() -> list[str]:
    out = run_pactl("list", "short", "sources")
    if not out:
        return []
    monitors: list[str] = []
    for line in out.splitlines():
        cols = line.split("\t")
        if len(cols) >= 2 and cols[1].endswith(".monitor"):
            monitors.append(cols[1])
    return monitors


def detect_default_sink_monitor() -> Optional[str]:
    default_sink = run_pactl("get-default-sink")
    if default_sink and default_sink != "@DEFAULT_SINK@":
        candidate = f"{default_sink}.monitor"
        monitors = list_monitor_sources()
        if not monitors or candidate in monitors:
            return candidate
    monitors = list_monitor_sources()
    return monitors[0] if monitors else None


def derive_audio_session_tag(session_token: str) -> bytes:
    digest = hashlib.sha256(f"hb-audio:{session_token}".encode("utf-8")).digest()
    return digest[:AUDIO_TAG_LEN]


def load_trust_store(path: Path) -> dict[str, str]:
    if not path.exists():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return {str(k): normalize_fingerprint(str(v)) for k, v in data.items()}
    except Exception:
        return {}


def save_trust_store(path: Path, store: dict[str, str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(store, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def verify_server_fingerprint(
    host: str,
    port: int,
    der_cert: bytes,
    explicit_pin: Optional[str],
    trust_store_path: Path,
    auto_trust: bool,
) -> bool:
    actual_raw = hashlib.sha256(der_cert).hexdigest().upper()
    actual_fmt = format_fingerprint(actual_raw)
    host_key = f"{host}:{port}"

    if explicit_pin:
        expected_raw = normalize_fingerprint(explicit_pin)
        if not expected_raw:
            print("[error] Invalid --pin-cert value.", file=sys.stderr)
            return False
        if actual_raw != expected_raw:
            print("[SECURITY] TLS certificate fingerprint MISMATCH!", file=sys.stderr)
            print(f"  Expected: {format_fingerprint(expected_raw)}", file=sys.stderr)
            print(f"  Actual  : {actual_fmt}", file=sys.stderr)
            return False
        return True

    store = load_trust_store(trust_store_path)
    pinned = store.get(host_key)
    if pinned:
        if pinned != actual_raw:
            print("[SECURITY] Pinned TLS fingerprint CHANGED for " + host_key + "!", file=sys.stderr)
            print(f"  Trusted : {format_fingerprint(pinned)}", file=sys.stderr)
            print(f"  Received: {actual_fmt}", file=sys.stderr)
            print(
                f"  If you regenerated the phone certificate, remove \"{host_key}\" from {trust_store_path}.",
                file=sys.stderr,
            )
            return False
        return True

    print(f"[tls] First connection to {host_key}")
    print(f"[tls] Server SHA-256 fingerprint:\n      {actual_fmt}")
    if auto_trust:
        print("[tls] Auto-trusting certificate (--trust-on-first-use).")
        store[host_key] = actual_raw
        save_trust_store(trust_store_path, store)
        return True

    if not sys.stdin.isatty():
        print(
            "[error] Unknown certificate in non-interactive mode. Pass --pin-cert <SHA256> or --trust-on-first-use.",
            file=sys.stderr,
        )
        return False

    answer = input("Compare with Android app and trust this certificate? [y/N]: ").strip().lower()
    if answer not in ("y", "yes"):
        print("[tls] Aborted by user.", file=sys.stderr)
        return False

    store[host_key] = actual_raw
    save_trust_store(trust_store_path, store)
    print(f"[tls] Saved pin to {trust_store_path}")
    return True


def build_capture_command(
    backend: str,
    sink_monitor: str,
    chunk_ms: int,
    capture_latency_ms: int,
) -> tuple[str, list[str]]:
    has_parec = shutil.which("parec") is not None
    has_pw_record = shutil.which("pw-record") is not None

    chosen = backend
    if chosen == "auto":
        if has_parec:
            chosen = "parec"
        elif has_pw_record:
            chosen = "pw-record"
        else:
            raise RuntimeError(
                "Neither `parec` nor `pw-record` found. Install `libpulse` and `pipewire-pulse` (or `pipewire`)."
            )

    if chosen == "parec":
        if not has_parec:
            raise RuntimeError("`parec` not found. Install `libpulse`.")
        # Give PipeWire-Pulse a small smoothing buffer (~20 ms+) while delivering regular chunk_ms slices.
        cmd = [
            "parec",
            f"--device={sink_monitor}",
            "--format=s16le",
            f"--rate={SAMPLE_RATE}",
            f"--channels={CHANNELS}",
            f"--latency-msec={capture_latency_ms}",
            f"--process-time-msec={chunk_ms}",
            "--raw",
        ]
        return chosen, cmd

    if chosen == "pw-record":
        if not has_pw_record:
            raise RuntimeError("`pw-record` not found. Install `pipewire`.")
        target = sink_monitor[:-len(".monitor")] if sink_monitor.endswith(".monitor") else sink_monitor
        cmd = [
            "pw-record",
            "--raw",
            "--format=s16",
            f"--rate={SAMPLE_RATE}",
            f"--channels={CHANNELS}",
            f"--latency={capture_latency_ms}ms",
            f"--target={target}",
            "-P",
            "stream.capture.sink=true",
            "-",
        ]
        return chosen, cmd

    raise RuntimeError(f"Unsupported capture backend: {backend}")


def read_exact_chunk(fd: int, size: int, stop_event: threading.Event) -> Optional[bytes]:
    """Read exactly `size` aligned PCM bytes from `fd`, looping over short pipe reads."""
    buf = bytearray()
    while len(buf) < size and not stop_event.is_set():
        part = os.read(fd, size - len(buf))
        if not part:
            return None
        buf.extend(part)
    if len(buf) < size:
        return None
    return bytes(buf)


class ControlReader:
    """Line-delimited JSON reader over TLS socket."""

    def __init__(self, sock: ssl.SSLSocket) -> None:
        self.sock = sock
        self._buf = b""
        self._write_lock = threading.Lock()

    def recv_json(self, timeout: Optional[float] = None) -> Optional[dict]:
        self.sock.settimeout(timeout)
        while b"\n" not in self._buf:
            try:
                chunk = self.sock.recv(4096)
            except socket.timeout:
                raise
            except OSError:
                return None
            if not chunk:
                return None
            self._buf += chunk
            if len(self._buf) > 32 * 1024:
                raise RuntimeError("Control message exceeded safety limit")

        line, self._buf = self._buf.split(b"\n", 1)
        text = line.decode("utf-8", errors="replace").strip()
        if not text:
            return self.recv_json(timeout=timeout)
        return json.loads(text)

    def send_json(self, payload: dict) -> bool:
        data = (json.dumps(payload, separators=(",", ":")) + "\n").encode("utf-8")
        with self._write_lock:
            try:
                self.sock.sendall(data)
                return True
            except OSError:
                return False


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Stream Arch Linux PipeWire/PulseAudio desktop audio to HotspotBridge on Android."
    )
    host_group = parser.add_mutually_exclusive_group()
    host_group.add_argument("--host", help="Android hotspot IPv4 address (e.g., 192.168.43.1).")
    host_group.add_argument(
        "--auto-ip",
        action="store_true",
        help="Auto-detect Android hotspot IP from the Wi-Fi default route gateway.",
    )
    parser.add_argument("--port", type=int, default=DEFAULT_CONTROL_PORT, help="Control server port (default: 8765).")
    parser.add_argument("--device-name", default=socket.gethostname(), help="Device name shown on Android.")
    secret_group = parser.add_mutually_exclusive_group()
    secret_group.add_argument("--pin", help="6-digit pairing PIN displayed on Android.")
    secret_group.add_argument("--password", help="Custom password configured on Android.")
    parser.add_argument("--pin-cert", help="Expected SHA-256 TLS certificate fingerprint from Android UI.")
    parser.add_argument(
        "--trust-store",
        type=Path,
        default=TRUST_STORE_DEFAULT,
        help=f"Path to TOFU certificate pin store (default: {TRUST_STORE_DEFAULT}).",
    )
    parser.add_argument(
        "--trust-on-first-use",
        action="store_true",
        help="Trust and save server TLS cert automatically on first connect (if not already pinned).",
    )
    parser.add_argument("--sink-monitor", help="Override PipeWire/PulseAudio sink monitor source name.")
    parser.add_argument(
        "--capture-backend",
        choices=("auto", "parec", "pw-record"),
        default="auto",
        help="Audio capture CLI backend (default: auto, prefers parec).",
    )
    parser.add_argument(
        "--chunk-ms",
        type=int,
        default=DEFAULT_CHUNK_MS,
        help="UDP PCM chunk duration in ms (2-7 to keep UDP payload <= 1400 bytes; default: 5).",
    )
    parser.add_argument(
        "--capture-latency-ms",
        type=int,
        default=0,
        help="Override PipeWire/PulseAudio capture buffer latency in ms (0 = auto: 10 ms).",
    )
    parser.add_argument("--list-sinks", action="store_true", help="List available sink monitor sources and exit.")
    parser.add_argument("--stats", action="store_true", help="Print live TX packet/bitrate stats once per second.")
    return parser.parse_args()


def main() -> int:
    args = parse_args()

    if args.list_sinks:
        monitors = list_monitor_sources()
        default_mon = detect_default_sink_monitor()
        if not monitors:
            print("No monitor sources found. Is PipeWire/PulseAudio running?", file=sys.stderr)
            return 1
        for mon in monitors:
            marker = " (default)" if mon == default_mon else ""
            print(f"  {mon}{marker}")
        return 0

    max_chunk_ms = (MAX_UDP_PAYLOAD_BYTES - HEADER_STRUCT.size) // BYTES_PER_MS
    if args.chunk_ms < 2 or args.chunk_ms > max_chunk_ms:
        clamped = max(2, min(args.chunk_ms, max_chunk_ms))
        print(
            f"[warn] Clamping --chunk-ms from {args.chunk_ms} to {clamped} to keep UDP packets "
            f"<= {MAX_UDP_PAYLOAD_BYTES} bytes (no IP fragmentation).",
            file=sys.stderr,
        )
        args.chunk_ms = clamped
    capture_latency_ms = args.capture_latency_ms if args.capture_latency_ms > 0 else 10

    host = args.host
    if args.auto_ip or not host:
        detected = detect_hotspot_gateway_ip()
        if detected:
            host = detected
            print(f"[net] Auto-detected hotspot gateway IP: {host}")
        elif not host:
            print(
                "[error] Could not auto-detect hotspot IP. Connect to the phone hotspot or pass --host <IP>.",
                file=sys.stderr,
            )
            return 1

    sink_monitor = args.sink_monitor or detect_default_sink_monitor()
    if not sink_monitor:
        print(
            "[error] Could not detect a PipeWire/PulseAudio sink monitor. Run with --list-sinks to inspect.",
            file=sys.stderr,
        )
        return 1

    secret = args.pin or args.password
    if not secret:
        if not sys.stdin.isatty():
            print("[error] Pass --pin <PIN> or --password <PASS> in non-interactive mode.", file=sys.stderr)
            return 1
        secret = getpass.getpass("Enter pairing PIN or password shown on Android: ").strip()
    if not secret:
        print("[error] Empty PIN/password.", file=sys.stderr)
        return 1

    # Connect TLS control socket and pin/verify server certificate BEFORE sending any secrets.
    tls_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    tls_ctx.check_hostname = False
    tls_ctx.verify_mode = ssl.CERT_NONE  # Manually verified via exact SHA-256 cert pinning below.

    print(f"[net] Connecting over TLS to {host}:{args.port} ...")
    try:
        raw_sock = socket.create_connection((host, args.port), timeout=10.0)
        raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        tls_sock = tls_ctx.wrap_socket(raw_sock, server_hostname=host)
    except OSError as exc:
        print(f"[error] Connection failed: {exc}", file=sys.stderr)
        return 1

    stop_event = threading.Event()
    audio_enabled = threading.Event()
    capture_proc: Optional[subprocess.Popen[bytes]] = None
    udp_sock: Optional[socket.socket] = None
    ctrl = ControlReader(tls_sock)

    def cleanup_signal(_signum: int, _frame: object) -> None:
        stop_event.set()

    signal.signal(signal.SIGINT, cleanup_signal)
    signal.signal(signal.SIGTERM, cleanup_signal)

    try:
        der_cert = tls_sock.getpeercert(binary_form=True)
        if not der_cert:
            print("[SECURITY] Server did not present a TLS certificate.", file=sys.stderr)
            return 1

        if not verify_server_fingerprint(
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

        # Submit pairing credentials + requested module(s).
        pair_payload = {
            "type": "pair_request",
            "protocol_version": 1,
            "device_name": args.device_name,
            "pin": secret,
            "requested_modules": ["audio_out"],
        }
        if not ctrl.send_json(pair_payload):
            print("[error] Failed to send pair_request.", file=sys.stderr)
            return 1

        # Wait for pair_pending / pair_approved / pair_rejected / error.
        approved_msg: Optional[dict] = None
        while not stop_event.is_set():
            msg = ctrl.recv_json(timeout=70.0)
            if msg is None:
                print("[error] Server closed connection before pairing completed.", file=sys.stderr)
                return 1
            mtype = msg.get("type")
            if mtype == "pair_pending":
                code = msg.get("verification_code", "----")
                timeout_s = msg.get("timeout_seconds", 60)
                print(
                    f"[auth] Waiting for manual Accept on Android "
                    f"(verification code: {code}, timeout: {timeout_s}s)..."
                )
            elif mtype == "pair_approved":
                approved_msg = msg
                break
            elif mtype == "pair_rejected":
                print(f"[auth] Pairing rejected: {msg.get('reason', 'rejected')}", file=sys.stderr)
                return 1
            elif mtype == "error":
                print(f"[auth] Error ({msg.get('code')}): {msg.get('message')}", file=sys.stderr)
                return 1

        if stop_event.is_set() or not approved_msg:
            return 1

        session_token = str(approved_msg["session_token"])
        approved_modules = list(approved_msg.get("approved_modules", []))
        udp_port = int(approved_msg.get("audio_udp_port", 5005))
        if "audio_out" not in approved_modules:
            print("[auth] Server did not grant `audio_out` permission.", file=sys.stderr)
            return 1

        session_tag = derive_audio_session_tag(session_token)
        audio_enabled.set()
        print(f"[auth] Approved! Streaming audio_out to {host}:{udp_port} via {sink_monitor}")

        # Background control-channel listener (handles revoke, permission toggles, disconnect).
        def control_listener() -> None:
            while not stop_event.is_set():
                try:
                    msg = ctrl.recv_json(timeout=15.0)
                except socket.timeout:
                    if not ctrl.send_json({"type": "ping", "ts": int(time.time() * 1000)}):
                        print("\n[net] Control channel lost.", file=sys.stderr)
                        stop_event.set()
                        break
                    continue
                if msg is None:
                    if not stop_event.is_set():
                        print("\n[net] Control channel closed by phone.", file=sys.stderr)
                    stop_event.set()
                    break

                mtype = msg.get("type")
                if mtype == "session_revoked":
                    print(f"\n[auth] Session revoked by phone ({msg.get('reason', 'revoked')}).", file=sys.stderr)
                    stop_event.set()
                    break
                if mtype == "module_state" and msg.get("module_id") == "audio_out":
                    if msg.get("enabled"):
                        audio_enabled.set()
                        print("\n[audio] `audio_out` re-enabled on phone.")
                    else:
                        audio_enabled.clear()
                        print("\n[audio] `audio_out` paused by phone permission toggle.")

        listener_thread = threading.Thread(target=control_listener, daemon=True)
        listener_thread.start()

        # Start low-latency PipeWire / PulseAudio monitor capture.
        backend_name, capture_cmd = build_capture_command(
            args.capture_backend, sink_monitor, args.chunk_ms, capture_latency_ms
        )
        chunk_bytes = args.chunk_ms * BYTES_PER_MS
        udp_payload_bytes = HEADER_STRUCT.size + chunk_bytes
        print(
            f"[audio] Capture backend: {backend_name} "
            f"(chunk={args.chunk_ms} ms / {chunk_bytes}B PCM, udp={udp_payload_bytes}B, "
            f"capture_latency={capture_latency_ms} ms)"
        )
        capture_proc = subprocess.Popen(
            capture_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            bufsize=0,
        )
        assert capture_proc.stdout is not None

        udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            udp_sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 128 * 1024)
        except OSError:
            pass

        seq = 0
        start_mono = time.monotonic()
        last_stats = start_mono
        last_send_mono: Optional[float] = None
        max_gap_ms = 0.0
        pkts_window = 0
        bytes_window = 0
        total_bytes = 0
        stdout_fd = capture_proc.stdout.fileno()

        while not stop_event.is_set():
            pcm_chunk = read_exact_chunk(stdout_fd, chunk_bytes, stop_event)
            if pcm_chunk is None:
                if not stop_event.is_set():
                    print("\n[audio] Capture stream ended.", file=sys.stderr)
                break

            if not audio_enabled.is_set():
                last_send_mono = None
                continue

            now_send = time.monotonic()
            if last_send_mono is not None:
                gap_ms = (now_send - last_send_mono) * 1000.0
                if gap_ms > max_gap_ms:
                    max_gap_ms = gap_ms
            last_send_mono = now_send

            ts_ms = int((now_send - start_mono) * 1000) & 0xFFFFFFFF
            header = HEADER_STRUCT.pack(session_tag, seq & 0xFFFFFFFF, ts_ms)
            try:
                udp_sock.sendto(header + pcm_chunk, (host, udp_port))
                seq = (seq + 1) & 0xFFFFFFFF
                pkts_window += 1
                bytes_window += len(pcm_chunk)
                total_bytes += len(pcm_chunk)
            except OSError:
                pass

            if args.stats:
                elapsed = now_send - last_stats
                if elapsed >= 1.0:
                    cur_kbps = int((bytes_window * 8) / (elapsed * 1000))
                    total_elapsed = max(now_send - start_mono, 1e-3)
                    avg_kbps = int((total_bytes * 8) / (total_elapsed * 1000))
                    print(
                        f"\r[tx] {pkts_window} pkt/s | {cur_kbps} kbps (avg {avg_kbps}) | "
                        f"max gap {max_gap_ms:.1f} ms | seq={seq} | "
                        f"{'STREAMING' if audio_enabled.is_set() else 'PAUSED'}   ",
                        end="",
                        flush=True,
                    )
                    pkts_window = 0
                    bytes_window = 0
                    max_gap_ms = 0.0
                    last_stats = now_send

        if args.stats:
            print()
        return 0
    except Exception as exc:
        print(f"[error] {exc}", file=sys.stderr)
        return 1
    finally:
        stop_event.set()
        if capture_proc is not None and capture_proc.poll() is None:
            capture_proc.terminate()
            try:
                capture_proc.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                capture_proc.kill()
        if udp_sock is not None:
            try:
                udp_sock.close()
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

