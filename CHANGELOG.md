# Changelog

Notable changes for **VRKA Android** (`com.mvrk.vrka`). For full checksums, OpenPGP manifests, and test logs, see [RELEASE_EVIDENCE.md](RELEASE_EVIDENCE.md).

## [5.2.0] - 2026-11-28

Feature, reliability, dependency-refresh, and UI overhaul release (`versionCode 50200`, `com.mvrk.vrka`).

### Highlights
- **Minimal Settings Redesign (4 Groups / 10 Sections):** Replaced Settings visually into pure AMOLED black `#000000` with borderless `#1A1A1C` `28.dp` rounded group cards, inset dividers, custom `24.dp` monochrome VRKA purple outline icons (`ic_palette`, `ic_bell`, `ic_download`, `ic_speedometer`, `ic_folder`, `ic_globe`, `ic_puzzle`, `ic_terminal`, `ic_bug`, `ic_info`), sentence-case sans-serif typography (restricting `SpaceMono` strictly to versions, hashes, paths, and command args), slider rows, radio modal sheets, colored component status dots + action rows, modern About branding, RTL directional mirroring, real-time localized search across all 30 settings with ~1.5 s soft purple row highlight, and `defaultEmbedThumbnail` preference.
- **Pause/Resume & Multi-Connection Direct Downloads:** Added durable `JobState.PAUSED` (`Room` schema v3 `download_segments` + `MIGRATION_2_3`), `--continue` resumption for `yt-dlp`, Pause/Resume/Pause All/Resume All Queue controls, and an opt-in OkHttp parallel byte-range downloader (`1..16` connections, default `8`) strictly scoped to Browser Fallback `CandidateKind.DIRECT` and direct non-extractor HTTP(S) links with automatic fallback to `yt-dlp`.
- **Android 16 Live Alerts & Monochrome Wolf Notification Refresh:** Added `POST_PROMOTED_NOTIFICATIONS` permission, updated every VRKA notification builder and themed launcher icon to the modern cutout monochrome wolf `R.drawable.ic_notification` (`setColor(vrka_purple)`), dropped `Notification.ProgressStyle` in favor of Standard `Notification.Builder.setProgress` + `setShortCriticalText` + `EXTRA_REQUEST_PROMOTED_ONGOING` so OEM SystemUI does not render a default tracker arrow on the bar, cleaned 1-line speed/ETA formatting (`"42% · 6.81 MiB/s · 9:48 left"`, status words only when not downloading, 1 s + 1%-or-state throttling), restored exact v5.1.5 notification layout below API 36, and added single promoted queue summary notifications (`"2 downloads · 42%"`) above isolated per-job notifications.
- **Video & Audio Cover-Art Thumbnails:** Enabled `--embed-thumbnail --convert-thumbnails jpg` and cover-art toggles for Video as well as non-WAV Audio, isolated unsupported container post-processing failures (`.webm`/`.avi`) without triggering Browser Fallback, and updated `AudioValidator` so `DISPOSITION:attached_pic` streams never trigger false video-stream rejections.
- **uBlock Origin & Dependency Modernization:** Fixed uBlock Origin XPI update/extension permission regression (`PathGuards` `/data/user/0` symlink canonicalization, dynamic manifest permission allowlist, private browsing support) and upgraded GeckoView (`161.0.20261118180411`), AndroidX/Compose BOM (`2026.11.01`), BouncyCastle (`1.87`), Coroutines (`1.11.0`), OkHttp (`5.5.1`), Room (`2.8.5`), Media3 (`1.11.1`), WorkManager (`2.12.0`), and Robolectric (`4.18.1`).
- **Native 16 KB Audit & Supply-Chain Hygiene:** Audited all ELF objects with `zipalign -c -P 16 4` and NDK `llvm-readelf` (`21/21` top-level `lib/arm64-v8a/*.so` and `140/140` `libpython.zip.so` ELFs at `0x4000`; `107/112` `libffmpeg.zip.so` ELFs at `0x4000` with 5 WebP `.so`s at `0x1000` tracked for v5.3), removed orphaned `mozconfig`, and updated notices across all 14 supported locales.

## [5.1.5] - 2026-11-13

Production release adding playlist child-job expansion, composite playlist selection dialogs, hardened MediaStore publication and recovery, in-app updater compatibility for current versions, Download page PNG wordmark branding, Android 16 download notifications, and queue and deletion reliability fixes (`versionCode 50105`, `com.mvrk.vrka`).

### Highlights
- **Playlist downloads:** Playlists are now expanded into individual download jobs, allowing multiple videos to download concurrently with separate progress and History entries.
- **Playlist selection:** When a YouTube link contains both a video and playlist, choose whether to download the entire playlist or just that video.
- **More reliable file saving:** Improved MediaStore publishing and recovery to prevent completed downloads from being lost when a storage operation fails.
- **Updater improvements:** Fixed update checks when the installed version is already current or newer, while retaining downgrade protection.
- **Android 16 download notifications:** Improved background download handling and notification separation for concurrent downloads.
- **Updated Download branding:** Replaced the Download page's text logo with the new transparent purple VRKA wordmark, compatible with light and dark themes.

### Reliability and security
- Fixed queue completion and cleanup issues affecting subsequent downloads and History deletion.
- Added cryptographic verification of uBlock Origin extension packages before installation.
- Improved media detector credential handling and redirect restrictions.
- Refined R8/ProGuard rules while retaining required serialization, database and background-work functionality.

## [5.1.4] - 2026-11-11

Security hardening, safer custom `yt-dlp` handling, stricter updates, and cleaner docs (`versionCode 50104`, direct upgrade from `v5.1.3`/`v5.1.2`).

- **Safer custom `yt-dlp` forks:** Requires confirming a SHA-256 untrusted-binary warning on install and re-verifies custom binaries on disk before running, falling back to stock if altered; reinstalling a verified tag repairs corrupted local files.
- **Locked-down commands & privacy:** Enforces shared `CustomCommandPolicy` blocking for shell hooks, path/proxy overrides, and credential headers (`Cookie`, `Authorization`), disables Android backups (`allowBackup=false`), redacts URL tokens/paths in failure logs, and adds one-tap private Browser Fallback session clearing.
- **Stricter in-app updates:** Caps updater HTTPS redirects at `5` hops across approved GitHub hosts and checks target `versionCode` through background staging and install.
- **Verified builds & cleaner docs:** Locks Gradle dependencies offline (`--dependency-verification=strict`), SHA-pins GitHub Actions, tracks bundled native asset hashes (`docs/native-binaries.json`), keeps a single `main` branch, and replaces old docs/framed images with guides under [docs/README.md](docs/README.md).
- **Tested:** `850` unit tests (`80` suites), `0` lint errors, API 36 CI provider tests, APK v2 + OpenPGP verification, and API 36 emulator `v5.1.3` -> `v5.1.4` upgrades.

## [5.1.3] - 2026-11-10

Major storage reliability upgrade moving queue, history, migration, and file-publication tracking into a single Room/SQLite database (`VrkaDatabase`, Room `2.8.5`), compatible with direct in-place upgrades from `v5.1.2`. See [docs/STORAGE_ARCHITECTURE.md](docs/STORAGE_ARCHITECTURE.md).

- **Atomic Room storage:** Unified queue, paged History (`30` rows/page), retries, publication batches, and cleanup tasks under startup readiness gating (`StorageRuntime`).
- **Ownership-checked crash recovery:** Retry attempts and batch outputs use unique IDs so stale callbacks cannot overwrite current transfers, and ambiguous legacy records are quarantined rather than dropped.
- **Auto-migration with safety snapshots:** Imports `v5.1.0`–`v5.1.2` JSON stores with hashed ledgers, WAL integrity checks, raw backup snapshots, and an 80-case test corpus.
- **Verified MediaStore & SAF publishing:** Checks output size and SHA-256 readback before marking jobs `DONE` and retains staging/provider cleanup tasks until ownership is confirmed.
- **OpenPGP & signing isolation:** Restricts updater signatures to RSA keys + `SHA-256`/`SHA-384`/`SHA-512` with matching hashed issuer fingerprints; isolates production signing keys from debug/CI tasks.
- **Verification:** `828` JVM tests (`78` suites), `0` lint errors, and `12` API 36 provider instrumentation tests (`10` SAF + `2` MediaStore).

## [5.1.2] - 2026-11-09

> [!IMPORTANT]
> **Upgrading from v5.0.2:** Install [`VRKA-Android-v5.1.2.apk`](https://github.com/MaverickRox/VRKA-Android/releases/tag/v5.1.2) manually over v5.0.2 without uninstalling first, then update normally.

- **Crash-safe file publishing (`PublicationJournal`):** Records transaction intents upfront using deterministic pending filenames (`.vrka_pending_${transactionId}_${filename}`) so interrupted MediaStore/SAF transfers can recover outputs cleanly or clean up orphans on restart.
- **Atomic playlist batching:** Interrupted multi-file playlists fail closed (`FAILED`, preserving completed URIs in History) instead of falsely reporting `DONE`.
- **Persistence ordering & corrupt journal protection:** Commits `JobStore` state before retiring journal entries or staging files, preserves damaged journals in bounded snapshots (`max 3`), handles providers lacking `renameDocument`, and fails closed on legacy journal-less in-flight jobs.
- **Verification:** `747` JVM tests (`73` suites), `0` lint errors, APK v2 RSA-4096 signed.

## [5.1.1] - 2026-11-08

- **Accurate resolution & size estimates:** Unified `-f` selector + 60 FPS sort between preflight sizing and transfers, cleared stale Browser Fallback page estimates before sizing candidates, summed video/audio streams once, and marked post-processed files (merge, trim, H.264, subtitles) as approximate.
- **Honest progress & history sizing:** Added `before_dl` actual resolution tracking, mixed-playlist resolution ranges, and aggregate media output sizes in History (excluding subtitle sidecars).
- **Storage & SAF fixes:** Preserves corrupt Queue/History files instead of resetting to empty (`JobStore` v2) and requires a valid SAF folder upfront on Android 8–9.
- **Privacy & accessibility:** Redacts URL credentials in diagnostics (keeping original URLs only on failure with opt-in export warning), enforces strict ISO-8601 updater timestamps, preserves Comet glow and Liquid navbar, and exposes determinate progress to screen readers across all 14 languages.
- **Verification:** `732` JVM tests (`72` suites), `0` lint errors, and ADB physical-device validation on OnePlus 11 (Android 16 / SDK 36).

## [5.1.0] - 2026-10-31

> [!IMPORTANT]
> **Upgrading from v5.0.2:** Requires a one-time manual APK install (install v5.1.2 or newer over v5.0.2 without uninstalling) because the v5.0.2 updater rejects `.download.tmp` staging filenames.

- **14 languages + full Arabic RTL:** Localized UI (Arabic, Bengali, Simplified Chinese, English, French, German, Gujarati, Hindi, Kannada, Portuguese BR/PT, Spanish, Tamil, Telugu) plus System Default.
- **Preflight sizing & AMOLED progress UI:** Added pre-download size estimates on Download and Share Sheet cards, directional luminous wake progress bar, GeckoView `159.0.20261022150525`, and custom `yt-dlp` runtime selection.
- **OpenPGP self-updater:** Authenticates release manifests against pinned RSA-4096 trust anchor `0xD519380BEBA1B9F7` with expiration, monotonic anti-rollback, strict hash algorithms (`SHA-256`+), and fixed `.download.tmp` staging checks.

## [5.0.2] - 2026-10-05

- Fixed in-app release detection and APK asset selection, and moved background update downloads and network retries to `WorkManager` with improved staging verification.

## [5.0.1] - 2026-10-05

- Enforced strict canonical version tags, fail-closed updater errors, HTTPS host/redirect validation, and pre-install package ID, version-code downgrade, and signing-certificate checks (backed by updater security tests).

## [5.0] - 2026-10-04

- **Liquid Glass UI & workflows:** Introduced swipeable 4-tab UI, Android Share Sheet intake, multi-select History management, and optional bounded concurrent downloads (2–4 jobs; sequential default).
- **Engine & processing:** Added persisted `JobStore`, real resolution tracking, `OutputPublisher`, subtitle selection/embedding, custom shell-free `yt-dlp` templates (`yt-dlp` `2026.08.19`), and optional `FFmpeg` `libx264` H.264 Compatibility Mode (`arm64-v8a`, Android API `26`–`36`).
- **Browser Fallback:** Switched to GeckoView `156.0.20260921121718` with bundled `uBlock Origin` `1.74.0` and a private stream-discovery bridge, hardened origin header isolation, diagnostics redaction, and bounded WorkManager component updates.

## [4.5.3] - 2026-09-14

- Updated `yt-dlp` (`2026.08.19`), `uBlock Origin` (`1.74.0`), and `Puemos` (`5.5.0`); moved app/component updaters to persistent `WorkManager` workers with single-flight guards and 24-hour startup update gating.

## [4.5.2] - 2026-09-09

- Fixed BouncyCastle registration and added R8 rules for `yt-dlp` signature verification.

## [4.5.1] - 2026-09-09

- Added in-app GitHub release checker, strict APK naming and redirect validation, improved download location UX, and native Opus post-processing.

## [4.5.0] - 2026-09-09

- Added independent component updaters and release signing/verification hardening.

## [4.0.3] - 2026-09-07

- Security hardening and dependency/session verification.

## [4.0.2] - 2026-09-07

- Hardened component updater verification, session management, and error bounds.

## [4.0.1] - 2026-09-06

- Fixed YouTube quality selector regression and added Diagnostics UI.

## [4.0.0] - 2026-09-05

- Added embedded GeckoView browser fallback (`uBlock Origin` + `Puemos` discovery), AMOLED-black theme, and floating navigation pill.

## [1.0.0] - 2026-07-29

- Initial VRKA Android release.
