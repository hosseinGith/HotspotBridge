"""Cross-platform configuration and TLS TOFU pinned-hosts store."""

from __future__ import annotations

import json
import os
import re
import socket
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path


def config_dir() -> Path:
    if sys.platform == "win32":
        base = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
        return Path(base) / "HotspotBridge"
    xdg = os.environ.get("XDG_CONFIG_HOME")
    base = Path(xdg) if xdg else Path.home() / ".config"
    return base / "hotspotbridge"


CONFIG_PATH = config_dir() / "desktop_config.json"
KNOWN_HOSTS_PATH = config_dir() / "known_hosts.json"


def normalize_fingerprint(fp: str) -> str:
    return re.sub(r"[^0-9A-Fa-f]", "", fp).upper()


def format_fingerprint(hex_no_colons: str) -> str:
    clean = normalize_fingerprint(hex_no_colons)
    return ":".join(clean[i : i + 2] for i in range(0, len(clean), 2))


@dataclass
class AppConfig:
    last_host: str = ""
    control_port: int = 8765
    device_name: str = field(default_factory=lambda: socket.gethostname())
    remember_secret: bool = False
    saved_secret: str = ""
    recent_hosts: list[str] = field(default_factory=list)
    chunk_ms: int = 5
    capture_latency_ms: int = 10
    audio_device: str = ""
    screen_mode: str = "auto"  # auto | scrcpy | standalone
    auto_connect: bool = False
    start_minimized: bool = False
    scrcpy_audio: bool = False

    def add_recent_host(self, host: str) -> None:
        host = host.strip()
        if not host:
            return
        self.last_host = host
        updated = [host] + [h for h in self.recent_hosts if h != host]
        self.recent_hosts = updated[:8]


def load_config(path: Path = CONFIG_PATH) -> AppConfig:
    if not path.exists():
        return AppConfig()
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
        cfg = AppConfig()
        for k, v in raw.items():
            if hasattr(cfg, k):
                setattr(cfg, k, v)
        cfg.chunk_ms = max(2, min(7, int(cfg.chunk_ms)))
        cfg.control_port = max(1024, min(65535, int(cfg.control_port)))
        if cfg.screen_mode not in ("auto", "scrcpy", "standalone"):
            cfg.screen_mode = "auto"
        return cfg
    except Exception:
        return AppConfig()


def save_config(cfg: AppConfig, path: Path = CONFIG_PATH) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    data = asdict(cfg)
    if not cfg.remember_secret:
        data["saved_secret"] = ""
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    if sys.platform != "win32":
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass


def load_known_hosts(path: Path = KNOWN_HOSTS_PATH) -> dict[str, str]:
    if not path.exists():
        return {}
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
        return {str(k): normalize_fingerprint(str(v)) for k, v in raw.items()}
    except Exception:
        return {}


def save_known_hosts(hosts: dict[str, str], path: Path = KNOWN_HOSTS_PATH) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(hosts, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    if sys.platform != "win32":
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass

