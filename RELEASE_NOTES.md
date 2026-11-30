# VRKA Android 5.2.0

## Highlights

- **Resume Engine v2 & Multi-Connection Direct Transfers:** Durable Pause/Resume across app restarts (`Room` schema v3 `download_segments`, encrypted AES-256-GCM credential store, 64 KiB overlap byte verification, `<= 2s` timed checkpoint flushes, HLS segment checkpointing, persistent `ytdlp-cache`, one-shot expired link refresh, immediate `"Resuming…"` status, and plain-language resume failure reasons in Diagnostics). Direct HTTP(S) file links and Browser Fallback direct streams also support opt-in parallel byte-range fetching (default 8 connections, configurable 1–16) with automatic fallback to `yt-dlp`.
- **Theme-Aware Settings Redesign & Update Dialog:** Supports **Light**, **Dark**, **AMOLED**, and **System default** themes plus font selection in a continuous single-card Hub across 10 sections with localized 14-language search, preserved scroll positions, unified **About** App + Component update status row & **Automatic Checks** (`Every launch` / `Once a day` / `Once a week` / `Manual only`), Wi-Fi-only update toggle (`NetworkType.UNMETERED`), inline **Component Versions**, compact **yt-dlp Build** & **Browser Components** cards, clean **Diagnostics Failure Logs**, and an accessible scrollable startup update dialog with OpenPGP/SHA-256 verification details.
- **Android 16 Live Alerts & Two-Role Notifications:** Active downloads surface in Android 16 (API 36+) promoted status chips and `Notification.ProgressStyle` progress bars with transparent tracker styling, **Live Alert** vs **Classic** style preference, proper `<Playlist title> · X of Y` naming, and preserved v5.1.5 layout below API 36.
- **Video & Audio Cover-Art Thumbnails:** Embed converted JPEG cover art (`--embed-thumbnail --convert-thumbnails jpg`) for Video as well as MP3/Opus audio, with default toggle support in Settings and clean fallback for containers that cannot hold cover art (`.webm`, `.avi`, `.wav`).
- **Modernized Dependencies & App-Wide Polish:** Fixed uBlock Origin XPI update and initialization in private Browser Fallback sessions, upgraded GeckoView (`161.0`), Compose/AndroidX libraries, Media3 (`1.11.1`), OkHttp (`5.5.1`), and BouncyCastle (`1.87`), and added IME padding, large-font scaling safety with `Space Mono`, RTL mirroring, and full 14-locale string parity.

## Compatibility

- Android 8.0 or later (`minSdk 26`).
- ARM64 (`arm64-v8a`).
- Target SDK 36 (`compileSdk 37.2`).

## Updating

- From v5.1.5, v5.1.4, v5.1.3 or v5.1.2: Update through **Settings -> About -> Check Now**, or install `VRKA-Android-v5.2.0.apk` over your existing installation.
- Do not uninstall the previous version. Existing Queue, History, Settings, and custom templates are preserved (Room v2 -> v3 database migration runs automatically).
- For older versions (v5.0.2 or earlier), install v5.1.2 first over your existing install, launch once, then update to v5.2.0.
- For changelogs of older releases, see [CHANGELOG.md](CHANGELOG.md) or [GitHub Releases](https://github.com/MaverickRox/VRKA-Android/releases).

## Final verification checklist

- **Notifications:** With **Live Alert** selected, one download shows one pill, one popup, and one card in the notification shade; **Classic** shows one standard notification per job with no pill.
- **About & Automatic Checks:** Unified update row checks App + Components together (`Version v5.2.0 · Last checked …`), **Automatic Checks** syncs with **Components and Updates**, and **Component Versions** expands inline.
- **Advanced & Browser Fallback:** **Use Custom Commands** collapses templates when off; **yt-dlp Build** displays compact version/channel/source/verification/`Last Checked` metadata; **Browser Components** shows status chips without `Idle` or `WebExtension` jargon.
- **Diagnostics:** Single **Failure Logs** card shows green check **No Failures Recorded** when empty and concise failure entries when present.
