# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Development background

Android-only fork of [xmz28/CarWithin](https://github.com/xmz28/CarWithin). The development target is **Xiaomi 14 running CarWith → CFMOTO 150AURA 6.2″ dashboard** only. The inherited Ninebot / Tailing / Zeeho / QJMotor code paths stay in the tree for upstream compatibility, but they are legacy: do not use them to drive design decisions or extend them unless explicitly asked. The iOS app and upstream docs were removed. License is AGPL-3.0.

Single app module (`:app`), Kotlin + Java mixed, Jetpack Compose UI. All user-facing text and code comments are Chinese; keep new UI strings consistent.

## Commands

Toolchain: JDK 21, Android SDK 37 (`compileSdk 37`), Gradle 9.4.1 via wrapper, AGP 9.2.1, Kotlin 2.2.10. `minSdk 26`, `targetSdk 36`.

```sh
./gradlew testDebugUnitTest          # JVM unit tests (fast loop)
./gradlew lintDebug                  # Android lint
./gradlew assembleDebug              # debug APK → app/build/outputs/apk/debug/
./gradlew testDebugUnitTest lintDebug assembleDebug   # full pre-release check
```

Run one unit test class / method:

```sh
./gradlew testDebugUnitTest --tests "com.example.carwithin.CfmotoModelTest"
./gradlew testDebugUnitTest --tests "com.example.carwithin.FramePacingTest.*"
```

Instrumented tests (Compose UI / end-to-end; need a connected device or emulator):

```sh
./gradlew connectedDebugAndroidTest
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.example.carwithin.CfmotoUiE2eTest
```

### APK build gate (mandatory)

Before any APK-producing Gradle task (`assemble*`, `bundle*`, `package*`, `install*`, `build`), the source must be committed and HEAD must carry the tag `v<versionName>` (e.g. `v1.8.1`). `.claude/hooks/require-version-tag.sh` enforces both checks for builds launched through Claude Code and blocks the command otherwise:

- `git status --porcelain` must be empty (no uncommitted or untracked changes);
- `refs/tags/v<versionName>` must resolve to HEAD (a tag on an older commit is rejected — bump the version instead of moving it).

Non-APK tasks (`testDebugUnitTest`, `lintDebug`, etc.) and `--dry-run` are unaffected. The same sequence must be followed for builds started from a terminal or Android Studio, even though the hook only sees Claude Code commands.

Release sequence:

1. Bump `versionCode` / `versionName` in `app/build.gradle.kts`.
2. `git add -A && git commit -m "chore(release): vX.Y.Z"`
3. `git tag -a vX.Y.Z -m "vX.Y.Z"`
4. Build the APK.

The tag format is fixed to `v<versionName>`: existing tags follow it and `AndroidUpdates` only accepts `v<major>[.<minor>[.<patch>]]`.

Debug APKs use the debug key and can overwrite-install upgrades. Version fields live in `app/build.gradle.kts`; release publication also needs `update.json` plus the APK attached to a GitHub Release (the in-app updater reads the latest release).

## Architecture

The app is two independent protocol halves joined by `ProjectionService`:

```
CarLife engine on the phone                Dashboard (instrument)
CarLifeLink (7 TCP channels)  ──►  MirrorSession  ──►  EasyConnPxcConnection / TailingConnection / UDP+KCP
        │                              ▲
        ├─ SurfaceAvcDecoder → preview SurfaceView
        └─ H264Decoder / AvcTap ───────┘
```

### Service and state

`ProjectionService` is the owner of everything: `P2pController`, `WifiApConnector`, the `CarLifeSession` (CarLife receive), the active `InstrumentOutput` (dashboard sender), and `HandlebarBridge`. It is a `specialUse` foreground service, exposes `ProjectionState` via `StateFlow`, persists settings in `SharedPreferences` (`projection`, `handlebar`, `devlog`), and posts all UI state updates to the main thread. `MainActivity` binds to it and renders all pages (HOME, OUTPUT, SETTINGS, ABOUT, HISTORY, DIAGNOSTICS, FULLSCREEN) in one Compose activity.

Only one route/output exists at a time. `onRouteChanged` tears the output down; `startOutputWhenReady` delays CFMOTO output until CarLife reports its canvas so the direct path can be chosen before encoding starts.

### CarLife receive

`vendor/carlife/CarLifeLink.java` (derived from CarNine, Apache-2.0) is the CarLife 2.0 HU-side stack. It acts as the car head unit and connects to the phone's CarLife engine over seven local TCP channels (CMD 7240, VIDEO 8240, MEDIA 9240, TTS 9241, VR 9242, TOUCH 9340, DATA 9440), performing version negotiation, RSA/AES encryption negotiation, video init and reverse touch. The engine may listen on loopback or on the phone's Wi-Fi/P2P IPv4, so `ProjectionService.localCarLifeCandidates()` probes loopback first, then Wi-Fi/P2P interfaces — never peer addresses.

`ProjectionService.CarLifeSession` is the callback sink:
- every Annex-B frame goes to `SurfaceAvcDecoder` for the phone preview;
- when instrument output is active, frames go either to `H264Decoder` (CPU decode → `VideoPreview` Bitmap → re-encode) or into the `AvcTap` queue for the CFMOTO direct path;
- `hasPicture` becomes true only after a keyframe with SPS/PPS; health probes and `DevLog` incidents key off this.

### Instrument output

`MirrorSession.run()` is the single orchestration point. It branches on `StreamProfile.Transport` / `Codec`:

- `EASYCONN_TCP` → `EasyConnPxcConnection`: phone listens on TCP 10920 (H.264 pull), 10921 (media config), 10922 (control); probes dashboard 10930 (fallback 10915–10935) with `0x70000010`, dashboard connects back, then RSA HUID + SN identity negotiation and runtime canvas/FPS config (`withNegotiated`).
- `TAILING_TCP` / `ZEEHO_TCP` → `TailingConnection`: same reverse-TCP PXC topology, JPEG for Tailing and H.264 for Zeeho.
- `DIRECT` / `KCP` → UDP 5012 (video) + 5013 (RTCP) with `NinebotProtocol` / `NinebotJpegProtocol`; `Kcp` wraps video in the reliable-UDP layer for the 7″ meter.
- H.264 encoding goes through `GpuEncoderSurface` (Surface input) with a YUV fallback; `FramePacing` decides when to submit frames and is unit-tested independently.

**CFMOTO direct passthrough (default on):** if CarLife's reported canvas exactly equals the dashboard canvas negotiated over PXC, `MirrorSession` calls `tap.claim()` and forwards Annex-B access units untouched (`runPassthrough`), skipping decode/Bitmap/re-encode. It waits up to 4 s for the CarLife canvas, starts only on a keyframe, injects SPS/PPS when missing, repeats the last frame when the phone stops sending (static screen), and falls back to transcode when sizes differ or the tap fails. `ProjectionService.setPassthrough()` gates it.

### Configuration model

`InstrumentModel` (in `InstrumentOutput.kt`) maps each dashboard to a `StreamProfile`, the CarLife request canvas, peer-name matching (`DeviceCatalog`), and `isEasyConn` / `isCfmoto` behavior. `StreamProfile` is an immutable record of width/height/fps/bitrate/rotation/scale/codec/transport with presets and validation. Adding a dashboard type normally means: add an `InstrumentModel` entry + `StreamProfile` preset + name matcher, then support its transport if it is new.

Important: `StreamProfile` requires even width/height. The 150AURA reports 1024×515, but the encoded/requested canvas is 1024×514. PXC runtime negotiation overrides preset dimensions.

`Target` (name + MAC) and `P2pController` validate the selected Wi-Fi Direct owner before exposing a `Route(target, iface, local, remote, network)`; `WifiApConnector` produces the same `Route` for dashboard-as-AP (WPA2/QR) connections.

### Handlebar bridge (CFMOTO, experimental)

`HandlebarBridge` does **not** use the P2P link. It observes AVRCP events delivered over Bluetooth: ▲/▼ arrive as absolute-volume changes (it pins the volume, reads the direction, then restores), while OK/◀/▶ arrive through a registered `MediaSession`. Gestures (single/double/long) are detected and mapped, then sent to the phone's CarWith/Car+ as CarLife hard-key frames (`0x68008`) via `CarLifeLink.hardKey()`. It runs only for CFMOTO models while a CarLife session is active, and restores normal volume/media behavior when stopped.

### Diagnostics log

`DevLog` is the black box, enabled by default: JSON Lines written to app-private storage through `MmapLineWriter`, one round per process, 64 MiB shards, 1 GiB directory cap, 4-digit session id, dedup, and a 10-second dashboard snapshot. Non-normal disconnects, ≥3 s frame stalls (`ProjectionService.healthProbe`), and failures freeze the last 3 minutes into `incident/`. High-frequency per-frame data must never be logged directly — use `DevLog.i` for notable events, `DevLog.event` for structured diagnostics, `DevLog.incident` for failures, and the dash snapshot for rates. The in-app export merges rounds + incidents and shares to WeChat/Android share sheet via `FileProvider`.

## Project conventions and gotchas

- `namespace = com.example.carwithin` but `applicationId = com.xmz28.carwithin`. The application ID is also used by the PXC probe (`PxcAutoStartProbe`) and the updater; do not change one without the others.
- Keep protocol/pure-Java logic free of Android APIs where possible — `StreamProfile`, `Target`, `PxcAutoStartProbe`, `TailingProtocol`, `FramePacing`, `MmapLineWriter` are covered by JVM unit tests. Android-dependent code is tested through `androidTest`.
- Tests are JUnit4. Kotlin tests use backtick BDD names; `androidTest` contains Compose end-to-end tests that assert real UI text (Chinese) and persisted prefs.
- All network/session work runs off the main thread (`receiver`/`sender` executors and session threads). UI callbacks go through `main.post`; never block or touch Compose state from a protocol thread.
- `docs/` holds the protocol investigations, performance analysis, and adaptation records. When changing a protocol behavior, canvas rule, or handlebar path, update the matching doc.
- `deliverables/` and `reference/` are gitignored local artifacts (packaged APKs, upstream research); do not treat them as source.
