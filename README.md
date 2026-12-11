# FastDL for Android

The Android companion to [FastDL for Windows](https://github.com/Usman-akram-2003/FastDL) (its own repository):
files, videos and torrents over many connections, pause and resume, Share → FastDL, in-app download buttons for
social video apps, a built-in browser that spots videos, Cloud Sync, cross-device **Send to PC** & live remote control,
and Dark/Light/Auto themes.

## What works

- **Fast file downloads**: several connections per file; a connection that finishes takes half of the biggest piece
  left (the Windows engine's approach). Connections are kept alive between pieces. One failing connection doesn't
  stop the download (a fresh one takes its piece over), and one far slower than the others is reconnected. Big files
  add connections (up to 16) while that makes them faster; a site that refuses extra connections is remembered (a
  week) and gets only as many as it accepts. Each connection is its own HTTP/1.1 connection to the server.
- **The screen**: total speed with a live graph; each download's bar shows its 8 connections filling the file side by
  side; video thumbnails; finished files in a grid with categories (Videos, Music, Documents, Apps, Archives). A link
  you copied is offered at the top. A notice says when Battery saver is slowing downloads down.
- **Light, Dark or Auto** (follows the phone), in Settings.
- **Settings** (⋮ → Settings): theme; downloads at once (1-5); connections per file (4, 8, 16) and adding more while it
  helps; the video quality the menu picks first; battery status; version, yt-dlp version, Check for updates.
- **Playlist & Channel Batch Downloader**: paste or share a YouTube playlist/channel link to pick quality once (`Best`, `1080p`, `720p`, `480p`, `Audio M4A`), toggle `01 - Title` numbering, and queue selected videos in one tap.
- **Built-in Media Converter & Trimmer (`ffmpeg`)**: tap `⋮ → Convert / Trim` on any finished video or audio file to **Extract MP3**, **Audio M4A**, **Convert MP4**, or **Trim (`Start → End`)** straight into `Downloads/FastDL` without modifying the original.
- **Auto-Extract `.zip` Archives**: optional toggle in Settings (plus manual `⋮ → Extract archive` on finished `.zip` tiles) with Zip-Slip path protection.
- **Cross-device Remote Control & Send to PC (`My Devices`)**: tap the Devices icon in the top bar to view live
  downloads running on your Windows PCs (progress, speed, ETA) and remotely **Pause**, **Resume**, **Pause All**, or
  **Cancel** them. Send any file, video, or magnet link straight to your PC from **My Devices**, **Add link**
  (`This phone` / `Send to PC`), or **Share → FastDL** — links start immediately if your PC is online, or stay queued
  until it wakes up.
- **Cloud Sync (`Settings → Account & Cloud Sync`)**: syncs portable settings (theme, connections, active slots,
  preferred video quality) and your latest 500 downloads across your Android phones and Windows PCs signed in with the
  same Google account. Local file paths, browser cookies, and credentials are never uploaded.
- **Download button in video apps** (*Apps* icon): optional accessibility button that floats beside Share on videos
  and reels in Instagram, Facebook, YouTube and TikTok (only when opened via FastDL's Apps sheet) for 1-tap quality
  selection and downloads.
- **Add link**: a sheet that recognises each pasted link (video, torrent, file or page) before anything starts, lets
  you pick **This phone** or **Send to PC**, and takes several links at once, one per line (videos among them get the
  quality chosen in Settings).
- **Videos** from YouTube and other video sites: a quality menu (sizes included), video + audio fetched over 8
  connections each and joined by ffmpeg; audio only for songs. yt-dlp runs on the phone
  ([youtubedl-android](https://github.com/JunkFood02/youtubedl-android): Python, ffmpeg, QuickJS for YouTube).
- **Resume**: pause, close the app, reboot: it continues where it stopped. If the file on the server changed meanwhile
  (ETag / Last-Modified), it starts over instead of mixing two versions. A download that failed because the
  connection dropped continues by itself when the phone is online again; paused and failed ones stay so after a restart.
- **Share → FastDL** from any app, or *Open with FastDL* on a link: only the quality sheet shows, over that app.
  A link from any other site is checked first: a file downloads at once, a web page is searched for its video (yt-dlp,
  thousands of sites); if there is none, *Open in browser*.
- **Torrents**: magnet links and .torrent links (Share, *Open with FastDL*, or paste), through aria2c; the files (or
  the torrent's folder) land in Downloads/FastDL. No seeding afterwards (phones are often on metered data).
- **Browser** (globe button): a web browser inside FastDL that notices the video and audio files pages play, and
  offers them, or the page's video in any quality, with a Download button. A site's own download links go to FastDL
  with the browser's cookies.
- **Background**: a notification shows progress while anything downloads; finished files land in
  **Downloads/FastDL**. Up to 3 downloads at a time; the rest wait.
- **Stays current**: yt-dlp updates itself daily (YouTube breaks old versions); the app tells you about its own updates
  (⋮ → Check for updates, and when it opens) and opens the download page. Python, ffmpeg and QuickJS come inside the app,
  so they change with app updates; Dependabot proposes newer libraries weekly.

## Not yet

1. Speed limits, scheduler, checksums, custom categories.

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
gradlew :app:assembleDebug    # app/build/outputs/apk/debug/app-universal-debug.apk
adb install -r app/build/outputs/apk/debug/app-universal-debug.apk
```

To install on a phone: Settings → About phone → tap *Build number* 7 times, then Developer options → *USB debugging*.

## Releasing

The version is `versionName` in `app/build.gradle.kts`; a release is a tag with the same number: `v0.4.0`. Pushing it
runs `.github/workflows/android.yml`, which tests, signs and publishes the APK as a GitHub release; the app's *Check for
updates* reads those releases. (Until 0.4 the app lived in the FastDL repository, tagged `android-vX.Y.Z`.)

Signing needs a key that never changes (phones only install an update signed with the same key). Make it once and keep
a backup somewhere safe:

```
keytool -genkeypair -v -keystore fastdl-release.jks -alias fastdl -keyalg RSA -keysize 4096 -validity 10000
```

Then add repository secrets: `ANDROID_KEYSTORE_BASE64` (the .jks file, base64), `ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS` (`fastdl`), `ANDROID_KEY_PASSWORD`.

For release builds on your own PC, put the key next to this file and its passwords in `keystore.properties`
(`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Git ignores both: never commit either one.

## License

GPL-3.0, see [LICENSE](LICENSE). The APK includes [youtubedl-android](https://github.com/JunkFood02/youtubedl-android)
(GPL-3.0) with Python, yt-dlp, ffmpeg and QuickJS, and [aria2](https://github.com/aria2/aria2) (GPL-2.0 or later).

## Name and logo

The GPL-3.0 license covers the code, not the FastDL name or logo. You are welcome to fork and change the code under its license, but if you publish a modified version, give it a different name and logo, and don't present it as FastDL or as coming from FastDL's developer. Saying it is "based on FastDL" is fine. Builds of a fork also need their own sign-in server: FastDL's accounts and relay are not part of the license.
