# HotspotBridge

[![Build Android APK](https://github.com/hosseinGith/HotspotBridge/actions/workflows/build-apk.yml/badge.svg)](https://github.com/hosseinGith/HotspotBridge/actions/workflows/build-apk.yml)

A clean, modular, authenticated local-network bridge designed to run over an **Android phone's Wi-Fi hotspot** with **zero internet access required**.

Stream **Linux/Windows desktop audio** to your Android phone's **Bluetooth A2DP headphones** with low latency, and **view/control your phone screen** directly from your desktop in dual mode (`scrcpy/ADB` or `Standalone H.264 + Accessibility`).

---

## Repository Layout

```text
HotspotBridge/
├── android-app/        # Kotlin, Jetpack Compose, Material 3, Gradle Kotlin DSL (minSdk 26)
├── desktop-app/        # Cross-platform PySide6 (Qt 6) GUI client for Linux & Windows
├── linux-client/       # Lightweight CLI scripts for Arch Linux (audio & screen)
└── .github/workflows/  # GitHub Actions workflow to test & build the Android APK
```

---

## Key Features

### 1. Authenticated, 128-bit Encrypted Control Plane
No unauthenticated open access is permitted:
- **Zero-TLS Control Channel (`TCP :8765`)**: Uses an RFC 3526 2048-bit **Diffie-Hellman** key exchange to derive a per-session **`AES-128-CTR` + `HMAC-SHA256`** authenticated cipher (Encrypt-then-MAC) — completely eliminating `AndroidKeyStore` / OpenSSL TLS handshake failures on HyperOS/Android 16 while requiring **zero external Python crypto packages**.
- **TOFU Fingerprint Pinning**: Android persists a stable SHA-256 identity fingerprint in app-private storage (`filesDir/bridge_identity_id.txt`). Desktop clients verify and pin it in `~/.config/hotspotbridge/known_hosts.json`.
- **Constant-Time Auth + Rate Limiting**: Pairing PIN (6-digit CSPRNG) or custom password is verified in constant time with per-IP rate limiting (5 failed attempts → 30 s lockout).
- **Mandatory Manual Approval**: Every valid pair request triggers an explicit on-device **Accept / Reject** prompt (in-app dialog + high-priority notification actions when backgrounded).
- **CSPRNG Session Token & Per-Device Permissions**: Connected devices appear live on Android with individual **Revoke** buttons and per-module toggles.

### 2. Low-Latency Audio Receiver (`audio_out`)
- Streams raw PCM (`48 kHz`, `16-bit signed LE`, `stereo`) over single-MTU UDP chunks (`:5005`).
- UDP socket binds **only** while an authenticated session has `audio_out` permission; unauthorized IPs or invalid 8-byte `SHA-256("hb-audio:" + session_token)` tags are dropped immediately.
- **Auto Jitter Buffer** (default ON): calibrates depth dynamically from real inter-arrival jitter (RFC 3550 estimate + rolling P95 gap) and output type (Bluetooth A2DP vs wired/speaker).
- **Manual Tuning**: Jitter buffer slider (`20–250 ms`), optional **Low Latency / Fast Track** toggle, live stats (`JitterBuf ms + AudioTrack ms`, underruns, late/out-of-order packets).
- **Always-On Background Playback**:
  - `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | MEDIA_PLAYBACK`
  - `AUDIOFOCUS_GAIN` (`USAGE_MEDIA` / `CONTENT_TYPE_MUSIC`)
  - `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY`
  - `START_STICKY` + `android:stopWithTask="false"` + `AlarmManager` auto-restart on task removal / memory clear (stops only when you explicitly tap **Stop**).

### 3. Dual-Mode Screen Control (`screen_control`)
- **`Auto` (default)**: Prefers **`scrcpy / ADB`** when available (60 fps hardware H.264), automatically falling back to **Standalone** mode when ADB is unavailable.
- **`scrcpy / ADB` mode**: Launches `scrcpy --no-audio --mouse=uhid --keyboard=uhid` so keyboard and mouse work cleanly even on **Xiaomi HyperOS** without requiring `USB debugging (Security Settings)` or a reboot. Automatically terminates `scrcpy` if revoked/disconnected on the phone.
- **`Standalone` mode**:
  - `MediaProjection` + `VirtualDisplay` + hardware `MediaCodec` H.264 (`:5006`, token-gated TCP).
  - Embedded Qt H.264 viewer (`ffmpeg` + `ffprobe` dimension probing for exact phone aspect ratios like `720×1600`).
  - Normalized `0.0..1.0` input forwarding (`tap`, `swipe`, scroll, text, `Back`, `Home`, `Recents`, `Notifications`) via `BridgeAccessibilityService`.

### 4. Cross-Platform Desktop GUI (`desktop-app/`)
- Built with **Python 3 + PySide6 (Qt 6)** matching Android's Material 3 dark palette.
- Auto-detects hotspot gateway IP (Linux via `ip route`, Windows via default Wi-Fi gateway).
- Built-in **Audio Out** device selector (PipeWire/PulseAudio monitor on Linux; WASAPI loopback on Windows), **Screen Control** mode picker & quick navigation buttons, **Settings** tab (saved pinned devices, dependency checks), and **System Tray** integration.

---

## Quick Start

### 1. Android App

**Option A — Download from GitHub Actions:**
1. Open the [**Actions**](https://github.com/hosseinGith/HotspotBridge/actions/workflows/build-apk.yml) tab (or [**Releases**](https://github.com/hosseinGith/HotspotBridge/releases)).
2. Download the **`HotspotBridge-debug-apk`** artifact and install it on your Android device (Android 8.0+ / `minSdk 26`).

**Option B — Build locally:**
Requirements: JDK 17 and Android SDK (`compileSdk 34`, `build-tools 34.0.0`).
```bash
cd android-app
JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**On-Phone Setup:**
1. Pair your Bluetooth headphones and turn on **Mobile Hotspot** (no internet needed).
2. Open **HotspotBridge**, grant notification permission, and tap **Start Bridge Service**.
3. For uninterrupted background audio on **Xiaomi / HyperOS**, enable:
   - **Battery saver → No restrictions**
   - **Autostart → ON**
   - Lock **HotspotBridge** in **Recents**
4. *(Optional, for Standalone Screen Control)* Enable **HotspotBridge Screen Control** in Android **Accessibility Settings**.

### 2. Desktop GUI (Arch Linux)

```bash
sudo pacman -S --needed python pyside6 ffmpeg scrcpy android-tools iproute2 pipewire pipewire-pulse libpulse
./desktop-app/run_linux.sh
```

1. Click **Auto IP** (or enter your phone's hotspot IP, e.g., `10.90.141.215`).
2. Enter the 6-digit PIN or custom password shown on Android.
3. Click **Connect**, confirm the SHA-256 device fingerprint on first connect, and tap **Accept** on your phone.
4. Click **Start Audio** or **Start Screen Control**.

### 3. CLI Client (`linux-client/`)

See [linux-client/README.md](linux-client/README.md) for details and dependencies.

> **Note:** The main `desktop-app/` GUI and `android-app/` both use the new **AES-128-CTR + DH** control protocol. The older standalone scripts in `linux-client/` still contain legacy TLS code.

---

## Extending with New Modules

Implement `BridgeModule` (`com.hotspotbridge.core.BridgeModule`) and register it in `BridgeService.onCreate()`:

```kotlin
moduleRegistry.register(YourCustomModule())
```

Required members: `id`, `displayName`, `description`, `isRunning`, `start(context)`, `stop()`, `onSessionsChanged(authorizedSessions)`, and `onControlMessage(session, message)`.

Future modules (clipboard sync, file transfer, media controls, custom commands) automatically inherit the encrypted control plane, manual approval flow, and live per-device permission switches.

---

## Running Unit Tests

```bash
cd android-app
JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew testDebugUnitTest --no-daemon
```

Covers:
- `ControlCipherTest` (RFC 3526 DH + `AES-128-CTR` + `HMAC-SHA256` tampering checks)
- `AuthManagerTest` (constant-time credential verification, rate limiting, module filtering)
- `JitterBufferTest` (prebuffering, packet reordering, auto-calibration)
- `ScreenControlProtocolTest` (mode negotiation, coordinate clamping, command parsing)
