# amphora-plugin-itch

Standalone **itch.io** Companion Plugin APK (`build.amphora.plugin.itch`, plugin ID `io.itch`) for [Amphora](https://github.com/amphora-build/amphora), built exclusively on the published `build.amphora:amphora-plugin-api` contract.

## Properties

- **Zero storage permissions**: all downloads and ZIP extractions write directly through the host's `IFileBroker` (`ParcelFileDescriptor`).
- **Zero credential leakage**: your itch.io API key stays in this APK's private UID (`allowBackup="false"`); Amphora never sees it.
- **Process-death & resume safe**: downloads write to `.part` files inside the host's game directory with HTTP `Range` resumption and on-disk task persistence, surviving both host and plugin restarts (`attachInstall`).
- **Android 14+ UIDT Job**: anchors long transfers with `JobInfo.Builder.setUserInitiated(true)`.

## Build & Test

`build.amphora:amphora-plugin-api` resolves directly from Maven Central (pre-releases `*-alpha.N` / `*-beta.N` / `*-rc.N` resolve from `https://maven.amphora.build`).

1. Build and test this plugin:
   ```bash
   ./gradlew spotlessCheck testDebugUnitTest lint assembleDebug assembleRelease
   ```
   - Test an unpublished R2 preview API version:
     ```bash
     ./gradlew testDebugUnitTest assembleDebug -Pamphora.pluginApiVersion=0.3.0-alpha.1
     ```
   - Test a locally published `~/.m2` build:
     ```bash
     ./gradlew testDebugUnitTest assembleDebug -PuseMavenLocal=true
     ```
2. Run the Amphora Protocol v1.0 TCK on a connected device:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   PLUGIN_PKG=build.amphora.plugin.itch ../amphora/tools/device/plugin-tck.sh
   ```
