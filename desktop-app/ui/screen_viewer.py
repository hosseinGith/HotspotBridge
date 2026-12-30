"""Built-in Qt H.264 Standalone screen viewer with normalized input forwarding."""

from __future__ import annotations

import time
from typing import Callable, Optional

from PySide6.QtCore import QPoint, QRect, Qt, Signal
from PySide6.QtGui import QImage, QKeyEvent, QMouseEvent, QPainter, QWheelEvent
from PySide6.QtWidgets import QWidget


class ScreenViewerWindow(QWidget):
    """Renders decoded RGB24 frames and forwards normalized 0..1 input events."""

    frame_ready = Signal(bytes, int, int)
    status_changed = Signal(str)
    closed_by_user = Signal()

    def __init__(self, on_input: Callable[[dict], None], parent=None) -> None:
        super().__init__(parent, Qt.Window)
        self._on_input = on_input
        self._image: Optional[QImage] = None
        self._render_rect = QRect()
        self._drag_start: Optional[tuple[float, float, float]] = None
        self._status_text = "Waiting for H.264 video stream…"

        self.setWindowTitle("HotspotBridge Screen — Esc=Back, Alt+H=Home, Alt+R=Recents")
        self.resize(420, 860)
        self.setFocusPolicy(Qt.StrongFocus)

        self.frame_ready.connect(self._apply_frame)
        self.status_changed.connect(self._apply_status)

    def _apply_frame(self, rgb_bytes: bytes, width: int, height: int) -> None:
        img = QImage(rgb_bytes, width, height, width * 3, QImage.Format_RGB888).copy()
        self._image = img
        self._status_text = ""
        self.update()

    def _apply_status(self, text: str) -> None:
        self._status_text = text
        self.update()

    def _to_normalized(self, pos: QPoint) -> Optional[tuple[float, float]]:
        rect = self._render_rect
        if rect.width() <= 0 or rect.height() <= 0:
            return None
        x = (pos.x() - rect.x()) / rect.width()
        y = (pos.y() - rect.y()) / rect.height()
        return max(0.0, min(1.0, x)), max(0.0, min(1.0, y))

    def paintEvent(self, event) -> None:  # noqa: N802
        painter = QPainter(self)
        painter.fillRect(self.rect(), Qt.black)
        if self._image is None:
            painter.setPen(Qt.lightGray)
            painter.drawText(self.rect(), Qt.AlignCenter, self._status_text)
            return

        scaled = self._image.size().scaled(self.size(), Qt.KeepAspectRatio)
        x = (self.width() - scaled.width()) // 2
        y = (self.height() - scaled.height()) // 2
        self._render_rect = QRect(x, y, scaled.width(), scaled.height())
        painter.setRenderHint(QPainter.SmoothPixmapTransform, True)
        painter.drawImage(self._render_rect, self._image)

    def mousePressEvent(self, event: QMouseEvent) -> None:  # noqa: N802
        if event.button() == Qt.LeftButton:
            norm = self._to_normalized(event.position().toPoint())
            if norm:
                self._drag_start = (norm[0], norm[1], time.monotonic())
        elif event.button() == Qt.RightButton:
            self._on_input({"event": "global_action", "name": "back"})

    def mouseReleaseEvent(self, event: QMouseEvent) -> None:  # noqa: N802
        if event.button() == Qt.LeftButton and self._drag_start is not None:
            x1, y1, t0 = self._drag_start
            self._drag_start = None
            norm = self._to_normalized(event.position().toPoint())
            if not norm:
                return
            x2, y2 = norm
            dist = ((x2 - x1) ** 2 + (y2 - y1) ** 2) ** 0.5
            if dist < 0.02:
                self._on_input({"event": "tap", "x": x2, "y": y2})
            else:
                dur = int(max(60, min(1200, (time.monotonic() - t0) * 1000)))
                self._on_input({"event": "swipe", "x1": x1, "y1": y1, "x2": x2, "y2": y2, "duration_ms": dur})

    def wheelEvent(self, event: QWheelEvent) -> None:  # noqa: N802
        delta = event.angleDelta().y()
        if delta > 0:
            self._on_input({"event": "swipe", "x1": 0.5, "y1": 0.35, "x2": 0.5, "y2": 0.70, "duration_ms": 180})
        elif delta < 0:
            self._on_input({"event": "swipe", "x1": 0.5, "y1": 0.70, "x2": 0.5, "y2": 0.35, "duration_ms": 180})

    def keyPressEvent(self, event: QKeyEvent) -> None:  # noqa: N802
        mods = event.modifiers()
        key = event.key()
        if key == Qt.Key_Escape:
            self._on_input({"event": "global_action", "name": "back"})
        elif (mods & Qt.AltModifier) and key == Qt.Key_H:
            self._on_input({"event": "global_action", "name": "home"})
        elif (mods & Qt.AltModifier) and key == Qt.Key_R:
            self._on_input({"event": "global_action", "name": "recents"})
        elif (mods & Qt.AltModifier) and key == Qt.Key_N:
            self._on_input({"event": "global_action", "name": "notifications"})
        elif key in (Qt.Key_Return, Qt.Key_Enter):
            self._on_input({"event": "text", "value": "\n"})
        elif event.text() and event.text().isprintable():
            self._on_input({"event": "text", "value": event.text()})

    def closeEvent(self, event) -> None:  # noqa: N802
        self.closed_by_user.emit()
        super().closeEvent(event)

