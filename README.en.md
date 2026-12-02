# CarWithin (Android · CFMOTO fork)

This repository is a **fork** of [xmz28/CarWithin](https://github.com/xmz28/CarWithin), focused on the Android side and on projecting the phone screen to CFMOTO instrument clusters over the private PXC session.

The upstream project targets iOS + Android: it runs CarPlay locally on an iPhone and can also send the picture to LAN devices or supported dashboards. The original `App/` (iOS) sources are kept here as a protocol reference; all changes live in `android/`.

- Upstream: https://github.com/xmz28/CarWithin (AGPL-3.0)
- This fork: https://github.com/Judy566/CarWithin
- Package `com.xmz28.carwithin`, minSdk 26 / targetSdk 36

[简体中文](README.md)

## What this fork adds

- **CFMOTO PXC session**: joins the dashboard hotspot, listens on 10920 (video) / 10921 (media) / 10922 (control), probes 10930 and lets the dashboard connect back; the control channel negotiates channel selection, identity and SN, the media channel configures capture, the video channel pulls H.264 frame by frame with 114 requests.
- **Frame pacing aligned with the official client**: 114 requests go into a size-1 blocking queue and are consumed right before a frame is written, one request per frame. No request means the dashboard left the projection page, so the session ends.
- **Panel profiles from the dashboard's own capture request**: 5-inch (800 wide), 1024×480 narrow panel (25fps / 2.5Mbps), 6.2-inch (1024×516).
- **Local CarLife sender**: CarLife plaintext 3.0 and OPPO Car+ 4.0 (attestation + AES), with detection and launch of CarWith / CarLife+ / Car+ / vivo / Honor.
- **Handlebar control**: MediaSession plus a system volume observer; single click to step, triple click for OK / back, 140 ms multi-click window by default.
- **Diagnostics**: timestamped rolling log (1 MB rotation) with one-tap export from the About page.

## Install

Download `CarWithin-x.y.z-release.apk` from [Releases](https://github.com/Judy566/CarWithin/releases/latest) and install over the previous build (same signing key). Allow "install unknown apps" the first time.

## In-app update

`update.json` in the repository root is the update manifest; the APK is attached to a Release. The client tries three channels with the same URL, falling back when one fails: direct `raw.githubusercontent.com`, `gh-proxy.com`, `ghproxy.net`. Downloads are verified against `sha256` before handing over to the system installer.

## Build

```bash
cd android
./gradlew :app:assembleRelease
```

Requires JDK 17+ and the Android SDK (compileSdk 37). Signing config lives in `android/keystore.properties`; no keystore is committed here.

## License

AGPL-3.0, see [LICENSE](LICENSE). Upstream attribution is preserved; third-party notices (CarNine, KCP, MotoScreen) ship under `android/app/src/main/assets/licenses`.

## Disclaimer

Private vehicle protocols are used for personal interoperability research only. They may break with firmware updates, and behaviour differs across models and years. Use at your own risk; never operate the app while riding.
