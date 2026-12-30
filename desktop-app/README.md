# HotspotBridge Desktop GUI (`desktop-app/`)

Cross-platform **PySide6 (Qt 6)** desktop client for **Linux (Arch / PipeWire)** and **Windows (10/11 WASAPI)** matching the Android app's dark Material 3 palette.

No terminal required after initial setup.

## Features
- **Cross-platform Hotspot Auto-IP**: Linux (`ip route`) and Windows (`ipconfig` / `route print` / `netsh`).
- **TLS 1.2/1.3 + Visual Fingerprint Verification Dialog**: Pin on first use or warn on changed cert — zero terminal prompts.
- **Audio Out (`audio_out`)**:
  - Linux: PipeWire / PulseAudio sink monitor (`parec` / `pw-record`).
  - Windows: WASAPI system audio loopback (`PyAudioWPatch`).
  - Live `pkt/s`, `kbps`, and `max gap ms` stats.
- **Screen Control (`screen_control`)**:
  - `Auto` (prefer `scrcpy`/ADB, fallback to Standalone), `scrcpy/ADB only`, or `Standalone only`.
  - Built-in Qt H.264 viewer (decoded via `ffmpeg`) with tap, swipe, scroll, keyboard typing, `Esc` Back, `Alt+H` Home, `Alt+R` Recents, `Alt+N` Notifications.
  - Background `scrcpy --no-audio` launch (`CREATE_NO_WINDOW` on Windows) terminated immediately on Disconnect / Revoke.
- **System Tray**: Minimize/close to tray with Connect/Disconnect, Audio/Screen toggles, Quit, and desktop notifications.
- **Settings**: Pinned TLS hosts manager, UDP chunk size (`2–7 ms`), Linux capture buffer latency, auto-connect, start minimized, and external tool status (`ffmpeg`, `scrcpy`, `adb`, `parec`, `pw-record`).

## Setup & Run

### Arch Linux
```bash
sudo pacman -S --needed pyside6 ffmpeg libpulse pipewire-pulse iproute2
# Optional for scrcpy/ADB mode:
sudo pacman -S --needed scrcpy android-tools

cd desktop-app
./run_linux.sh
```

To add to your app launcher, edit the `Exec=` path in `hotspotbridge.desktop` and copy it to `~/.local/share/applications/`.

### Windows 10 / 11
1. Install Python 3.10+ (check **Add Python to PATH**).
2. Optional: install `ffmpeg` and `scrcpy` (e.g. via `winget install Gyan.FFmpeg Genymobile.scrcpy`).
3. Double-click **`run_windows.bat`** — it creates `.venv`, installs `PySide6` + `PyAudioWPatch`, and launches HotspotBridge with no console window.

## Building Standalone Binaries (PyInstaller)

```bash
cd desktop-app
pip install pyinstaller
python3 build_executable.py
```

Outputs:
- **Linux**: `desktop-app/dist/HotspotBridge`
- **Windows**: `desktop-app/dist/HotspotBridge.exe`

