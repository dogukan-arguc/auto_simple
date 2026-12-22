# auto_simple

## Goal
A very lightweight Android Auto receiver (head unit) app for one specific old aftermarket car screen.
Headunit Revived (now "Open Headunit") was tried on it and stutters too much. The point of this project
is to put the **minimum possible load on the hardware**. When a feature and performance conflict,
performance wins.

## Working agreements
- Code, comments, UI text, docs and commits: **English**. Chat with the user: **Turkish**.
- Connection: **wireless only** (Wi-Fi and/or Bluetooth). Phone and unit can be on the same network.
- **No USB.** Plugging the phone into the unit's USB always raises a "low power, check the cable" style
  warning on the phone. Cause unknown (weak port, cable, or charge-only wiring).
- Label facts as verified or assumed. Do not trust what the unit says about itself.

## Phone and usage (from the user, 2026-12-22)
- Samsung S22 Ultra, Android 16, One UI 8.0, Android Auto 18.2.664664 (so the 17.4+ limits apply).
- The **phone's own hotspot** is the shared network. This is the main risk for Headunit Server mode.
- APKs reach the unit through its browser, from this repo's **GitHub Releases** page.

## Target device
Read from the unit's own "About" screen (`car_spec1.jpg` to `car_spec3.jpg`):

| Field | Reported value |
|---|---|
| Platform | ac8227l |
| CPU | ARMv7 Processor rev 3 (v7l) |
| RAM / storage | 2 GB / 16 GB |
| Android version | 11 (**do not trust, see below**) |
| "Audio processor" | MT6323L (actually MediaTek's power-management chip with audio codec) |
| Bluetooth | 4.1 |
| Positioning | GPS |
| ID | C1_ADC |
| VID | JCAC10003-OC2-20412011210 |
| MCU version | JCNU20-0-2022.01.06_15:17 |
| System version | JCAC10003-OC2-V1.0.15R6-220406_1513-JJ |
| CAN version | empty |

The screen labels 2 GB as "data storage"; "2 GB + 16 GB" suggests it means RAM.

### Likely reality (from other AC8227L units, NOT verified on this one)
- **Android 8.1 (SDK 27), not 11.** Reverse-engineered AC8227L units claiming Android 10 or 11 were
  really SDK 27, on a 3.18 kernel.
- 4x Cortex-A7 at about 1.3 GHz, 32-bit only (`armeabi-v7a`), no hardware AES instructions.
- Weak Mali GPU, 1024x600 display.
- Wi-Fi possibly 2.4 GHz only, sharing a radio with Bluetooth.
- RAM can be faked too; check `/proc/meminfo`.

### Must verify on the unit
Via ADB, or a small probe APK if ADB is unavailable:
- `getprop ro.build.version.sdk`, `ro.product.cpu.abi`, `ro.board.platform`
- `/proc/meminfo`, `/proc/cpuinfo`, `wm size`, `wm density`
- H.264 decoders: name, hardware or software, supported sizes and frame rates
- 5 GHz Wi-Fi support
- Whether Android's `BluetoothAdapter` really reaches the Bluetooth radio, or it sits on a separate
  module hidden from apps (decides whether automatic connection is possible)
- Which vendor app owns audio routing

## Protocol notes
Unofficial and reverse-engineered. Source: Open Headunit code and wiki, read 2026-12-22.
- Bluetooth cannot carry the video. It only does the initial handshake; projection runs over Wi-Fi/TCP.
- TLS over TCP with protobuf messages. The head unit is the TLS client.
- Video is announced as a fixed list: 800x480, 1280x720, 1920x1080..., at 30 or 60 fps. There is no
  bitrate field, so resolution, fps and codec are the only levers.
- Audio can be PCM or AAC-LC.
- **Headunit Server mode:** the unit dials the phone on TCP 5277. The user starts "Start head unit
  server" in Android Auto developer settings (tap Version 10 times). No Bluetooth needed, so it is the
  simplest to build. Reported to often fail when the phone itself is the hotspot.
- **Native mode:** Bluetooth RFCOMM, UUID `4de17a00-52cb-11e6-bdf4-0800200c9a66`. The unit sends its
  IP/port and Wi-Fi credentials; the phone joins and dials the unit (5288 in Open Headunit). Automatic,
  but needs working Bluetooth on the unit.
- Android Auto 17.4+ blocks the older helper-app wireless triggers. Use only the two modes above.

## Known pitfalls on similar hardware
- MT8163 unit with 2.4 GHz Wi-Fi: heavy stutter while Bluetooth was connected, none with it off
  (Open Headunit #964). A later build that changed hands-free link handling fixed it for the reporter.
- Wi-Fi scans during projection line up with dropouts (#1009).
- An AC8227L unit (`8227L_demo:8.1.0`) with vendor app `com.ts.MainUI` needed "work mode 0" for sound
  and wheel keys (#1455). Our firmware is from another vendor family (JC...), so it may differ.

## Design direction (proposed)
- Request 800x480 at 30 fps, H.264. Upscale in the display hardware.
- Hardware `MediaCodec` straight to a `SurfaceView`. No OpenGL, no TextureView, no overlays.
- Reuse buffers; no per-frame allocation. Few threads. Keep queues short.
- Prefer AAC audio on 2.4 GHz, compare CPU cost with PCM.
- One activity with plain Views. No Compose, Material, AppCompat, navigation or image libraries.
- `minSdk 21`, `armeabi-v7a`. Decide behaviour by capability checks, not by reported version.
- No logging in the hot path of release builds.

### Proposed milestones
1. Probe APK (`probe/`, written): real device facts, plus a test of port 5277 over the phone hotspot.
2. Connect through Headunit Server, video and touch only. Measure fps, dropped frames and CPU.
3. Audio, then microphone.
4. Automatic connection through Native mode, if Bluetooth allows it.

## References
- https://github.com/andreknieriem/open-headunit (AGPL-3.0: distributing an app that copies its code
  means releasing ours under AGPL too)
- https://github.com/aa-proxy/aa-proxy-rs (wireless handshake)
- https://github.com/f1xpl/aasdk (C++ protocol library)
- https://github.com/sandrrei/ac8227l-headunit and https://github.com/ebjerk01/ff5000-ac8227l-re
  (AC8227L internals)

## Dev environment (Windows)
- Android SDK in `%LOCALAPPDATA%\Android\Sdk`: platform 36, build-tools 36.0.0, adb. Not on PATH.
- `java` on PATH is Java 8. Builds need `JAVA_HOME` set to the Temurin JDK 17 in
  `C:\Program Files\Eclipse Adoptium`.
- Build and check: `./gradlew :probe:assembleRelease :probe:lintRelease --parallel -q`
- `signing/` holds the release key and is git-ignored. **Back it up, never commit it**: with another key,
  updates will not install over the existing app.
- Root `*.jpg` photos are git-ignored: they show the serial number and a face reflection.
