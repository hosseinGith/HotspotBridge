#!/usr/bin/env python3
"""HotspotBridge Desktop GUI entry point (Linux & Windows)."""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from PySide6.QtWidgets import QApplication  # noqa: E402

from core.config import load_config  # noqa: E402
from ui.main_window import MainWindow, make_app_icon  # noqa: E402
from ui.theme import DARK_STYLESHEET  # noqa: E402


def main() -> int:
    app = QApplication(sys.argv)
    app.setApplicationName("HotspotBridge")
    app.setWindowIcon(make_app_icon())
    app.setStyleSheet(DARK_STYLESHEET)

    cfg = load_config()
    window = MainWindow()
    if not cfg.start_minimized:
        window.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())

