# xdown — Standalone X / Twitter Video Downloader for Android

A standalone, ad-free Android app built with **Kotlin** and **Material 3** to download videos, GIFs, multi-media posts, and MP3 audio from X (Twitter) using on-device `yt-dlp` + `FFmpeg` (`youtubedl-android`).

## Features
- **In-App X Login (Auto Cookie Extractor):** Log in via built-in WebView to export local `cookies.txt` directly on your phone — unlocks age-restricted, sensitive/NSFW, and private accounts you follow.
- **Manual Cookie Import:** Supports importing standard Netscape `cookies.txt` files.
- **Android Share Integration:** Share any link directly from the X app to `xdown` (with optional auto-download toggle).
- **Quality & Format Selector:** Choose between `Max MP4`, `720p`, `480p`, or `Audio MP3`.
- **Turbo Mode:** Uses `--concurrent-fragments 8` for faster HLS stream downloads.
- **URL Normalization:** Automatically handles `x.com`, `twitter.com`, `vxtwitter.com`, `fxtwitter.com`, and `fixupx.com` links.
- **Built-in Engine Updater:** Update `yt-dlp` directly inside the app without rebuilding the APK.
- **MediaStore Integration:** Automatically saves videos to `Movies/XDownloader` and audio to `Music/XDownloader` (Android 7–15).

## Build APK Automatically (GitHub Actions)
This repository includes a CI workflow at `.github/workflows/build-apk.yml`.
1. Push any change to `main` (or run manually from the **Actions** tab).
2. Open the **Actions** tab and select the latest **Build XDownloader APK** workflow run.
3. Download the **`XDownloader-APK`** artifact and install `XDownloader-v1.0.apk`.

## Disclaimer
For personal archival and educational purposes only.
