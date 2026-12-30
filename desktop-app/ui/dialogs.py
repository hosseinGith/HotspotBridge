"""Modal dialogs for explicit TLS certificate verification / pinning."""

from __future__ import annotations

from typing import Optional

from PySide6.QtCore import Qt
from PySide6.QtWidgets import QDialog, QHBoxLayout, QLabel, QPushButton, QVBoxLayout


class FingerprintVerifyDialog(QDialog):
    """Explicit user confirmation dialog for first-time or changed TLS certificates."""

    def __init__(
        self,
        host_key: str,
        actual_fingerprint: str,
        previous_fingerprint: Optional[str] = None,
        parent=None,
    ) -> None:
        super().__init__(parent)
        self.setModal(True)
        self.setMinimumWidth(460)
        is_mismatch = previous_fingerprint is not None
        self.setWindowTitle("TLS Certificate Changed!" if is_mismatch else "Verify Phone Certificate")

        layout = QVBoxLayout(self)
        layout.setSpacing(12)
        layout.setContentsMargins(20, 20, 20, 20)

        header = QLabel(
            "Warning: Server certificate changed!"
            if is_mismatch
            else f"First connection to {host_key}"
        )
        header.setObjectName("CardTitle")
        if is_mismatch:
            header.setStyleSheet("color: #F87171; font-size: 15px; font-weight: 700;")
        layout.addWidget(header)

        desc = QLabel(
            "This phone's TLS fingerprint differs from the previously pinned value. "
            "Only accept if you intentionally regenerated the app's certificate or reinstalled it."
            if is_mismatch
            else "Compare this SHA-256 fingerprint with the one displayed in the HotspotBridge Android app before trusting."
        )
        desc.setWordWrap(True)
        desc.setObjectName("Muted")
        layout.addWidget(desc)

        if previous_fingerprint:
            prev_title = QLabel("Previously pinned fingerprint:")
            prev_title.setObjectName("Muted")
            layout.addWidget(prev_title)
            prev_lbl = QLabel(previous_fingerprint)
            prev_lbl.setWordWrap(True)
            prev_lbl.setTextInteractionFlags(Qt.TextSelectableByMouse)
            prev_lbl.setStyleSheet(
                "font-family: monospace; background: #1B2942; padding: 8px; border-radius: 8px; color: #94A3B8;"
            )
            layout.addWidget(prev_lbl)

        fp_title = QLabel("Server SHA-256 fingerprint:")
        fp_title.setObjectName("Muted")
        layout.addWidget(fp_title)

        fp_lbl = QLabel(actual_fingerprint)
        fp_lbl.setWordWrap(True)
        fp_lbl.setTextInteractionFlags(Qt.TextSelectableByMouse)
        fp_lbl.setStyleSheet(
            "font-family: monospace; background: #134E4A; padding: 10px; border-radius: 8px; color: #99F6E4; font-weight: 600;"
        )
        layout.addWidget(fp_lbl)

        btn_row = QHBoxLayout()
        btn_row.addStretch()
        reject_btn = QPushButton("Reject")
        reject_btn.setObjectName("Danger")
        reject_btn.clicked.connect(self.reject)
        accept_btn = QPushButton("Replace Pin & Connect" if is_mismatch else "Trust & Pin")
        accept_btn.setObjectName("Primary")
        accept_btn.clicked.connect(self.accept)
        btn_row.addWidget(reject_btn)
        btn_row.addWidget(accept_btn)
        layout.addLayout(btn_row)

