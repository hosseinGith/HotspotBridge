"""Main HotspotBridge Desktop Dashboard Window with System Tray integration."""

from __future__ import annotations

import sys
import threading
from typing import Optional

from PySide6.QtCore import Qt, Signal
from PySide6.QtGui import QAction, QColor, QIcon, QPainter, QPixmap
from PySide6.QtWidgets import (
    QCheckBox,
    QComboBox,
    QFormLayout,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QListWidget,
    QMainWindow,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QSpinBox,
    QSystemTrayIcon,
    QTabWidget,
    QVBoxLayout,
    QWidget,
)

from core.audio_sender import AudioOutSender, list_audio_loopback_devices
from core.config import (
    AppConfig,
    load_config,
    load_known_hosts,
    save_config,
    save_known_hosts,
)
from core.network import detect_hotspot_gateway_ip, find_matching_adb_serial, probe_tools
from core.protocol import BridgeConnection
from core.screen_client import H264StreamReceiver, ScrcpyRunner
from ui.dialogs import FingerprintVerifyDialog
from ui.screen_viewer import ScreenViewerWindow


def make_app_icon() -> QIcon:
    pm = QPixmap(64, 64)
    pm.fill(Qt.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.Antialiasing, True)
    p.setBrush(QColor("#0E1726"))
    p.setPen(Qt.NoPen)
    p.drawRoundedRect(2, 2, 60, 60, 14, 14)
    p.setBrush(QColor("#2DD4BF"))
    p.drawEllipse(22, 22, 20, 20)
    p.end()
    return QIcon(pm)


def make_card() -> tuple[QFrame, QVBoxLayout]:
    frame = QFrame()
    frame.setObjectName("Card")
    layout = QVBoxLayout(frame)
    layout.setContentsMargins(16, 14, 16, 14)
    layout.setSpacing(10)
    return frame, layout


class MainWindow(QMainWindow):
    sig_conn_state = Signal(str, str)
    sig_module_state = Signal(str, dict)
    sig_module_response = Signal(str, dict)
    sig_audio_stats = Signal(int, int, float, str)
    sig_audio_error = Signal(str)
    sig_verify_fp = Signal(str, str, object, object, object)
    sig_scrcpy_exit = Signal(int)
    sig_stream_closed = Signal(str)

    def __init__(self) -> None:
        super().__init__()
        self.cfg: AppConfig = load_config()
        self._quitting = False
        self._screen_active = False

        self.setWindowTitle("HotspotBridge Desktop")
        self.setWindowIcon(make_app_icon())
        self.setMinimumSize(380, 320)
        self.resize(500, 620)

        self.conn = BridgeConnection(
            on_state=lambda s, msg: self.sig_conn_state.emit(s, msg),
            on_module_state=lambda m, data: self.sig_module_state.emit(m, data),
            on_module_response=lambda m, data: self.sig_module_response.emit(m, data),
            on_verify_fingerprint=self._ask_verify_fingerprint_blocking,
        )
        self.audio = AudioOutSender(
            on_stats=lambda pkts, kbps, gap, st: self.sig_audio_stats.emit(pkts, kbps, gap, st),
            on_error=lambda err: self.sig_audio_error.emit(err),
        )
        self.scrcpy = ScrcpyRunner(on_exit=lambda code: self.sig_scrcpy_exit.emit(code))
        self.viewer: Optional[ScreenViewerWindow] = None
        self.stream_rx = H264StreamReceiver(
            on_frame=self._on_video_frame,
            on_status=self._on_video_status,
            on_closed=lambda reason: self.sig_stream_closed.emit(reason),
        )

        self._connect_signals()
        self._build_ui()
        self._build_tray()
        self._refresh_audio_devices()
        self._refresh_known_hosts()
        self._refresh_tool_status()

        if not self.cfg.last_host:
            detected = detect_hotspot_gateway_ip()
            if detected:
                self.host_input.setText(detected)

        if self.cfg.auto_connect and self.host_input.text().strip() and self.secret_input.text().strip():
            self._on_connect_clicked()

    def _connect_signals(self) -> None:
        self.sig_conn_state.connect(self._handle_conn_state)
        self.sig_module_state.connect(self._handle_module_state)
        self.sig_module_response.connect(self._handle_module_response)
        self.sig_audio_stats.connect(self._handle_audio_stats)
        self.sig_audio_error.connect(self._handle_audio_error)
        self.sig_verify_fp.connect(self._show_verify_dialog)
        self.sig_scrcpy_exit.connect(self._handle_scrcpy_exit)
        self.sig_stream_closed.connect(self._handle_stream_closed)

    def _build_ui(self) -> None:
        root = QWidget()
        self.setCentralWidget(root)
        outer = QVBoxLayout(root)
        outer.setContentsMargins(16, 14, 16, 14)
        outer.setSpacing(12)

        # Header
        hdr = QHBoxLayout()
        title_col = QVBoxLayout()
        title_col.setSpacing(2)
        title = QLabel("HotspotBridge")
        title.setObjectName("Title")
        subtitle = QLabel("Encrypted local hotspot audio & screen bridge")
        subtitle.setObjectName("Muted")
        title_col.addWidget(title)
        title_col.addWidget(subtitle)
        hdr.addLayout(title_col)
        hdr.addStretch()
        self.state_badge = QLabel("DISCONNECTED")
        self.state_badge.setObjectName("BadgeOff")
        hdr.addWidget(self.state_badge, 0, Qt.AlignVCenter)
        outer.addLayout(hdr)

        tabs = QTabWidget()
        outer.addWidget(tabs, 1)
        tabs.addTab(self._wrap_scroll(self._build_dashboard_tab()), "Dashboard")
        tabs.addTab(self._wrap_scroll(self._build_settings_tab()), "Settings")

    def _wrap_scroll(self, content: QWidget) -> QScrollArea:
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        scroll.setWidget(content)
        return scroll

    def _build_dashboard_tab(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(0, 10, 6, 8)
        lay.setSpacing(12)

        # Connection card
        conn_card, c_lay = make_card()
        c_title = QLabel("Connection")
        c_title.setObjectName("CardTitle")
        c_lay.addWidget(c_title)

        host_row = QHBoxLayout()
        self.host_input = QLineEdit(self.cfg.last_host)
        self.host_input.setPlaceholderText("Hotspot IP (e.g. 192.168.43.1)")
        self.port_input = QSpinBox()
        self.port_input.setRange(1024, 65535)
        self.port_input.setValue(self.cfg.control_port)
        self.port_input.setFixedWidth(84)
        auto_ip_btn = QPushButton("Auto IP")
        auto_ip_btn.clicked.connect(self._on_auto_ip)
        host_row.addWidget(self.host_input, 1)
        host_row.addWidget(self.port_input)
        host_row.addWidget(auto_ip_btn)
        c_lay.addLayout(host_row)

        auth_row = QHBoxLayout()
        self.secret_input = QLineEdit(self.cfg.saved_secret if self.cfg.remember_secret else "")
        self.secret_input.setPlaceholderText("6-digit PIN or password")
        self.secret_input.setEchoMode(QLineEdit.Password)
        self.device_name_input = QLineEdit(self.cfg.device_name)
        self.device_name_input.setPlaceholderText("Device name")
        auth_row.addWidget(self.secret_input, 1)
        auth_row.addWidget(self.device_name_input, 1)
        c_lay.addLayout(auth_row)

        self.remember_chk = QCheckBox("Remember PIN/password locally")
        self.remember_chk.setChecked(self.cfg.remember_secret)
        c_lay.addWidget(self.remember_chk)

        self.conn_status_lbl = QLabel("Ready to connect")
        self.conn_status_lbl.setObjectName("Muted")
        c_lay.addWidget(self.conn_status_lbl)

        self.connect_btn = QPushButton("Connect")
        self.connect_btn.setObjectName("Primary")
        self.connect_btn.clicked.connect(self._on_connect_clicked)
        c_lay.addWidget(self.connect_btn)
        lay.addWidget(conn_card)

        # Audio Out card
        audio_card, a_lay = make_card()
        a_hdr = QHBoxLayout()
        a_title = QLabel("Audio Out (audio_out)")
        a_title.setObjectName("CardTitle")
        self.audio_badge = QLabel("IDLE")
        self.audio_badge.setObjectName("BadgeOff")
        a_hdr.addWidget(a_title)
        a_hdr.addStretch()
        a_hdr.addWidget(self.audio_badge)
        a_lay.addLayout(a_hdr)

        dev_row = QHBoxLayout()
        self.audio_device_combo = QComboBox()
        refresh_audio_btn = QPushButton("Refresh")
        refresh_audio_btn.clicked.connect(self._refresh_audio_devices)
        dev_row.addWidget(self.audio_device_combo, 1)
        dev_row.addWidget(refresh_audio_btn)
        a_lay.addLayout(dev_row)

        self.audio_notice_lbl = QLabel("")
        self.audio_notice_lbl.setObjectName("Muted")
        self.audio_notice_lbl.setWordWrap(True)
        a_lay.addWidget(self.audio_notice_lbl)

        self.audio_stats_lbl = QLabel("0 pkt/s  •  0 kbps  •  max gap 0.0 ms")
        self.audio_stats_lbl.setObjectName("Mono")
        a_lay.addWidget(self.audio_stats_lbl)

        self.audio_toggle_btn = QPushButton("Start Audio")
        self.audio_toggle_btn.setEnabled(False)
        self.audio_toggle_btn.clicked.connect(self._on_toggle_audio)
        a_lay.addWidget(self.audio_toggle_btn)
        lay.addWidget(audio_card)

        # Screen Control card
        scr_card, s_lay = make_card()
        s_hdr = QHBoxLayout()
        s_title = QLabel("Screen Control (screen_control)")
        s_title.setObjectName("CardTitle")
        self.screen_badge = QLabel("IDLE")
        self.screen_badge.setObjectName("BadgeOff")
        s_hdr.addWidget(s_title)
        s_hdr.addStretch()
        s_hdr.addWidget(self.screen_badge)
        s_lay.addLayout(s_hdr)

        mode_row = QHBoxLayout()
        mode_lbl = QLabel("Mode:")
        mode_lbl.setObjectName("Muted")
        self.screen_mode_combo = QComboBox()
        self.screen_mode_combo.addItem("Auto (prefer scrcpy/ADB)", "auto")
        self.screen_mode_combo.addItem("scrcpy / ADB only", "scrcpy")
        self.screen_mode_combo.addItem("Standalone (H.264 + Accessibility)", "standalone")
        idx = self.screen_mode_combo.findData(self.cfg.screen_mode)
        if idx >= 0:
            self.screen_mode_combo.setCurrentIndex(idx)
        self.screen_mode_combo.currentIndexChanged.connect(self._save_ui_prefs)
        mode_row.addWidget(mode_lbl)
        mode_row.addWidget(self.screen_mode_combo, 1)
        s_lay.addLayout(mode_row)

        self.screen_info_lbl = QLabel("Standalone: 720p @ 30 fps H.264  •  scrcpy: up to 60 fps")
        self.screen_info_lbl.setObjectName("Muted")
        s_lay.addWidget(self.screen_info_lbl)

        self.screen_toggle_btn = QPushButton("Start Screen Control")
        self.screen_toggle_btn.setEnabled(False)
        self.screen_toggle_btn.clicked.connect(self._on_toggle_screen)
        s_lay.addWidget(self.screen_toggle_btn)

        quick_row = QHBoxLayout()
        for label, action in (("Back", "back"), ("Home", "home"), ("Recents", "recents"), ("Notifs", "notifications")):
            btn = QPushButton(label)
            btn.clicked.connect(lambda _=False, a=action: self._send_global_action(a))
            quick_row.addWidget(btn)
        s_lay.addLayout(quick_row)
        lay.addWidget(scr_card)

        lay.addStretch()
        return page

    def _build_settings_tab(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(0, 10, 6, 8)
        lay.setSpacing(12)

        pref_card, p_lay = make_card()
        pt = QLabel("Preferences")
        pt.setObjectName("CardTitle")
        p_lay.addWidget(pt)
        form = QFormLayout()
        self.chunk_spin = QSpinBox()
        self.chunk_spin.setRange(2, 7)
        self.chunk_spin.setSuffix(" ms")
        self.chunk_spin.setValue(self.cfg.chunk_ms)
        self.chunk_spin.valueChanged.connect(self._save_ui_prefs)
        form.addRow("UDP audio chunk:", self.chunk_spin)

        self.lat_spin = QSpinBox()
        self.lat_spin.setRange(5, 40)
        self.lat_spin.setSuffix(" ms")
        self.lat_spin.setValue(self.cfg.capture_latency_ms)
        self.lat_spin.valueChanged.connect(self._save_ui_prefs)
        form.addRow("Linux capture buffer:", self.lat_spin)
        p_lay.addLayout(form)

        self.auto_connect_chk = QCheckBox("Auto-connect on launch")
        self.auto_connect_chk.setChecked(self.cfg.auto_connect)
        self.auto_connect_chk.toggled.connect(self._save_ui_prefs)
        p_lay.addWidget(self.auto_connect_chk)

        self.start_min_chk = QCheckBox("Start minimized to system tray")
        self.start_min_chk.setChecked(self.cfg.start_minimized)
        self.start_min_chk.toggled.connect(self._save_ui_prefs)
        p_lay.addWidget(self.start_min_chk)
        lay.addWidget(pref_card)

        hosts_card, h_lay = make_card()
        ht = QLabel("Pinned Devices (TLS TOFU)")
        ht.setObjectName("CardTitle")
        h_lay.addWidget(ht)
        self.hosts_list = QListWidget()
        h_lay.addWidget(self.hosts_list)
        rm_btn = QPushButton("Remove Selected Pin")
        rm_btn.setObjectName("Danger")
        rm_btn.clicked.connect(self._remove_selected_host)
        h_lay.addWidget(rm_btn)
        lay.addWidget(hosts_card)

        tools_card, t_lay = make_card()
        tt = QLabel("System Tool Status")
        tt.setObjectName("CardTitle")
        t_lay.addWidget(tt)
        self.tools_lbl = QLabel("")
        self.tools_lbl.setObjectName("Mono")
        self.tools_lbl.setWordWrap(True)
        t_lay.addWidget(self.tools_lbl)
        lay.addWidget(tools_card)

        lay.addStretch()
        return page

    def _build_tray(self) -> None:
        self.tray = QSystemTrayIcon(make_app_icon(), self)
        self.tray.setToolTip("HotspotBridge Desktop")
        menu = self.tray.contextMenu()
        if menu is None:
            from PySide6.QtWidgets import QMenu
            menu = QMenu(self)
            self.tray.setContextMenu(menu)
        self.tray_connect_action = QAction("Connect", self)
        self.tray_connect_action.triggered.connect(self._on_connect_clicked)
        self.tray_audio_action = QAction("Toggle Audio", self)
        self.tray_audio_action.triggered.connect(self._on_toggle_audio)
        self.tray_screen_action = QAction("Toggle Screen", self)
        self.tray_screen_action.triggered.connect(self._on_toggle_screen)
        show_action = QAction("Open Dashboard", self)
        show_action.triggered.connect(self._restore_window)
        quit_action = QAction("Quit", self)
        quit_action.triggered.connect(self._quit_app)
        menu.addAction(show_action)
        menu.addSeparator()
        menu.addAction(self.tray_connect_action)
        menu.addAction(self.tray_audio_action)
        menu.addAction(self.tray_screen_action)
        menu.addSeparator()
        menu.addAction(quit_action)
        self.tray.activated.connect(
            lambda reason: self._restore_window() if reason == QSystemTrayIcon.Trigger else None
        )
        if QSystemTrayIcon.isSystemTrayAvailable():
            self.tray.show()

    def _restore_window(self) -> None:
        self.showNormal()
        self.raise_()
        self.activateWindow()

    def _notify(self, title: str, message: str) -> None:
        if hasattr(self, "tray") and QSystemTrayIcon.isSystemTrayAvailable():
            self.tray.showMessage(title, message, QSystemTrayIcon.Information, 3500)

    def _save_ui_prefs(self) -> None:
        self.cfg.last_host = self.host_input.text().strip()
        self.cfg.control_port = self.port_input.value()
        self.cfg.device_name = self.device_name_input.text().strip() or self.cfg.device_name
        self.cfg.remember_secret = self.remember_chk.isChecked()
        self.cfg.saved_secret = self.secret_input.text() if self.cfg.remember_secret else ""
        self.cfg.chunk_ms = self.chunk_spin.value()
        self.cfg.capture_latency_ms = self.lat_spin.value()
        self.cfg.screen_mode = str(self.screen_mode_combo.currentData())
        self.cfg.auto_connect = self.auto_connect_chk.isChecked()
        self.cfg.start_minimized = self.start_min_chk.isChecked()
        if self.audio_device_combo.currentData():
            self.cfg.audio_device = str(self.audio_device_combo.currentData())
        save_config(self.cfg)

    def _on_auto_ip(self) -> None:
        ip = detect_hotspot_gateway_ip()
        if ip:
            self.host_input.setText(ip)
            self.conn_status_lbl.setText(f"Auto-detected hotspot gateway: {ip}")
        else:
            self.conn_status_lbl.setText("Could not detect gateway IP. Connect to hotspot first.")

    def _refresh_audio_devices(self) -> None:
        devices, notice = list_audio_loopback_devices()
        self.audio_device_combo.clear()
        for dev_id, label in devices:
            self.audio_device_combo.addItem(label, dev_id)
        if self.cfg.audio_device:
            idx = self.audio_device_combo.findData(self.cfg.audio_device)
            if idx >= 0:
                self.audio_device_combo.setCurrentIndex(idx)
        self.audio_notice_lbl.setText(notice or "")
        self.audio_notice_lbl.setVisible(bool(notice))

    def _refresh_known_hosts(self) -> None:
        self.hosts_list.clear()
        hosts = load_known_hosts()
        for host_key, fp in sorted(hosts.items()):
            self.hosts_list.addItem(f"{host_key}  —  {fp[:24]}…")

    def _remove_selected_host(self) -> None:
        item = self.hosts_list.currentItem()
        if not item:
            return
        host_key = item.text().split("  —  ", 1)[0]
        hosts = load_known_hosts()
        hosts.pop(host_key, None)
        save_known_hosts(hosts)
        self._refresh_known_hosts()

    def _refresh_tool_status(self) -> None:
        tools = probe_tools()
        lines = []
        for name in ("ffmpeg", "scrcpy", "adb", "parec", "pw-record"):
            status = "OK" if tools.get(name) else "MISSING"
            lines.append(f"{name:<10} {status}")
        self.tools_lbl.setText("\n".join(lines))

    def _ask_verify_fingerprint_blocking(
        self, host_key: str, actual_fp: str, prev_fp: Optional[str]
    ) -> bool:
        done = threading.Event()
        result = [False]
        self.sig_verify_fp.emit(host_key, actual_fp, prev_fp, done, result)
        done.wait()
        return result[0]

    def _show_verify_dialog(
        self,
        host_key: str,
        actual_fp: str,
        prev_fp: Optional[str],
        done: threading.Event,
        result: list[bool],
    ) -> None:
        dlg = FingerprintVerifyDialog(host_key, actual_fp, prev_fp, parent=self)
        result[0] = dlg.exec() == FingerprintVerifyDialog.Accepted
        self._refresh_known_hosts()
        done.set()

    def _on_connect_clicked(self) -> None:
        if self.conn.is_connected:
            self._stop_all_modules()
            self.conn.disconnect(notify_state=True)
            return

        host = self.host_input.text().strip()
        secret = self.secret_input.text().strip()
        if not host:
            QMessageBox.warning(self, "Missing IP", "Enter your Android hotspot IP or click Auto IP.")
            return
        if not secret:
            QMessageBox.warning(self, "Missing PIN", "Enter the 6-digit pairing PIN or password from Android.")
            return

        self.cfg.add_recent_host(host)
        self._save_ui_prefs()

        port = self.port_input.value()
        dev_name = self.device_name_input.text().strip() or self.cfg.device_name
        threading.Thread(
            target=self.conn.connect,
            args=(host, port, dev_name, secret, ["audio_out", "screen_control"]),
            daemon=True,
        ).start()

    def _handle_conn_state(self, state: str, message: str) -> None:
        self.conn_status_lbl.setText(message)
        if state == "connected":
            self.state_badge.setText("CONNECTED")
            self.state_badge.setObjectName("BadgeLive")
            self.connect_btn.setText("Disconnect")
            self.connect_btn.setObjectName("Danger")
            self.tray_connect_action.setText("Disconnect")
            self.audio_toggle_btn.setEnabled("audio_out" in self.conn.approved_modules)
            self.screen_toggle_btn.setEnabled("screen_control" in self.conn.approved_modules)
            self._notify("HotspotBridge", message)
            self._refresh_known_hosts()
        elif state in ("connecting", "pending"):
            self.state_badge.setText("CONNECTING" if state == "connecting" else "WAITING")
            self.state_badge.setObjectName("BadgeWarn")
            self.connect_btn.setEnabled(False)
            if state == "pending":
                self._notify("HotspotBridge", message)
        else:
            self._stop_all_modules()
            self.state_badge.setText("REVOKED" if state == "revoked" else ("ERROR" if state == "error" else "DISCONNECTED"))
            self.state_badge.setObjectName("BadgeErr" if state in ("revoked", "error") else "BadgeOff")
            self.connect_btn.setText("Connect")
            self.connect_btn.setObjectName("Primary")
            self.connect_btn.setEnabled(True)
            self.tray_connect_action.setText("Connect")
            self.audio_toggle_btn.setEnabled(False)
            self.screen_toggle_btn.setEnabled(False)
            if state in ("revoked", "error"):
                self._notify("HotspotBridge", message)
        self.state_badge.style().unpolish(self.state_badge)
        self.state_badge.style().polish(self.state_badge)
        self.connect_btn.style().unpolish(self.connect_btn)
        self.connect_btn.style().polish(self.connect_btn)
        if state == "connected":
            self.connect_btn.setEnabled(True)

    def _on_toggle_audio(self) -> None:
        if self.audio.is_running:
            self.audio.stop()
            self.audio_toggle_btn.setText("Start Audio")
            self.audio_badge.setText("IDLE")
            self.audio_badge.setObjectName("BadgeOff")
        elif self.conn.is_connected and "audio_out" in self.conn.approved_modules:
            dev_id = str(self.audio_device_combo.currentData() or "")
            self.audio.start(
                host=self.conn.host,
                udp_port=self.conn.audio_udp_port,
                session_token=self.conn.session_token,
                device_id=dev_id,
                chunk_ms=self.chunk_spin.value(),
                capture_latency_ms=self.lat_spin.value(),
            )
            self.audio_toggle_btn.setText("Stop Audio")
            self.audio_badge.setText("STREAMING")
            self.audio_badge.setObjectName("BadgeLive")
        self.audio_badge.style().unpolish(self.audio_badge)
        self.audio_badge.style().polish(self.audio_badge)

    def _handle_audio_stats(self, pkts: int, kbps: int, max_gap: float, status: str) -> None:
        self.audio_stats_lbl.setText(f"{pkts} pkt/s  •  {kbps} kbps  •  max gap {max_gap:.1f} ms")
        if status == "Stopped":
            self.audio_toggle_btn.setText("Start Audio")
            self.audio_badge.setText("IDLE")
            self.audio_badge.setObjectName("BadgeOff")
            self.audio_badge.style().unpolish(self.audio_badge)
            self.audio_badge.style().polish(self.audio_badge)

    def _handle_audio_error(self, err: str) -> None:
        self.audio_stats_lbl.setText(f"Error: {err}")
        self._notify("HotspotBridge Audio", err)

    def _on_toggle_screen(self) -> None:
        if self._screen_active:
            self._stop_screen()
            return
        if not self.conn.is_connected or "screen_control" not in self.conn.approved_modules:
            return
        client_mode = str(self.screen_mode_combo.currentData())
        serial = find_matching_adb_serial(self.conn.host) if probe_tools().get("scrcpy") else None
        self.conn.send_module_control(
            "screen_control",
            {
                "action": "negotiate",
                "client_mode": client_mode,
                "scrcpy_available": bool(serial),
            },
        )
        self.screen_badge.setText("NEGOTIATING")
        self.screen_badge.setObjectName("BadgeWarn")
        self.screen_badge.style().unpolish(self.screen_badge)
        self.screen_badge.style().polish(self.screen_badge)

    def _stop_screen(self) -> None:
        self._screen_active = False
        self.scrcpy.stop()
        self.stream_rx.stop()
        if self.viewer is not None:
            self.viewer.close()
            self.viewer = None
        if self.conn.is_connected:
            self.conn.send_module_control("screen_control", {"action": "stop_standalone"})
        self.screen_toggle_btn.setText("Start Screen Control")
        self.screen_badge.setText("IDLE")
        self.screen_badge.setObjectName("BadgeOff")
        self.screen_badge.style().unpolish(self.screen_badge)
        self.screen_badge.style().polish(self.screen_badge)

    def _stop_all_modules(self) -> None:
        if self.audio.is_running:
            self.audio.stop()
        if self._screen_active or self.scrcpy.is_running or self.stream_rx.is_running:
            self._stop_screen()

    def _handle_module_state(self, module_id: str, msg: dict) -> None:
        if module_id == "audio_out" and "enabled" in msg:
            enabled = bool(msg["enabled"])
            self.audio_toggle_btn.setEnabled(enabled and self.conn.is_connected)
            if not enabled and self.audio.is_running:
                self.audio.stop()
                self._notify("HotspotBridge", "`audio_out` paused by phone.")
        elif module_id == "screen_control":
            event = msg.get("event")
            if event == "projection_ready" and self._screen_active:
                self._open_standalone_viewer()
            elif event == "projection_denied":
                self._stop_screen()
                self._notify("HotspotBridge", "Screen capture permission denied on phone.")
            elif "enabled" in msg:
                enabled = bool(msg["enabled"])
                self.screen_toggle_btn.setEnabled(enabled and self.conn.is_connected)
                if not enabled and self._screen_active:
                    self._stop_screen()
                    self._notify("HotspotBridge", "`screen_control` disabled by phone.")

    def _handle_module_response(self, module_id: str, payload: dict) -> None:
        if module_id != "screen_control":
            return
        if "mode" in payload:
            mode = payload.get("mode", "unavailable")
            self.conn.screen_tcp_port = int(payload.get("stream_port", self.conn.screen_tcp_port))
            if mode == "scrcpy":
                serial = find_matching_adb_serial(self.conn.host)
                if serial and self.scrcpy.start(serial, with_audio=self.cfg.scrcpy_audio):
                    self._screen_active = True
                    self.screen_toggle_btn.setText("Stop Screen Control")
                    self.screen_badge.setText("SCRCPY")
                    self.screen_badge.setObjectName("BadgeLive")
                else:
                    self.screen_badge.setText("ERROR")
                    self.screen_badge.setObjectName("BadgeErr")
                    self.screen_info_lbl.setText("scrcpy/ADB unavailable for this IP.")
            elif mode == "standalone":
                self._screen_active = True
                self.screen_toggle_btn.setText("Stop Screen Control")
                self.conn.send_module_control("screen_control", {"action": "start_standalone"})
            else:
                self.screen_badge.setText("UNAVAILABLE")
                self.screen_badge.setObjectName("BadgeErr")
                self.screen_info_lbl.setText("Requested mode unavailable on phone/PC.")
            self.screen_badge.style().unpolish(self.screen_badge)
            self.screen_badge.style().polish(self.screen_badge)
        elif "state" in payload:
            state = payload.get("state")
            if state == "streaming_ready":
                self._open_standalone_viewer()
            elif state == "awaiting_projection_consent":
                self.screen_badge.setText("CONSENT")
                self.screen_badge.setObjectName("BadgeWarn")
                self.screen_info_lbl.setText("Accept the Screen Capture prompt on your phone…")
                self.screen_badge.style().unpolish(self.screen_badge)
                self.screen_badge.style().polish(self.screen_badge)

    def _open_standalone_viewer(self) -> None:
        if self.viewer is None:
            self.viewer = ScreenViewerWindow(
                on_input=lambda ev: self.conn.send_module_control("screen_control", {"action": "input", **ev})
            )
            self.viewer.closed_by_user.connect(self._stop_screen)
        self.viewer.show()
        self.screen_badge.setText("STANDALONE")
        self.screen_badge.setObjectName("BadgeLive")
        self.screen_badge.style().unpolish(self.screen_badge)
        self.screen_badge.style().polish(self.screen_badge)
        self.stream_rx.start(self.conn.host, self.conn.screen_tcp_port, self.conn.session_token)

    def _on_video_frame(self, rgb: bytes, width: int, height: int) -> None:
        if self.viewer is not None:
            self.viewer.frame_ready.emit(rgb, width, height)

    def _on_video_status(self, text: str) -> None:
        self.screen_info_lbl.setText(text)
        if self.viewer is not None:
            self.viewer.status_changed.emit(text)

    def _handle_stream_closed(self, reason: str) -> None:
        self.screen_info_lbl.setText(reason)
        if self._screen_active:
            self._stop_screen()

    def _handle_scrcpy_exit(self, _code: int) -> None:
        if self._screen_active:
            self._stop_screen()

    def _send_global_action(self, action: str) -> None:
        if self.conn.is_connected and "screen_control" in self.conn.approved_modules:
            self.conn.send_module_control(
                "screen_control",
                {"action": "input", "event": "global_action", "name": action},
            )

    def closeEvent(self, event) -> None:  # noqa: N802
        self._save_ui_prefs()
        if not self._quitting and QSystemTrayIcon.isSystemTrayAvailable():
            event.ignore()
            self.hide()
            self._notify("HotspotBridge", "Minimized to system tray.")
            return
        self._stop_all_modules()
        self.conn.disconnect()
        super().closeEvent(event)

    def _quit_app(self) -> None:
        self._quitting = True
        self._save_ui_prefs()
        self._stop_all_modules()
        self.conn.disconnect()
        self.tray.hide()
        self.close()
        from PySide6.QtWidgets import QApplication
        QApplication.quit()

