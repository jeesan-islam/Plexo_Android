# Plexo for Android: developer notes

This folder holds the app's source code. To just use the app, see the [main page](../README.md).

Written in native Kotlin and Jetpack Compose. It shares no code with the desktop Plexo app.

## Build
Needs Android Studio (for its JDK and SDK, platform 35). Open this folder in Android Studio, or run from here:

```
gradlew :app:testDebugUnitTest      # unit tests
gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
gradlew :app:assembleRelease        # app/build/outputs/apk/release/
```

Set `JAVA_HOME` to Android Studio's `jbr` folder if Gradle can't find Java.

## Release signing
The release build is signed only if `keystore.properties` and its keystore are found in the private
signing folder named in `app/build.gradle.kts`, outside this project. Without them it is unsigned.

## Releasing a new version
1. Raise `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Run the tests and `assembleRelease`.
3. Copy the release APK to `../download/` and update the file name in the main README.

## Where things are
Sources are in `app/src/main/java/app/plexo/android/`.

| Path | Holds |
|---|---|
| `download/DownloadEngine.kt` | Blocks, streams, racing the last blocks, retries, pause/resume |
| `download/DownloadManager.kt` | Queue, list, unfinished-file cleanup |
| `download/Probe.kt`, `LinkResolver.kt` | Link check, Google Drive links |
| `download/Storage.kt`, `DownloadItem.kt` | Saving files, history, settings |
| `network/` | Wi-Fi and mobile data, switches, speed limits |
| `service/` | Foreground service, wake lock, notifications |
| `ui/`, `MainActivity.kt`, `BrowserScreen.kt` | Screens and theme |
| `CrashLog.kt` | On-phone crash report with a Copy button |

## Things to know
- HTTP/1.1 is forced on purpose: HTTP/2 puts every stream on one connection and caps the speed.
- Never put a file name into a `String.format` template: a `%` crashes the app.
- A `WebView` must be removed from the screen before `destroy()`.
- Release lint is off because it crashes on Java 25.
