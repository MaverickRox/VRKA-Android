# Changelog

Notable changes for **VRKA Android** (`com.mvrk.vrka`). For full checksums, OpenPGP manifests, and test logs, see [RELEASE_EVIDENCE.md](RELEASE_EVIDENCE.md).

## [5.3.0] - 2026-12-07

### What's New
- **More reliable Browser Fallback:** Improved media candidate handling and reliability, using the browser page title for filenames when extracted stream URLs use generic playlist names, with stricter target validation and origin-scoped credential handling.
- **Smoother download notifications and pause behavior:** Prevented duplicate Live Alert and Classic notifications for a single download, kept progress bars and percentages stable while paused, and prevented stale callbacks from switching a paused download back to active.
- **Safer direct HTTP transfer handling:** Added adaptive concurrency control for eligible direct HTTP downloads while retaining bounded and resumable transfer limits.
- **Android 16 KB page-size compatibility:** Rebuilt bundled WebP native libraries with 16 KB ELF alignment and verified full ELF and package alignment across top-level and nested native archives.
- **Updated bundled components:** Updated bundled `yt-dlp` (`2026.12.06`) and `uBlock Origin` (`1.77.4`), strengthened component update validation before acceptance, and prevented runtime refreshes from overwriting newer extracted runtimes.
- **Security, dependency, and diagnostic fixes:** Tightened origin-scoped cookie and credential isolation, bounded updater and extension-bridge inputs, hardened private file replacement and strict checksum verification, and fixed `DiagnosticStore` initialization so early failure records persist reliably.

### Upgrade Notes
- Official `v5.2.0`, `v5.1.5`, `v5.1.4`, `v5.1.3`, and `v5.1.2` installations upgrade in-place via **Settings -> About -> Check Now** or by installing `VRKA-Android-v5.3.0.apk` without uninstalling (Queue, History, Settings, and custom templates are preserved).
- Installations on `v5.0.2` or older require the one-time `v5.1.2` bridge update first.

## [5.2.0] - 2026-12-01

Major reliability, Browser Fallback resilience, Android 16 Live Alerts, security hardening, and UI overhaul release (`com.mvrk.vrka`, `versionCode 50200`).

### Highlights
- **Browser Fallback reliability:** Improved stream detection and multi-candidate failover across direct, HLS, and DASH streams, with clearer interactive challenge prompts, truthful failure reporting, fixed `uBlock Origin` checks, and stricter header/redirect isolation.
- **Pause, resume & faster direct downloads:** Added persistent pause/resume queue state, overlap integrity checks, encrypted temporary fallback candidate state, one-shot expired-link refresh, and multi-connection HTTP acceleration (`1`–`16`, default `8`) strictly for eligible direct links with sequential fallback to `yt-dlp`.
- **Android 16 Live Alerts & transient banner:** Added promoted ongoing Live Alert notifications on Android 16 (API 36+) alongside Classic mode (one notification per download), a readiness card with one-tap permission fixes in Settings, and a 5-second dismissible download strip outside the Queue tab.
- **Redesigned Settings & verified component updates:** Consolidated Settings into a searchable 10-section hub with Light, Dark, AMOLED, and System themes, `Space Mono` or System font, 14 locales (including Arabic RTL), sequential verified **Update All** (`yt-dlp` and `uBlock Origin` only), and an adaptive **Component Versions** view in About.
- **Cover art & faster saving:** Enabled JPG cover-art thumbnail embedding on video and non-WAV audio downloads by default, faster `FileChannel.transferTo` MediaStore export with upfront storage checks, and smoother **Processing** / **Saving to Downloads** progress reporting.
- **Security & supply-chain hardening:** Replaced the custom command blocklist with a canonical option allowlist, added real-path UUID staging confinement, gated optional custom `yt-dlp` builds behind SHA-256 verification, and pinned Gradle wrapper SHA-256 verification.

### Components
- **GeckoView (`arm64-v8a`):** `159.0.20261022150525` -> `161.0.20261118180411`
- **youtubedl-android / FFmpeg:** `0.18.1` (`FFmpeg 7.1.1`)
- **Stock `yt-dlp` (bundled):** `2026.08.19` (updatable in-app via verified component updater)
- **uBlock Origin (bundled):** `1.74.0` (updatable in-app via verified component updater)

### Upgrade Notes
- Official `v5.1.5`, `v5.1.4`, `v5.1.3`, and `v5.1.2` installations upgrade in-place via **Settings -> About -> Check Now** or by installing `VRKA-Android-v5.2.0.apk` without uninstalling.
- Installs on `v5.0.2` or older still require a one-time manual install of `VRKA-Android-v5.1.2.apk` first.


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
