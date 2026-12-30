#!/usr/bin/env python3
"""Build standalone HotspotBridge Desktop binary using PyInstaller (Linux / Windows)."""

from __future__ import annotations

import shutil
import subprocess
import sys
from pathlib import Path


def main() -> int:
    root = Path(__file__).resolve().parent
    entry = root / "main.py"
    if not shutil.which("pyinstaller"):
        print("PyInstaller is not installed.", file=sys.stderr)
        print("Install with: pip install pyinstaller (or sudo pacman -S pyinstaller)", file=sys.stderr)
        return 1

    cmd = [
        "pyinstaller",
        "--noconfirm",
        "--clean",
        "--windowed",
        "--onefile",
        "--name", "HotspotBridge",
        "--paths", str(root),
        "--hidden-import", "core.config",
        "--hidden-import", "core.network",
        "--hidden-import", "core.protocol",
        "--hidden-import", "core.audio_sender",
        "--hidden-import", "core.screen_client",
        str(entry),
    ]
    if sys.platform == "win32":
        cmd.extend(["--hidden-import", "pyaudiowpatch"])

    print("Running:", " ".join(cmd))
    return subprocess.call(cmd, cwd=str(root))


if __name__ == "__main__":
    raise SystemExit(main())

