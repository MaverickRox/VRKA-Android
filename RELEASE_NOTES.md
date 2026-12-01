# VRKA Android v5.2.0

VRKA Android `5.2.0` (`versionCode 50200`, `com.mvrk.vrka`) is a major reliability, Browser Fallback resilience, notification, security hardening, and UI polish release building on `v5.1.5`.

## Highlights

- **Browser Fallback Reliability & `yt-dlp` Handoff:** Browser Fallback transfers (`DIRECT`, `HLS`, and `DASH`) route consistently through `yt-dlp` across fresh starts, retries, pause/resume, process restoration, and expired-link refresh, paired with ranked multi-candidate failover, user-driven challenge verification prompts, truthful failure states, fixed `uBlock Origin` startup verification, and hardened extension/header isolation.
- **Durable Pause & Resume + Direct Multi-Connection Transfers:** Pause and resume downloads across restarts using Room v3 checkpoints, `.part` partial preservation, `64 KiB` overlap integrity checks, AES-256-GCM temporary candidate credential storage, and one-shot expired-link refresh. Multi-connection HTTP (`1`–`16` connections, default `8`) accelerates eligible direct non-extractor HTTP(S) links with safe sequential fallback to `yt-dlp` when servers reject byte ranges.
- **Android 16 Live Alerts & One-Notification-Per-Download Design:** Android 16 (API 36+) devices get promoted status-bar chips and `Notification.ProgressStyle` alerts with selectable **Live Alert** vs **Classic** styles, unified blocked-permission readiness status (`Action Needed` / `Ready` + one-tap settings fix), and in-context notification permission requests without changing pre-API 36 behavior.
- **Searchable Settings Hub, Verified Sequential `Update All` & UI Polish:** Single continuous Settings Hub across 10 sections (`30` settings) with Light, Dark, AMOLED, and System themes, `Space Mono` / System font switching, Light-theme button contrast fixes, adaptive **Component Versions** rows (`yt-dlp`, `uBlock Origin`, `GeckoView`, `FFmpeg`), configurable **Automatic Checks** + Wi-Fi-only update option, verified sequential **Update All** (`yt-dlp` and `uBlock Origin` only; never bundled `GeckoView` or `FFmpeg`), a 5-second transient `ActiveDownloadStrip` when off the Queue tab, and 14-language runtime localization (including Arabic RTL and ICU relative timestamps).
- **Video/Audio Cover Art & Faster Safe Publishing:** Embedded JPG cover-art thumbnails for Video and non-WAV Audio, fast kernel-assisted `FileChannel.transferTo` copy, `>= 1.05x` space pre-check, sampled 3-window MediaStore verification with full SHA-256 readback fallback, single-pass `MediaProbeCache` inspection, and honest `"Processing"` vs `"Saving to Downloads"` progress.

## Security & Components

- **Hardened Execution & Staging:** Replaced custom `yt-dlp` flag blocklists with a strict canonical option allowlist and assembled-command validation, enforced real-path UUID staging confinement (`PathGuards`), gated custom `yt-dlp` builds behind an off-by-default toggle + user-supplied SHA-256 verification + owner labels, enforced `ExtensionPermissionPolicy` allowlists and bridge sender checks, and pinned Gradle wrapper + CI verification.
- **Bundled & Updatable Components:** `GeckoView 161.0.20261118180411`, `youtubedl-android 0.18.1` (`FFmpeg 7.1.1`), bundled `yt-dlp 2026.08.19` (in-app updater verified through `2026.11.23`), and bundled `uBlock Origin 1.74.0` (AMO-verified in-app updater through `1.77.4`), alongside Compose BOM `2026.11.01`, BouncyCastle `1.87`, OkHttp `5.5.1`, Room `2.8.5`, Media3 `1.11.1`, WorkManager `2.12.0`, and DataStore `1.3.0`.

## Upgrading to v5.2.0

- **From `v5.1.5`, `v5.1.4`, `v5.1.3`, or `v5.1.2`:** Update directly in **Settings -> About -> Check Now**, or install `VRKA-Android-v5.2.0.apk` over your existing official install without uninstalling (`Queue`, `History`, `Settings`, and custom templates are preserved).
- **From `v5.0.2` or older:** First install [`VRKA-Android-v5.1.2.apk`](https://github.com/MaverickRox/VRKA-Android/releases/tag/v5.1.2) manually without uninstalling, launch once, then update normally to `v5.2.0`.

## Known Compatibility Limitation (`arm64-v8a`, 16 KB Page Size)

- On devices configured with **16 KB** memory pages, bundled `FFmpeg` operations (merging, cover-art embedding, audio/H.264 conversions) may fail to start because five WebP native libraries packaged inside the `FFmpeg` archive remain **4 KB** aligned (`libsharpyuv.so`, `libwebp.so`, `libwebpdecoder.so`, `libwebpdemux.so`, `libwebpmux.so`). Full 16 KB compatibility for those five libraries is planned for **v5.3**. Standard 4 KB page-size Android devices are unaffected. See [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md) for full platform boundaries.
