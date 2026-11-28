# VRKA Android 5.2.0

## Highlights

- **Minimal Settings Redesign:** Settings now feature a clean pure-black grouped-row UI across 10 sections (*Appearance and language*, *Notifications and Live alerts*, *Downloads*, *Network and speed*, *Storage and files*, *Browser fallback*, *Components and updates*, *Advanced*, *Diagnostics*, *About*), with real-time localized search across all 30 settings, breadcrumb jump-to-row highlighting, inline sliders, and full RTL mirroring.
- **Download Pause / Resume & Multi-Connection Direct Transfers:** Pause and resume individual or all queued downloads cleanly without losing staging progress (durable Room schema v3 segments + `yt-dlp --continue`). Direct HTTP(S) file links and Browser Fallback direct progressive streams support opt-in parallel byte-range fetching (default 8 connections, configurable 1–16) with automatic fallback to `yt-dlp`.
- **Android 16 Live Alerts & Modern Monochrome Wolf Icon:** Active download progress appears in Android 16 (API 36+) promoted status chips and clean 1-line live notifications (`"42% · 6.81 MiB/s · 9:48 left"`) using the modern cutout monochrome wolf icon across all VRKA notifications and themed icons, alongside multi-download queue summaries and standard v5.1.5 notification layout below API 36.
- **Video & Audio Cover-Art Thumbnails:** Embed converted JPEG cover art (`--embed-thumbnail --convert-thumbnails jpg`) for Video as well as MP3/Opus audio, with default toggle support in Settings and clean fallback for containers that cannot hold cover art (`.webm`, `.avi`, `.wav`).
- **Modernized Dependencies & Bug Fixes:** Fixed uBlock Origin XPI update and initialization in private Browser Fallback sessions, hardened runtime path checks for symlinked app directories, and upgraded GeckoView (`161.0`), Compose/AndroidX libraries, Media3 (`1.11.1`), OkHttp (`5.5.1`), and BouncyCastle (`1.87`).

## Compatibility

- Android 8.0 or later (`minSdk 26`).
- ARM64 (`arm64-v8a`).
- Target SDK 36 (`compileSdk 37.2`).

## Updating

- From v5.1.5, v5.1.4, v5.1.3 or v5.1.2: Update through **Settings -> Check for Updates**, or install `VRKA-Android-v5.2.0.apk` over your existing installation.
- Do not uninstall the previous version. Existing Queue, History, Settings, and custom templates are preserved (Room v2 -> v3 database migration runs automatically).
- For older versions (v5.0.2 or earlier), install v5.1.2 first over your existing install, launch once, then update to v5.2.0.
- For changelogs of older releases, see [CHANGELOG.md](CHANGELOG.md) or [GitHub Releases](https://github.com/MaverickRox/VRKA-Android/releases).
