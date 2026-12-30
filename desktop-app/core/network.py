"""Cross-platform hotspot gateway detection and external tool probing."""

from __future__ import annotations

import ipaddress
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Optional


def _creation_flags() -> int:
    if sys.platform == "win32":
        return getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
    return 0


def _run_text(cmd: list[str], timeout: float = 3.0) -> str:
    try:
        return subprocess.check_output(
            cmd,
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=timeout,
            creationflags=_creation_flags(),
        )
    except (OSError, subprocess.SubprocessError):
        return ""


def _valid_ipv4(value: str) -> Optional[str]:
    try:
        addr = ipaddress.IPv4Address(value.strip())
        if addr.is_loopback or addr.is_unspecified:
            return None
        return str(addr)
    except ValueError:
        return None


def detect_hotspot_gateway_linux() -> Optional[str]:
    out = _run_text(["ip", "-4", "route", "show", "default"])
    candidates: list[tuple[int, str]] = []
    for line in out.splitlines():
        parts = line.split()
        if "via" not in parts:
            continue
        via_idx = parts.index("via")
        if via_idx + 1 >= len(parts):
            continue
        ip = _valid_ipv4(parts[via_idx + 1])
        if not ip:
            continue
        iface = ""
        if "dev" in parts:
            dev_idx = parts.index("dev")
            if dev_idx + 1 < len(parts):
                iface = parts[dev_idx + 1]
        is_wifi = (
            Path(f"/sys/class/net/{iface}/wireless").exists()
            or iface.startswith(("wl", "wlan", "wlp"))
        )
        candidates.append((0 if is_wifi else 1, ip))
    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0])
    return candidates[0][1]


def detect_hotspot_gateway_windows() -> Optional[str]:
    # Strategy 1: Parse `ipconfig` preferring Wireless / Wi-Fi adapters.
    out = _run_text(["ipconfig"])
    if out:
        current_is_wifi = False
        wifi_gw: Optional[str] = None
        fallback_gw: Optional[str] = None
        for line in out.splitlines():
            stripped = line.strip()
            if stripped.endswith(":") and "adapter" in stripped.lower():
                current_is_wifi = any(k in stripped.lower() for k in ("wi-fi", "wifi", "wireless", "wlan"))
                continue
            if "default gateway" in stripped.lower():
                m = re.search(r"(\d{1,3}(?:\.\d{1,3}){3})", stripped)
                if m:
                    ip = _valid_ipv4(m.group(1))
                    if ip:
                        if current_is_wifi and not wifi_gw:
                            wifi_gw = ip
                        elif not fallback_gw:
                            fallback_gw = ip
        if wifi_gw:
            return wifi_gw
        if fallback_gw:
            return fallback_gw

    # Strategy 2: Parse `route print 0.0.0.0`.
    route_out = _run_text(["route", "print", "0.0.0.0"])
    for line in route_out.splitlines():
        parts = line.split()
        if len(parts) >= 3 and parts[0] == "0.0.0.0" and parts[1] == "0.0.0.0":
            ip = _valid_ipv4(parts[2])
            if ip:
                return ip

    # Strategy 3: Probe active Wi-Fi interface IP via `netsh` (heuristic .1 gateway).
    netsh_out = _run_text(["netsh", "wlan", "show", "interfaces"])
    if "connected" in netsh_out.lower():
        for line in out.splitlines() if out else []:
            m = re.search(r"(\d{1,3}(?:\.\d{1,3}){3})", line)
            if m and ("192.168.43." in line or "192.168.42." in line):
                return ".".join(m.group(1).split(".")[:3] + ["1"])

    return None


def detect_hotspot_gateway_ip() -> Optional[str]:
    if sys.platform == "win32":
        return detect_hotspot_gateway_windows()
    return detect_hotspot_gateway_linux()


def probe_tools() -> dict[str, Optional[str]]:
    return {
        "ffmpeg": shutil.which("ffmpeg"),
        "ffprobe": shutil.which("ffprobe"),
        "scrcpy": shutil.which("scrcpy"),
        "adb": shutil.which("adb"),
        "parec": shutil.which("parec"),
        "pw-record": shutil.which("pw-record"),
    }


def find_matching_adb_serial(target_ip: str) -> Optional[str]:
    adb = shutil.which("adb")
    if not adb:
        return None
    out = _run_text([adb, "devices"])
    online_serials: list[str] = []
    for line in out.splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            online_serials.append(parts[0])

    for serial in online_serials:
        if serial.startswith(f"{target_ip}:") or serial == target_ip:
            return serial

    mdns_out = _run_text([adb, "mdns", "services"])
    for line in mdns_out.splitlines():
        if target_ip in line and "_adb-tls-connect._tcp" in line:
            service_name = line.split()[0]
            for serial in online_serials:
                if service_name in serial:
                    return serial
            m = re.search(rf"({re.escape(target_ip)}:\d+)", line)
            if m:
                return m.group(1)
    return None

