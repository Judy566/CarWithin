# CarWithin for Android

**English** · [简体中文](README.md) · [CarWithin project home](../README.en.md)

CarWithin receives the system CarLife interface on the same Android phone and provides local preview, touch input, and dashboard projection: Ninebot, Tailing, and ZEEHO over Wi-Fi Direct, and CFMOTO over its hotspot with a PXC session.

## Download and install

Choose a version with an Android APK from [GitHub Releases](https://github.com/xmz28/CarWithin/releases), then open the APK and follow the Android installation prompts. The minimum installation target is Android 8.0 (API 26). Same-phone CarLife also requires a compatible system car connectivity component. The first version was tested with OPPO Car+. Compatibility with other phones, OS versions, and Car+ versions requires device testing.

## Quick start

1. Enable Wi-Fi on the phone and put the dashboard into its projection or connected navigation mode.
2. From CarWithin's home screen, open Current output and select the dashboard profile. Ninebot, Tailing, and ZEEHO use Wi-Fi Direct: scan and connect, granting Android's nearby-device or location permission. CFMOTO uses the dashboard hotspot instead: join CFMOTO-xxxxxx in system Wi-Fi settings, then confirm the phone and dashboard addresses here.
3. Return home and tap Start local CarLife. After opening Car+, return to CarWithin to view the interface or enter fullscreen. The app sends video to the connected dashboard and tries to reconnect to the last verified dashboard on a later launch.
4. If the dashboard stays blank, try the moving test pattern in Current output. Stop CarLife from the home screen when finished.

Settings offers 20, 25, and 30 FPS for local CarLife and the Ninebot 5-inch profile. Actual rates depend on the phone and dashboard. Other profiles use their own presets.

## Compatibility

| Device or feature | Verification |
|---|---|
| OPPO PHB110, Android 16 | Local CarLife display and touch input verified |
| Ninebot KZ110 5-inch | CarLife display verified through the OPPO phone |
| Ninebot 7-inch and 4.3-inch | Experimental profiles, hardware verification pending |
| Tailing 4.3-inch and ZEEHO 6.2-inch | Protocol presets included, CarWithin hardware verification pending |
| CFMOTO 6.2-inch | PXC session included, hardware verification pending |
| CFMOTO 5-inch | PXC session included, hardware verification pending |

### CFMOTO 5-inch and 6.2-inch

CFMOTO does not use Wi-Fi Direct, so setup differs from the other dashboards:

1. Leave the dashboard on its Phone Link page and quit the official projection app so ports 10920/10921/10922 are free.
2. Join the dashboard hotspot (SSID such as CFMOTO-xxxxxx) in system Wi-Fi settings.
3. In Current output choose CFMOTO 6.2-inch or 5-inch, confirm the phone address is the Wi-Fi address, and keep or edit the dashboard address (it defaults to the subnet's `.1`).
4. Use Moving test pattern for a quick check, or start CarLife and tap Send CarLife.

CFMOTO uses its own PXC session: the phone is the server on 10920 (video), 10921 (media), and 10922 (control), probes the dashboard on 10930, then answers channel selection, RSA identity, and SN checks before delivering one H.264 frame per dashboard request. The 6.2-inch panel is 1024×515 and is encoded at 1024×516; the 5-inch panel is 800×386. Allow nearby-device/local network access for CarWithin, and quit the official projection app if the video stays blank.

## Build from source

Open this directory in Android Studio with JDK 21 and Android SDK 37. On the first build, the Gradle Wrapper downloads its configured Gradle version and dependencies.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Use gradlew.bat on Windows. The Debug APK is under app/build/outputs/apk/debug/. Sign distributable builds with your own release key. Version name and build number are defined in app/build.gradle.kts.

About → Check for updates reads update.json from the repository's Latest release. A standalone Android release that isn't marked Latest is available through the GitHub Releases page.

The project is distributed under the repository's [AGPL-3.0](../LICENSE). See the [Android third-party notices](THIRD_PARTY_NOTICES.md).
