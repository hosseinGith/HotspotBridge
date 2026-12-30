#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

PYTHON_BIN="python3"
if [[ -x ".venv/bin/python" ]]; then
    PYTHON_BIN=".venv/bin/python"
fi

if ! "$PYTHON_BIN" -c "from PySide6.QtWidgets import QApplication" >/dev/null 2>&1; then
    echo "PySide6 could not be imported using $PYTHON_BIN."
    echo "On Arch Linux, either run a full system update to align Qt 6:"
    echo "  sudo pacman -Syu pyside6 ffmpeg libpulse pipewire-pulse"
    echo "Or use an isolated venv (bundles its own Qt 6 libraries):"
    echo "  python3 -m venv .venv && .venv/bin/pip install PySide6"
    exit 1
fi

exec "$PYTHON_BIN" main.py "$@"

