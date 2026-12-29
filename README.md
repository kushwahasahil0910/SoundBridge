# SoundBridge

Streams the audio playing on one Android phone (Sender) to another (Receiver) over local Wi-Fi.
One APK, both roles. No cloud, internet or root.

## Status: read this first
| Part | Verified? |
|---|---|
| `:core` (pairing, encryption, protocol, UDP audio, jitter buffer) | Compiled; 13 unit tests pass on a desktop JVM with Kotlin 2.0.21 |
| `:app` (capture, Opus, playback, services, UI) | **Never compiled or run.** No Android SDK was available |
| Gradle configuration and dependency versions | **Never resolved** |

Expect that the first build may show errors. Send the full error text back to get them fixed.

## Build
**Android Studio:** use a version that supports Android Gradle plugin 9.5. Open this folder, let it sync,
then *Build > Build APK(s)*. Needs JDK 17+ and Android SDK 37.1.

**Command line:** `./gradlew :core:test :app:assembleDebug` (set `ANDROID_HOME` first).

**No computer setup:** push this folder to a new GitHub repository. The *Build APK* action runs
on push; download `SoundBridge-debug-apk` from the run's page.

APK path: `app/build/outputs/apk/debug/app-debug.apk`

## Install
Copy the same APK to both phones and open it (allow "install unknown apps"), or `adb install -r app-debug.apk`.
Android 10 or newer.

## First use
1. Put both phones on the same Wi-Fi, or connect one to the other's hotspot.
2. Phone B: plug in the speaker, open the app, **Start as Receiver > Start receiving**.
3. Phone A: **Start as Sender**, then scan B's QR code (or tap B in the list and compare the 6-digit code).
4. Phone A: accept the screen/audio capture prompt, then play music.
5. Use Play/Pause, Next and Previous on Phone A. No extra permission is needed.

## Limits set by Android
- **Sender screen lock:** Android 15 QPR1 and later stop media projection when the phone locks, which ends capture.
  Use **Pocket mode** (black screen, phone stays unlocked; do not press power). On Android 10-14 test normal screen-off.
  The receiver is designed to play with its screen locked.
- **Consent:** capture must be approved every time streaming starts.
- **Blocked apps:** an app can forbid capture, and calls are not captured. The app warns when music is playing but only silence arrives.
- **Media commands:** sent like headset buttons; not every music app supports every one. The track title is not shown.
- **Play Protect:** the app does not request notification access, because Play Protect can block sideloaded apps that do.
- **Latency:** 100-200 ms is the target, not a measurement. Bluetooth output adds noticeably more.

## Design notes
- Play, Pause, Next and Previous are sent as media key events on Phone A, so they need no network round trip.
  Volume and mute travel to Phone B.
- "Silence this phone" sets Phone A's media volume to 0 while streaming. If the receiver goes silent on your
  phone model, turn it off in Settings and use earphones on Phone A instead. If the app is force-closed, raise the volume by hand.
- Transport: TCP for control, UDP for Opus (20 ms frames). ECDH P-256 and AES-256-GCM.
  QR pairing uses a one-time 256-bit secret; list pairing uses a committed 6-digit comparison code.
  The crypto uses standard primitives in a custom handshake that has not had an independent audit.
- Jitter buffer: starts near 100 ms, grows on dropouts (up to 400 ms), shrinks slowly on a calm network.
- Not included: Wi-Fi Direct setup screen (use a router or hotspot), sync across several receivers.

## Layout
```
core/  plain Kotlin: Crypto, Session (handshake), Wire (messages), AudioTransport, JitterBuffer
app/   data/ (DataStore, Keystore)  net/ (NSD)  audio/  media/  service/  ui/ (MVVM, Compose)
```

## Debugging
`adb logcat --pid=$(adb shell pidof com.soundbridge)`

| Symptom | Check |
|---|---|
| Receiver not listed | Same Wi-Fi; router "AP/client isolation" off; VPN off; use the QR code |
| "not paired or QR code expired" | Unpair on both phones, scan the new QR |
| Connected but silent | Receiver volume and mute; try another music app; turn off "Silence this phone" |
| Choppy audio | Use 5 GHz Wi-Fi; lower the bitrate |
| Stops after a while | Set the app's battery use to Unrestricted on both phones |

## Test checklist (none of these have been run on devices)
- [ ] Music from A plays on B
- [ ] Volume slider, +/−, hardware keys and mute change B
- [ ] Play/Pause and Next/Previous control A's player
- [ ] Receiver locked: audio continues
- [ ] Sender in pocket mode, and locked on Android 14 or older
- [ ] Wi-Fi off for 10 s, then on: stream resumes
- [ ] 3.5 mm, USB-C and Bluetooth output
- [ ] Mobile data off on both (no internet)
- [ ] Different Android versions
- [ ] An app that blocks capture shows the warning
