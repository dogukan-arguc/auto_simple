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
- The **phone's own hotspot** was the shared network for the manual connection. Verified working. The
  automatic connection uses the unit's own Wi-Fi Direct network instead, so the hotspot should be off.
- **0.1.0 on the real phone and unit (2026-12-23): works, no stutter or freezes**, rated 10/10. Maps, music
  and WhatsApp were used. The measurement screen was not photographed.
- **First measurement (2026-12-23, 0.2.x, automatic connection):** 292 s, 8425 frames
  received, 8384 shown, 39 skipped, 0 dropped, 28.7 fps, 1.16 Mbps, decode 75 ms average and 673 ms worst,
  app CPU 17% of one core, hardware decoder, 0 restarts, cipher AES-128-GCM (not ChaCha20). Baseline to compare with.
- **The automatic connection works in the car**: with the app open, it starts once Bluetooth connects. No
  stutter felt, and Bluetooth music starts by itself. But after switching the ignition off and on, the app did
  not open when Bluetooth connected (0.2.x and 0.3.0). The user can live with opening it by hand.
- **Why (start log, 0.3.0, 2026-12-25):** the ignition does not reboot the unit (up for 11 days), it sleeps, and
  our process is gone afterwards. No event was logged between a running session and the next manual start: no
  screen off, no service restart, no Bluetooth broadcast. That fits a vendor **force-stop** (inferred, not seen
  directly), and Android gives a force-stopped app no events. The unit has no auto start setting. Opened by
  hand, the app shows video 6 to 10 s later.
- Priorities from the user: automatic connection is very important. The unit's own microphone is terrible.
  Voice commands do not matter much, so do **not** announce a motorcycle to get the phone's microphone.
- Bluetooth music is silent until the unit's own "Bluetooth Music" app has been opened once, even without
  Android Auto. After that it plays in the background, next/previous included.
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

### Measured on the unit with the probe app (2026-12-23)
- **Android 8.1 (SDK 27)**, kernel 3.18.79+, `userdebug/test-keys`, model `8227L_demo`, `armeabi-v7a` only.
- 4 cores, max 1.118 GHz. NEON, no AES instructions.
- Screen 1024x600, 160 dpi, 60 Hz. OpenGL ES 2.0. Audio out 48 kHz.
- H.264: hardware `OMX.MTK.VIDEO.DECODER.AVC` (declares 480p 163, 720p 68, 1080p 30 fps) and Google's
  software decoder. Declared rates are generic table values, not measurements.
- RAM: MemTotal is exactly 2097152 kB with only 328 MB available. A real kernel never reports the full
  round amount, so the figure is **probably faked** (assumed: 1 GB). Keep memory use tiny.
- Wi-Fi: 5 GHz works. On the phone's hotspot: 5745 MHz, 135 Mbps, -35 dBm.
- Bluetooth is visible to Android: phone connected for calls and music, and registering the Android Auto
  RFCOMM service succeeds. Native mode looks possible.
- **Port 5277 over the phone's hotspot works**: opened in 14 ms, protocol 1.7, status 0.
- Vendor software is Jancar (`com.jancar.*`), not TS MainUI.

## Protocol notes
Unofficial and reverse-engineered. Source: Open Headunit code and wiki, read 2026-12-22.
- Bluetooth cannot carry the video. It only does the initial handshake; projection runs over Wi-Fi/TCP.
- TLS over TCP with protobuf messages. The head unit is the TLS client.
- Video is announced as a fixed list: 800x480, 1280x720, 1920x1080..., at 30 or 60 fps. There is no
  bitrate field, so resolution, fps and codec are the only levers.
- Audio can be PCM or AAC-LC.
- **Headunit Server mode:** the unit dials the phone on TCP 5277. The user starts "Start head unit
  server" in Android Auto developer settings (tap Version 10 times). No Bluetooth needed, so it is the
  simplest to build. The app's manual fallback.
- **Native mode:** Bluetooth RFCOMM, UUID `4de17a00-52cb-11e6-bdf4-0800200c9a66`. The unit sends its
  IP/port and Wi-Fi credentials; the phone joins and dials the unit (5288 in Open Headunit). Automatic,
  but needs working Bluetooth on the unit. The app's automatic connection. Messages are a 2 byte length,
  a 2 byte type and protobuf; see `Handshake`.
- The phone starts Native mode on a Bluetooth *connect event*. If the link is already up when our app
  starts, it may never call; restarting the unit's Bluetooth creates the event.
- Vehicle type 3 (motorcycle) is the only type that may come without a microphone, and then the phone uses
  its own. The phone remembers the type per vehicle id. Rejected by the user: it could affect routes.
- Before Android 10 the only way to ask for 5 GHz Wi-Fi Direct is the hidden `setWifiP2pChannels`, while no
  group exists. The unit cannot report which band it got.
- A unit that hosts a network but has joined none keeps scanning, which can cost dropouts. No fix without root.
- Android Auto rejects a head unit that announces no 16 kHz mono system audio sink, or no microphone (one
  exception, below).
- Acknowledge only video data messages, not codec configuration.
- Losing and regaining video focus makes the phone restart the stream with a keyframe.
- Android Auto 17.4+ blocks the older helper-app wireless triggers. Use only the two modes above.

## Known pitfalls on similar hardware
- MT8163 unit with 2.4 GHz Wi-Fi: heavy stutter while Bluetooth was connected, none with it off
  (Open Headunit #964). A later build that changed hands-free link handling fixed it for the reporter.
- Wi-Fi scans during projection line up with dropouts (#1009).
- An AC8227L unit (`8227L_demo:8.1.0`) with vendor app `com.ts.MainUI` needed "work mode 0" for sound
  and wheel keys (#1455). Our firmware is from another vendor family (JC...), so it may differ.

## App design (`app/`)
Plain Java, no libraries, one activity.
- `Session`: connection, TLS, framing and protocol. Reader thread plus a sender thread. Dials 5277 or takes
  over a connection from `Wireless`.
- `Wireless`: waits for the phone on Bluetooth and on port 5288. `Handshake` is the Bluetooth talk, free of
  Android classes. `WifiGroup` starts the Wi-Fi Direct network, only once the phone has called.
- `StartReceiver`: opens the app at boot, on wake-up or when the known phone's Bluetooth connects.
- `WatchService`: foreground service that keeps the process alive and hears the screen turning on. No timers.
- `StartLog`: last 40 start and connection events, in Settings. The way to diagnose ignition problems.
- `Settings`: open automatically, Bluetooth music app to visit briefly.
- `Video`: `MediaCodec` straight to a `SurfaceView`. Draws only the newest decoded frame.
- `Proto`: minimal protobuf. `Tls`: client engine, prefers ChaCha20 because the CPU has no AES.
- `Stats`: counters shown only after a session ends. Compare these before and after each change.
- Asks for 800x480, 30 fps, H.264. No per-frame allocation of large buffers, no logging.
- Music and guidance are not announced, so the phone should play them over Bluetooth at no cost to us.
- Driving status is always "unrestricted" and night mode follows the clock: the unit offers no real signals.
- `res/raw/headunit_*.pem` is the public head unit identity that open source Android Auto projects share.

### Milestones
1. Done: probe app.
2. Done: app 0.1.0, video and touch. Works in the car.
3. Done: app 0.2.x, automatic connection and Bluetooth music opener. Works in the car. No voice commands:
   microphone requests are refused.
4. Tried: app 0.3.0, open by itself after the ignition. Does not work in the car, see "Why" above.
   Notification access does not help either: in the emulator Android did not bring the app back after a
   force-stop (0 of 12), only after a second one. Untried: choosing the app as the unit's navigation app, and
   finding the vendor's exception list through adb (`userdebug` build, so `adb root` may work).
5. Audio over Wi-Fi only if Bluetooth audio proves bad.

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
- Build and check: `./gradlew :app:assembleRelease :app:lintRelease --parallel -q`
- Test without a phone: run `tools/fake_phone.py` and an Android 8.1 emulator. On the emulator, as root,
  redirect the port: `iptables -t nat -A OUTPUT -p tcp --dport 5277 -j DNAT --to-destination 10.0.2.2:5277`
- The same script with `DIAL=port` plays a phone that connects to us. `tools/HandshakeCheck.java` checks the
  Bluetooth talk; the commands are in its header.
- `signing/` holds the release key and is git-ignored. **Back it up, never commit it**: with another key,
  updates will not install over the existing app.
- Root `*.jpg` photos are git-ignored: they show the serial number and a face reflection.
