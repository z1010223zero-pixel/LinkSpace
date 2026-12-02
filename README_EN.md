# LinkSpace

<div align="center">

**Empowering PCs, tablets, and phones to collaborate seamlessly as unified endpoints in a single workspace.**

[English](README_EN.md) | [简体中文](README.md)

[![Platform Windows](https://img.shields.io/badge/Platform-Windows%2010%2F11-0078D6?logo=windows)](apps/desktop)
[![Platform Android](https://img.shields.io/badge/Platform-Android%208.0+-3DDC84?logo=android)](apps/android)
[![Zero Cloud](https://img.shields.io/badge/Cloud-Zero%20Cloud%20%7C%20LAN--First-blue)]()
[![Security](https://img.shields.io/badge/Security-mDNS%20%2B%20TLS%20%2B%20TOFU-green)]()
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

</div>

## Downloads

| Platform | Version | Download |
|---|---|---|
| Windows 10 / 11 (x64) | 0.1.2 | [Installer (EXE)][win-setup] · [Portable ZIP][win-zip] |
| Android 8.0 or later | 0.1.3 | [Phone and tablet APK][android-apk] |

[Release notes and SHA-256 checksums][release]

[release]: https://github.com/z1010223zero-pixel/LinkSpace/releases/tag/v0.1.3
[win-setup]: https://github.com/z1010223zero-pixel/LinkSpace/releases/download/v0.1.3/LinkSpace-v0.1.2-windows-x64-Setup.exe
[win-zip]: https://github.com/z1010223zero-pixel/LinkSpace/releases/download/v0.1.3/LinkSpace-v0.1.2-windows-x64-portable.zip
[android-apk]: https://github.com/z1010223zero-pixel/LinkSpace/releases/download/v0.1.3/LinkSpace-v0.1.3-android.apk

---

## 📖 Introduction

**LinkSpace** is a **pure local network (LAN-First)** multi-device collaboration tool. It bridges the gap between Windows PCs and Android tablets/phones without depending on any external cloud relay, proprietary account system, or telemetry. All user data, screen streams, and control inputs **strictly never leave your local area network**.

In LinkSpace, any device can act as both controller and controlled client, enabling true **symmetric cross-device control, ultra-low latency screen mirroring, high-speed file transfers, and seamless clipboard synchronization**.

---

## ✨ Key Features

### 🖥️ 1. Symmetric Cross-Device Control
- **PC Controls Tablet**:
  - View real-time high-FPS tablet screens within a responsive PC desktop window.
  - Mouse clicks, long-press drags, and wheel scrolls map directly to native Android accessibility gestures.
  - Hardware keyboard pass-through with Pinyin IME composition and clipboard text entry.
  - Mouse right-click maps to Android Back, and middle-click maps to Home.
- **Tablet Controls PC**:
  - View the PC desktop full screen. Use the floating menu to choose direct touch, relative pointer, or view only. LinkSpace remembers the selection. Tap to left-click, hold then slide to drag, tap with two fingers to right-click, or slide two fingers to scroll.
  - On-screen touch keys, virtual software keyboard, and two-finger scroll gestures.
  - Multi-monitor picker allows switching between different PC displays in one click.

### 🚀 2. Dual-Engine Ultra-Low Latency Streaming (60+ FPS)
- **High-Performance Hardware Pipeline (Fast Mode, Default)**:
  - **Desktop DXGI Zero-Copy Capture + GPU Encoding**: Captures frames via `ddagrab` (DXGI Desktop Duplication) with GPU scaling and auto-probed `h264_nvenc` / `h264_qsv` / `h264_amf` hardware encoders, delivering framing per H.264 Access Unit (AU).
  - **Android `MediaCodec` `Surface` Hardware Decoding**: Zero-CPU-copy direct decoding onto GPU `TextureView` surfaces with Android 11+ and vendor low-latency extensions, guarded by a 2.5s first-frame watchdog that seamlessly falls back to Compatibility Mode if needed.
- **Compatibility Software Pipeline (Compat Mode, Automatic Fallback)**:
  - **Desktop**: `gdigrab` + `libx264` multi-threaded sliced encoding (`sliced-threads=1`, capped CRF + tight VBV buffer) with end-to-end `TCP_NODELAY`.
  - **Android**: Multi-threaded slice decoding (`FF_THREAD_SLICE`) via FFmpeg `libavcodec` + NEON `libswscale` `YUV420P -> RGBA` rendering, paired with 120Hz touch coalescing and instant local cursor overlay.

### 🛡️ 3. Multi-Day No-Confirm Trust & Persistent Projection
- **Customizable Trust Durations**:
  - Both PC and Android clients support user-selectable trust durations: `This session only`, `1 Day`, `3 Days`, `7 Days`, `30 Days`, and `Permanent`.
  - Re-connections within the validity window bypass confirmation prompts completely. Durations can be adjusted or revoked at any time.
- **Persistent MediaProjection**:
  - When stopping a reverse stream, LinkSpace detaches the encoder surface while caching the `MediaProjection` and `VirtualDisplay` handles.
  - Re-streaming from PC within the validity period launches instantly with **zero LinkSpace prompts and zero Android system projection dialogs**.

### 🔓 4. Lock Screen Wake & Blind PIN/Pattern Unlock Helper
- **Tablet Wake & Unlock**:
  - When PC initiates control or streaming, Android's accessibility service acquires a `WakeLock`, invokes `requestDismissKeyguard`, and dispatches an automated swipe-up unlock gesture.
  - Built-in **"Wake & Unlock"** and **"Unlock Helper"** tools in the PC viewer title bar provide an orientation-adaptive **PIN Pad** and **9-Dot Pattern Grid** to remotely unlock tablets even when Android's `FLAG_SECURE` masks the lock screen in black.
- **PC Display Wakeup**:
  - When tablet controls the PC, LinkSpace automatically wakes sleeping PC monitors via native Win32 power execution state APIs.

### 📁 5. High-Speed LAN File Transfer
- Send files directly from Windows File Explorer. Two Android phones or tablets can also pair and exchange files without a PC.
- Concurrent chunked file streaming with resume support and SHA-256 integrity verification.
- Safe auto-renaming prevents accidental overwrites on the receiver.

### 📋 6. Bidirectional Clipboard Synchronization
- Background text clipboard sync between PC and tablet.
- 500ms echo suppression loop prevention to eliminate recursive cross-device pastes.

---

## 🏗️ System Architecture

LinkSpace uses a TLS-encrypted full-duplex socket channel where JSON control messages and raw binary H.264 video frames are multiplexed:

```mermaid
graph LR
    subgraph Windows PC ["Windows Desktop (apps/desktop)"]
        UI_PC["Vue 3 + Electron Renderer"]
        Main_PC["Node.js Main Process"]
        Cap_PC["Screen Capture (GDI / Desktop Duplication)"]
        Enc_PC["FFmpeg H.264 Encoder (Sliced Threads)"]
        Win32_In["Win32 Input Injector (SendInput)"]
    end

    subgraph Android Device ["Android Tablet / Phone (apps/android)"]
        UI_Droid["Jetpack Compose UI"]
        Svc_Droid["LinkSpace Background Service"]
        Dec_Droid["StreamDecoder (libavcodec + libswscale)"]
        Proj_Droid["MediaProjection + VirtualDisplay (Cached)"]
        A11y_Droid["Accessibility Service (Gesture & Key Injection)"]
    end

    %% Network Connections
    Main_PC <== "mDNS Discovery (_linkspace._tcp)" ==> Svc_Droid
    Main_PC <== "TLS WebSocket Signaling (session/input/clipboard)" ==> Svc_Droid
    Enc_PC -- "Raw H.264 Binary Stream (TCP_NODELAY)" --> Dec_Droid
    Proj_Droid -- "Raw H.264 Binary Stream (Reverse Stream)" --> Main_PC
    Dec_Droid --> UI_Droid
    A11y_Droid --> Svc_Droid
```

---

## 🛠️ Tech Stack

| Module | Technologies | Description |
|---|---|---|
| **Desktop Core** | Electron 37 + TypeScript | Main / Renderer multi-process architecture |
| **Desktop UI** | Vue 3 + TailwindCSS | Responsive dashboard, device cards, full-screen canvas |
| **Native Integration** | Koffi (Win32 FFI) | Native input injection (`SendInput`), display wake, cursor tracker |
| **Android Client** | Kotlin 2.0 + Jetpack Compose | Declarative UI with Material 3 components |
| **Android Input** | Android Accessibility Service | System touch gestures, navigation actions, lock screen swipe unlock |
| **Android Decoder** | `MediaCodec` Surface + Bytedeco FFmpeg (`libavcodec` + `libswscale`) | Dual-engine: zero-copy GPU Surface hardware decode with automatic fallback to NEON software decode |
| **Networking** | mDNS + TLS 1.3 + WebSocket | Zero-config service discovery, mutual authentication, binary streaming |

---

## 🚀 Quick Start

### 1. Windows Desktop
- **Install.** Run the [installer][win-setup], or extract the [portable ZIP][win-zip] and launch LinkSpace. Both include FFmpeg for screen sharing.
- **Send files.** Drag one or more files from File Explorer into LinkSpace and drop them on the recipient’s device name. If its remote screen is open, you can drop files directly onto the screen. The transfer starts when the recipient chooses **Accept** on the Files page.
- **Run from Source**:
  ```bash
  cd apps/desktop
  npm install --ignore-scripts
  npm run dev
  ```

### 2. Android Client
- **Install or update.** Open the [Android APK][android-apk]. If you have a v0.1.0 through v0.1.2 build distributed by this project, choose **Update** to keep your pairings and app data.
- **Android-to-Android file transfer**: Connect both devices to the same LAN. In Devices, select the other device, tap Pair and enter the six-digit code displayed on its Overview page. Either device can then send files from device details. The recipient accepts the offer on the Files page.
- **Permissions**:
  1. Enable **LinkSpace Remote Input** Accessibility Service (required for touch input injection & lock screen unlock).
  2. Grant notification and foreground service permissions.
  3. When pairing or starting a stream, select your desired no-confirm duration (e.g., `7 Days` or `Permanent`).

### 3. Pairing & Connection
1. Connect both PC and Android devices to the **same Wi-Fi or local area network**.
2. Both devices will automatically detect each other via mDNS. Click on a device card and enter the 6-digit verification code to pair.
3. Enjoy bidirectional remote control, ultra-low latency streaming, file transfers, and clipboard syncing.

---

## 🔒 Security & Privacy

1. **Zero Cloud**: No centralized servers. Zero tracking or telemetry. Data strictly stays on your local network.
2. **End-to-End Encryption**: All traffic is encrypted over TLS with TOFU (Trust On First Use) certificate fingerprint verification.
3. **Strict Input Boundaries**: Input control requires explicit consent and can be revoked at any moment.

---

## 📚 Documentation

- [System Architecture](docs/architecture.md)
- [Communication Protocol](docs/protocol.md)
- [Threat Model & Security](docs/threat-model.md)
- [Third-Party Licenses](docs/license-inventory.md)
- [Project Roadmap](docs/roadmap.md)

---

## 📄 License

This project is licensed under the [Apache License 2.0](LICENSE).
