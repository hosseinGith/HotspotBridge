# HotspotBridge — Arch Linux Audio Sender

Zero-bloat Python 3 client that captures desktop audio from PipeWire / PulseAudio and streams low-latency raw PCM over UDP to the HotspotBridge Android app.

## 1. Install Dependencies (Arch Linux)

No `pip` packages are required — `bridge_audio.py` uses only the Python 3 standard library.

```bash
sudo pacman -S --needed python iproute2 pipewire pipewire-pulse libpulse
```

Verify the PipeWire-Pulse monitor tools are available:

```bash
python3 bridge_audio.py --list-sinks
```

## 2. Connect & Stream Audio

1. Enable your Android phone's **Wi-Fi Hotspot** (no internet / mobile data needed).
2. Connect your Arch Linux laptop to that hotspot Wi-Fi.
3. Open **HotspotBridge** on Android and tap **Start Bridge Service**.
4. Run the sender client with auto gateway detection:

```bash
python3 bridge_audio.py --auto-ip --stats
```

5. On first connection:
   - Verify the **SHA-256 TLS certificate fingerprint** shown in the terminal matches the Android app, then press `y`. (Pinned to `~/.config/hotspotbridge/known_hosts.json` for future runs.)
   - Enter the 6-digit PIN (or custom password) shown on Android.
   - Tap **Accept** in the Android pairing prompt (in-app dialog or notification action).
6. Desktop audio immediately streams to your Android phone and plays out your connected **Bluetooth headphones**.

## Common Options

```bash
# Specify hotspot IP and explicit cert fingerprint (non-interactive safe)
python3 bridge_audio.py --host 192.168.43.1 --pin 123456 --pin-cert AA:BB:CC:...

# Choose a specific sink monitor
python3 bridge_audio.py --auto-ip --sink-monitor alsa_output.pci-0000_00_1f.3.analog-stereo.monitor

# Use pw-record instead of parec
python3 bridge_audio.py --auto-ip --capture-backend pw-record

# Tune chunk duration (default 5 ms -> 976-byte UDP packet, zero IP fragmentation)
python3 bridge_audio.py --auto-ip --chunk-ms 4 --stats
```

## 3. Dual-Mode Screen Control (`bridge_screen.py`)

Optional packages on Arch Linux for screen viewing & remote control:

```bash
# scrcpy/ADB mode (preferred lowest latency, 60 fps) + Standalone H.264 viewer
sudo pacman -S --needed scrcpy ffmpeg python-pygame
```

Run with automatic mode negotiation (`scrcpy` if reachable via ADB, otherwise `standalone` H.264 + Accessibility):

```bash
python3 bridge_screen.py --auto-ip --mode auto
```

Force a specific mode:

```bash
python3 bridge_screen.py --auto-ip --mode scrcpy
python3 bridge_screen.py --auto-ip --mode standalone
```

### Standalone Controls (`pygame` window)
- **Left click**: tap
- **Left drag**: swipe
- **Mouse wheel**: vertical scroll swipe
- **Right click / `Esc`**: Back
- **`Alt+H`**: Home • **`Alt+R`**: Recents • **`Alt+N`**: Notifications
- **Keyboard typing / `Enter`**: inject text into focused input (or clipboard fallback)

*(If `python-pygame` is not installed, `bridge_screen.py` falls back to `ffplay` in view-only mode.)*
