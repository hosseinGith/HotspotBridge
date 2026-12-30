"""Dark Material 3 Qt stylesheet matching the HotspotBridge Android app."""

DARK_STYLESHEET = """
QWidget {
    background-color: #0B1220;
    color: #E2E8F0;
    font-family: "Inter", "Segoe UI", "Noto Sans", sans-serif;
    font-size: 13px;
}

QMainWindow, QDialog {
    background-color: #0B1220;
}

QFrame#Card {
    background-color: #111B2E;
    border: 1px solid #1E293B;
    border-radius: 14px;
}

QLabel#Title {
    font-size: 20px;
    font-weight: 700;
    color: #F8FAFC;
    background: transparent;
}

QLabel#CardTitle {
    font-size: 14px;
    font-weight: 600;
    color: #F1F5F9;
    background: transparent;
}

QLabel#Muted {
    color: #94A3B8;
    font-size: 12px;
    background: transparent;
}

QLabel#Mono {
    font-family: "JetBrains Mono", "Cascadia Mono", "Consolas", monospace;
    color: #2DD4BF;
    background: transparent;
}

QLabel#BadgeOff {
    background-color: #1B2942;
    color: #94A3B8;
    border-radius: 10px;
    padding: 3px 10px;
    font-size: 11px;
    font-weight: 700;
}

QLabel#BadgeLive {
    background-color: #134E4A;
    color: #99F6E4;
    border-radius: 10px;
    padding: 3px 10px;
    font-size: 11px;
    font-weight: 700;
}

QLabel#BadgeWarn {
    background-color: #78350F;
    color: #FDE68A;
    border-radius: 10px;
    padding: 3px 10px;
    font-size: 11px;
    font-weight: 700;
}

QLabel#BadgeErr {
    background-color: #7F1D1D;
    color: #FECACA;
    border-radius: 10px;
    padding: 3px 10px;
    font-size: 11px;
    font-weight: 700;
}

QLineEdit, QComboBox, QSpinBox {
    background-color: #1B2942;
    border: 1px solid #334155;
    border-radius: 8px;
    padding: 7px 10px;
    color: #E2E8F0;
    selection-background-color: #134E4A;
}

QLineEdit:focus, QComboBox:focus, QSpinBox:focus {
    border: 1px solid #2DD4BF;
}

QPushButton {
    background-color: #1B2942;
    border: 1px solid #334155;
    border-radius: 8px;
    padding: 8px 14px;
    color: #E2E8F0;
    font-weight: 600;
}

QPushButton:hover {
    background-color: #243554;
    border-color: #475569;
}

QPushButton:disabled {
    color: #64748B;
    background-color: #131E33;
    border-color: #1E293B;
}

QPushButton#Primary {
    background-color: #2DD4BF;
    color: #042F2E;
    border: none;
}

QPushButton#Primary:hover {
    background-color: #5EEAD4;
}

QPushButton#Danger {
    background-color: #7F1D1D;
    color: #FECACA;
    border: 1px solid #991B1B;
}

QPushButton#Danger:hover {
    background-color: #991B1B;
}

QTabWidget::pane {
    border: none;
    background: transparent;
}

QTabBar::tab {
    background: #111B2E;
    color: #94A3B8;
    padding: 8px 16px;
    margin-right: 6px;
    border-radius: 8px;
    font-weight: 600;
}

QTabBar::tab:selected {
    background: #134E4A;
    color: #99F6E4;
}

QListWidget {
    background-color: #0F172A;
    border: 1px solid #1E293B;
    border-radius: 8px;
    padding: 4px;
}

QCheckBox {
    spacing: 8px;
    background: transparent;
}

QCheckBox::indicator {
    width: 16px;
    height: 16px;
    border-radius: 4px;
    border: 1px solid #475569;
    background: #1B2942;
}

QCheckBox::indicator:checked {
    background: #2DD4BF;
    border-color: #2DD4BF;
}

QScrollArea {
    background: transparent;
    border: none;
}

QScrollBar:vertical {
    background: transparent;
    width: 8px;
    margin: 4px 0;
}

QScrollBar::handle:vertical {
    background: #334155;
    border-radius: 4px;
    min-height: 28px;
}

QScrollBar::handle:vertical:hover {
    background: #475569;
}

QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical {
    height: 0px;
}

QScrollBar::add-page:vertical, QScrollBar::sub-page:vertical {
    background: transparent;
}
"""

