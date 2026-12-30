"""128-bit AES-CTR + HMAC-SHA256 control-channel client with DH key exchange & TOFU pinning."""

from __future__ import annotations

import json
import socket
import threading
import time
from typing import Callable, Optional

from .config import format_fingerprint, load_known_hosts, normalize_fingerprint, save_known_hosts
from .crypto128 import SessionCipher128, generate_dh_keypair

DEFAULT_CONTROL_PORT = 8765
DEFAULT_AUDIO_PORT = 5005
DEFAULT_SCREEN_PORT = 5006


class ControlReader:
    """Thread-safe line-delimited encrypted JSON reader/writer over TCP."""

    def __init__(self, sock: socket.socket, cipher: Optional[SessionCipher128] = None) -> None:
        self.sock = sock
        self.cipher = cipher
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
            if len(self._buf) > 64 * 1024:
                raise RuntimeError("Control message exceeded safety limit")

        line, self._buf = self._buf.split(b"\n", 1)
        if not line.strip():
            return self.recv_json(timeout=timeout)
        text = self.cipher.decrypt_line(line) if self.cipher else line.decode("utf-8", errors="replace").strip()
        return json.loads(text)

    def send_json(self, payload: dict) -> bool:
        raw_text = json.dumps(payload, separators=(",", ":"))
        data = self.cipher.encrypt_line(raw_text) if self.cipher else (raw_text + "\n").encode("utf-8")
        with self._write_lock:
            try:
                self.sock.sendall(data)
                return True
            except OSError:
                return False


class BridgeConnection:
    """Manages one authenticated 128-bit encrypted control session to Android HotspotBridge."""

    def __init__(
        self,
        on_state: Callable[[str, str], None],
        on_module_state: Callable[[str, dict], None],
        on_module_response: Callable[[str, dict], None],
        on_verify_fingerprint: Callable[[str, str, Optional[str]], bool],
    ) -> None:
        self._on_state = on_state
        self._on_module_state = on_module_state
        self._on_module_response = on_module_response
        self._on_verify_fingerprint = on_verify_fingerprint

        self._sock: Optional[socket.socket] = None
        self._ctrl: Optional[ControlReader] = None
        self._listener_thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()

        self.host: str = ""
        self.port: int = DEFAULT_CONTROL_PORT
        self.session_id: str = ""
        self.session_token: str = ""
        self.approved_modules: set[str] = set()
        self.audio_udp_port: int = DEFAULT_AUDIO_PORT
        self.screen_tcp_port: int = DEFAULT_SCREEN_PORT
        self.cert_fingerprint: str = ""
        self.is_connected: bool = False

    def connect(
        self,
        host: str,
        port: int,
        device_name: str,
        secret: str,
        requested_modules: list[str],
    ) -> bool:
        self.disconnect()
        self._stop_event.clear()
        self.host = host
        self.port = port
        self._on_state("connecting", f"Connecting to {host}:{port}…")

        try:
            sock = socket.create_connection((host, port), timeout=10.0)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError as exc:
            self._on_state("error", f"Connection failed: {exc}")
            return False

        self._sock = sock
        plain_ctrl = ControlReader(sock, cipher=None)

        try:
            # Step 0: Plaintext DH key exchange -> 128-bit AES-CTR + HMAC-SHA256
            dh_hello = plain_ctrl.recv_json(timeout=10.0)
            if not dh_hello or dh_hello.get("type") != "dh_hello":
                self._on_state("error", "Unexpected server handshake.")
                self.disconnect()
                return False

            actual_fmt = str(dh_hello.get("fingerprint", "")).strip()
            actual_raw = normalize_fingerprint(actual_fmt)
            if not actual_raw:
                self._on_state("error", "Server did not send an identity fingerprint.")
                self.disconnect()
                return False
            actual_fmt = format_fingerprint(actual_raw)

            host_key = f"{host}:{port}"
            known = load_known_hosts()
            pinned_raw = known.get(host_key)

            if pinned_raw and pinned_raw != actual_raw:
                allow = self._on_verify_fingerprint(host_key, actual_fmt, format_fingerprint(pinned_raw))
                if not allow:
                    self._on_state("error", "Device fingerprint mismatch — connection aborted.")
                    self.disconnect()
                    return False
                known[host_key] = actual_raw
                save_known_hosts(known)
            elif not pinned_raw:
                allow = self._on_verify_fingerprint(host_key, actual_fmt, None)
                if not allow:
                    self._on_state("disconnected", "Device fingerprint rejected by user.")
                    self.disconnect()
                    return False
                known[host_key] = actual_raw
                save_known_hosts(known)

            self.cert_fingerprint = actual_fmt

            priv, pub = generate_dh_keypair()
            if not plain_ctrl.send_json({"type": "dh_client", "pub": format(pub, "x")}):
                self._on_state("error", "Failed to complete 128-bit key exchange.")
                self.disconnect()
                return False

            cipher = SessionCipher128.from_dh(
                priv,
                str(dh_hello["pub"]),
                str(dh_hello["salt"]),
            )
            self._ctrl = ControlReader(sock, cipher=cipher)
            self._ctrl._buf = plain_ctrl._buf  # preserve any buffered encrypted bytes

            hello = self._ctrl.recv_json(timeout=10.0)
            if not hello or hello.get("type") != "hello":
                self._on_state("error", "Unexpected server greeting.")
                self.disconnect()
                return False

            if not self._ctrl.send_json(
                {
                    "type": "pair_request",
                    "protocol_version": 1,
                    "device_name": device_name,
                    "pin": secret,
                    "requested_modules": requested_modules,
                }
            ):
                self._on_state("error", "Failed to send pair request.")
                self.disconnect()
                return False

            approved: Optional[dict] = None
            while not self._stop_event.is_set():
                msg = self._ctrl.recv_json(timeout=70.0)
                if msg is None:
                    self._on_state("error", "Phone closed connection during pairing.")
                    self.disconnect()
                    return False
                mtype = msg.get("type")
                if mtype == "pair_pending":
                    code = msg.get("verification_code", "----")
                    self._on_state("pending", f"Waiting for phone approval (code: {code})…")
                elif mtype == "pair_approved":
                    approved = msg
                    break
                elif mtype == "pair_rejected":
                    self._on_state("error", f"Rejected on phone ({msg.get('reason', 'rejected')}).")
                    self.disconnect()
                    return False
                elif mtype == "error":
                    self._on_state("error", f"{msg.get('message', msg.get('code', 'Error'))}")
                    self.disconnect()
                    return False

            if not approved or self._stop_event.is_set():
                self.disconnect()
                return False

            self.session_id = str(approved.get("session_id", ""))
            self.session_token = str(approved["session_token"])
            self.approved_modules = set(approved.get("approved_modules", []))
            self.audio_udp_port = int(approved.get("audio_udp_port", DEFAULT_AUDIO_PORT))
            self.screen_tcp_port = int(approved.get("screen_tcp_port", DEFAULT_SCREEN_PORT))
            self.is_connected = True

            self._listener_thread = threading.Thread(target=self._run_listener, daemon=True)
            self._listener_thread.start()
            self._on_state("connected", f"Connected to {host}:{port} (AES-128)")
            return True
        except Exception as exc:
            self._on_state("error", str(exc))
            self.disconnect()
            return False

    def send_module_control(self, module_id: str, payload: dict) -> bool:
        if not self.is_connected or not self._ctrl:
            return False
        return self._ctrl.send_json(
            {
                "type": "module_control",
                "session_token": self.session_token,
                "module_id": module_id,
                "payload": payload,
            }
        )

    def disconnect(self, notify_state: bool = False) -> None:
        was_connected = self.is_connected
        self._stop_event.set()
        self.is_connected = False
        self.approved_modules.clear()
        self.session_token = ""

        if self._ctrl and was_connected:
            try:
                self._ctrl.send_json({"type": "disconnect"})
            except Exception:
                pass
        if self._sock:
            try:
                self._sock.close()
            except OSError:
                pass
        self._sock = None
        self._ctrl = None
        if notify_state:
            self._on_state("disconnected", "Disconnected")

    def _run_listener(self) -> None:
        ctrl = self._ctrl
        if not ctrl:
            return
        while not self._stop_event.is_set():
            try:
                msg = ctrl.recv_json(timeout=15.0)
            except socket.timeout:
                if not ctrl.send_json({"type": "ping", "ts": int(time.time() * 1000)}):
                    self.is_connected = False
                    self._on_state("error", "Control connection lost.")
                    break
                continue
            if msg is None:
                if not self._stop_event.is_set():
                    self.is_connected = False
                    self._on_state("disconnected", "Disconnected by phone.")
                break

            mtype = msg.get("type")
            if mtype == "session_revoked":
                reason = msg.get("reason", "revoked")
                self.is_connected = False
                self._stop_event.set()
                self._on_state("revoked", f"Session revoked ({reason}).")
                break
            elif mtype == "module_state":
                mod_id = str(msg.get("module_id", ""))
                if "enabled" in msg:
                    if msg["enabled"]:
                        self.approved_modules.add(mod_id)
                    else:
                        self.approved_modules.discard(mod_id)
                self._on_module_state(mod_id, msg)
            elif mtype == "module_response":
                mod_id = str(msg.get("module_id", ""))
                self._on_module_response(mod_id, msg.get("payload", {}))
