# VRKA Android v5.2.0

## Highlights
- **Pause, Resume & Multi-Connection Direct Transfers:** Pause and resume downloads cleanly across restarts from staging checkpoints, verify 64 KiB overlap integrity, refresh expired links once when needed, and enable optional parallel byte-range transfers (`1`–`16` connections, default `8`) for direct file links and progressive browser streams.
- **Video & Audio Cover-Art Thumbnails:** Embed cover art across both Video and non-WAV Audio transfers when supported by the target container, without false audio-only validation failures.
- **Android 16 Live Alerts & Two-Role Notifications:** Active downloads surface in Android 16 (API 36+) promoted status bar chips and progress notifications with **Live Alert** vs **Classic** mode, playlist titles (`<Playlist title> · X of Y`), and the classic v5.1.5 notification layout below API 36.
- **Settings Redesign, 14-Language ICU Formatting & Polish:** Organized searchable Settings across 10 sections with Dark, Light, AMOLED, and System themes; `Space Mono` or System font; reliable runtime switching across 14 languages (plus Arabic RTL) including timestamps, speeds, sizes, and notification channels; cleaner `Save Folder` & `Ask Where to Save` toggle; calendar `yt-dlp` version display; and upgraded `GeckoView` (`161.0.20261118180411`), AndroidX/Compose, `OkHttp`, `Room`, and `Media3` dependencies.
- **uBlock Origin & Publication Reliability:** Fixed `uBlock Origin` extension verification and private-browsing startup checks and hardened Room publication/cleanup reconciliation.
- **Live Alerts, Press-Highlight Clipping, About & Faster Saving:**
  - Live Alerts: notification permission requested in context, clear status and one-tap fix for blocked notifications, Live Alerts or channels; preference no longer depends on permission state.
  - Pressed highlights follow rounded shapes app-wide.
  - About: Release Notes row removed; FFmpeg version no longer shows an error word; versions are validated.
  - Faster saving: kernel-assisted copy, sampled verification, single probe, clearer Processing and Saving states.

## Upgrading to v5.2.0
- **From `v5.1.5`, `v5.1.4`, `v5.1.3`, or `v5.1.2`:** Update through **Settings -> About -> Check Now**, or install `VRKA-Android-v5.2.0.apk` directly over your existing installation without uninstalling (`versionCode 50200`, Queue, History, Settings, and custom templates preserved).
- **From `v5.0.2` or older:** Install `VRKA-Android-v5.1.2.apk` manually over your existing install without uninstalling, launch once, then update to `v5.2.0`.

## Known Limitations (v5.2.0)
- **16 KB Page-Size Devices:** On devices that use 16 KB memory pages, FFmpeg (merging, thumbnail embedding, conversions) may not start because five bundled WebP libraries are 4 KB aligned. This does not affect the usual 4 KB devices. Planned for v5.3. See [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md) for all boundaries.
