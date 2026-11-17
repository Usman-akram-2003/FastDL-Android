# FastDL for Android

The Android companion to FastDL for Windows ([main README](../README.md)), in the same repository. Early stage (0.1):
files over several connections, pause and resume, Share → FastDL. Videos and torrents come next.

## What works in 0.1

- **Fast file downloads**: several connections per file; a connection that finishes takes half of the biggest piece
  left (the Windows engine's approach). Connections are kept alive between pieces.
- **Resume**: pause, close the app, reboot: it continues where it stopped. If the file on the server changed meanwhile
  (ETag / Last-Modified), it starts over instead of mixing two versions.
- **Share → FastDL** from any app, or *Open with FastDL* on a web link; or paste a link.
- **Background**: a notification shows progress while anything downloads; finished files land in
  **Downloads/FastDL**.
- Up to 3 downloads at a time; the rest wait.

## Not yet (planned, in this order)

1. Videos and the quality menu: [youtubedl-android](https://github.com/yausername/youtubedl-android) (yt-dlp + ffmpeg).
2. Torrents and magnet links (aria2c from the same library).
3. A built-in browser that spots videos while you browse (Android's Chrome has no extensions).
4. Speed limits, scheduler, checksums, categories, download history across restarts.

Google Play doesn't allow apps that download YouTube videos, so releases will go to GitHub (and F-Droid), like Seal
and NewPipe.

## Layout

| Module | What it is |
|---|---|
| `engine/` | The download engine in plain Kotlin (OkHttp, no Android): probe, pieces, resume. Tested on the PC. |
| `app/` | The Android app: list screen (Compose), foreground service, publishing to Downloads. |

## Build

Needs JDK 17+ and the Android SDK (platform 35). With Android Studio: open this folder. From a terminal:

```
gradlew :engine:test          # engine tests against local servers (no phone needed)
gradlew :app:assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To install on a phone: Settings → About phone → tap *Build number* 7 times, then Developer options → *USB debugging*.

## Releasing

Android has its own version (`versionName` in `app/build.gradle.kts`) and its own tags: `android-v0.1.0`. Pushing such a
tag runs `.github/workflows/android.yml`, which tests, signs and publishes the APK as a release that is **never marked
latest** (Windows' auto-update and Scoop follow the latest release; Windows keeps its `v1.15`-style tags).

Signing needs a key that never changes (phones only install an update signed with the same key). Make it once and keep
a backup somewhere safe:

```
keytool -genkeypair -v -keystore fastdl-release.jks -alias fastdl -keyalg RSA -keysize 4096 -validity 10000
```

Then add repository secrets: `ANDROID_KEYSTORE_BASE64` (the .jks file, base64), `ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS` (`fastdl`), `ANDROID_KEY_PASSWORD`.
