# Changelog

Notable changes for **VRKA Android** (`com.mvrk.vrka`). For full checksums, OpenPGP manifests, and test logs, see [RELEASE_EVIDENCE.md](RELEASE_EVIDENCE.md).

## [5.2.0] - 2026-12-01

Major reliability, Browser Fallback resilience, Android 16 Live Alerts, security hardening, dependency-refresh, and UI overhaul release (`versionCode 50200`, `com.mvrk.vrka`).

### Highlights
- **Browser Fallback `yt-dlp`-First Routing & Resilience:** Restored `fromBrowserFallback` provenance across fresh starts, retries, pause/resume, process restoration, and expired-link refresh so **Browser Fallback** transfers (`DIRECT`, `HLS`, `DASH`) hand cleanly to `yt-dlp` with ranked multi-candidate failover, user-driven challenge verification prompts, accurate failure reporting, and hardened header/redirect isolation.
- **Durable Pause, Resume & Direct Multi-Connection Transfers:** Added persistent `PAUSED` queue state (`Room` v3 `download_segments`), `64 KiB` overlap integrity checks, AES-256-GCM encrypted temporary fallback credential restoration (`24h` TTL), one-shot expired-link refresh, and hardened multi-connection HTTP (`1`–`16`, default `8`) strictly for eligible direct user-submitted HTTP(S) file links and non-Browser-Fallback resumes with safe sequential fallback to `yt-dlp`.
- **Android 16 Live Alerts & Transient Download Strip:** Added promoted ongoing `Notification.ProgressStyle` alerts on Android 16 (API 36+) with user-selectable **Live Alert** vs **Classic** styles (one notification per download), a unified readiness status card with contextual permission prompting, and a 5-second transient `ActiveDownloadStrip` with dismiss when outside the Queue tab.
- **Searchable Settings Hub, Verified `Update All` & UI Polish:** Rebuilt Settings into a single continuous Hub across 10 sections (`30` settings), added Light/Dark/AMOLED/System themes, `Space Mono` or System font, adaptive About component rows (`GeckoView`, `uBlock Origin`, `yt-dlp`, `FFmpeg`), sequential verified `Update All` (`yt-dlp` + `uBlock Origin` only), rounded press-highlight clipping, Light-theme CTA contrast, and 14-locale runtime switching (including Arabic RTL).
- **Video/Audio Cover Art & Faster Publishing:** Enabled JPG cover-art thumbnail embedding across Video and non-WAV Audio, faster `FileChannel.transferTo` export with sampled MediaStore read-back verification (`SIZE_VERIFIED` / `HASH_VERIFIED` fallback) and single `MediaProbeCache` `ffprobe` pass, and upgraded `GeckoView` (`161.0.20261118180411`) plus core libraries.

### Downloads & Extraction
- **Pause & Resume Architecture:** Added `JobState.PAUSED`, `Room` migration `MIGRATION_2_3` (`download_segments`), timed checkpoint flushes (`<= 2s`), partial `.part` file retention, `noBackupFilesDir/ytdlp-cache` (`32 MiB` LRU cap) with `--write-info-json`/`--load-info-json` restricted strictly to internal staging, immediate `"Resuming…"` status, one-shot `HTTP 401/403/404/410` link refresh (`"Refreshing link…"`), and plain-language `ResumeFailureFormatter` error reporting. Removed legacy `resume_events` telemetry and cleans legacy `resume_events.json`/`.tmp` on startup.
- **Hardened Direct Multi-Connection HTTP:** Restricted `MultiConnectionHttpDownloader` (`shouldUseMultiConnectionForUrl`) to direct non-extractor HTTP(S) URLs (without playlists, trim, subtitles, SponsorBlock, or custom templates) and non-Browser-Fallback resumes; added GET-first range negotiation, validator (`ETag`/`Last-Modified`) and server-length consistency checks, safe `.part` cleanup on unsafe downgrade, and bounded `429`/`5xx` retries.
- **Cover-Art Thumbnails & Stream Validation:** Added `--embed-thumbnail --convert-thumbnails jpg` support and default setting for Video as well as non-WAV Audio, updated `AudioValidator` so `DISPOSITION:attached_pic` streams pass audio checks cleanly, and isolated unsupported container post-processing failures (`.webm`/`.avi`) from triggering Browser Fallback.
- **Faster Safe MediaStore & SAF Publication:** Switched staging export to `ParcelFileDescriptor` + `FileChannel.transferTo` (`6 MiB` chunks, API 29+ `FileUtils.copy` fallback, single final `fsync`), upfront destination free-space verification (`>= 1.05x`), single-pass `MediaProbeCache` inspection, sampled 3-window (`first`/`mid`/`last` `8 MiB`) MediaStore verification escalating to full SHA-256 read-back on mismatch/recovery/SAF, batched Room publication updates, and clear indeterminate `"Processing"` / determinate `"Saving to Downloads"` progress.

### Browser Fallback
- **`yt-dlp` Handoff & Candidate Failover:** Propagates `fromBrowserFallback = true` across `DownloadRequest`, `JobJsonCodec`, `ResumeCredentialStore`, and `DownloadRequestFactory.browserFallbackRequest()`, routing `DIRECT`, `HLS`, and `DASH` candidates to `yt-dlp` (leaving experimental `HlsDashResumableDownloader` dormant with zero active production callers). Executes deduplicated ranked candidate failover with clean per-candidate temp staging isolation (never switching after `publishStarted`).
- **Truthful Diagnostics & Interactive Verification:** Separates `TransferFailurePhase` and HTTP status causes instead of over-reporting `"No non-DRM media found"`, detects `cf-mitigated: challenge` / challenge pages via `GeckoMediaBridge`, and displays localized interactive verification prompts (`FallbackInteractionOverlay`) without bypassing anti-bot or DRM controls.
- **Extension & Header Security:** Fixed `uBlock Origin` initialization and XPI updates (`/data/user/0` symlink canonicalization via `PathGuards`, monotonic floor `>= 1.74.0`, private browsing readiness), hardened `media-detector/background.js` (`200..399` media status check, HTML rejection, MIME/`Content-Disposition` extensionless media support, challenge isolation), scrubbed placeholder `"[REDACTED]"` headers across Kotlin transports and extractors, and enforced `ExtensionPermissionPolicy` allowlists + `GeckoMediaBridge` extension sender checks.

### Interface, Notifications & Settings
- **Android 16 Live Alerts (`POST_PROMOTED_NOTIFICATIONS`):** Added monochrome wolf notification icon (`ic_notification`), `Notification.ProgressStyle` with a 1x1 transparent tracker icon (removing OEM tracker arrow artifacts), `shortCriticalText`, and `EXTRA_REQUEST_PROMOTED_ONGOING`; decoupled `DownloadAlertStyle` (`LIVE` vs `CLASSIC`) from OS permission state; enforced one notification per job on separate `vrka_live_alerts` and `vrka_downloads` channels; added unified `AlertReadiness` status card (`N0`/`N1`/`L1`/`C1`/`OK`) + one-tap Android Settings fixes; added once-per-install contextual `POST_NOTIFICATIONS` request; and demotes paused Live Alerts to classic after 15 minutes.
- **Unified Settings Hub, Themes & Polish:** Consolidated 10 sections (`30` indexed settings) into one rounded card with real-time 2-line search results, scroll/highlight persistence, Dark / Light / AMOLED / `System default` themes, `Space Mono` / `System Default` fonts, Light-theme `MaterialTheme.colorScheme.onPrimary` CTA contrast, rounded press-highlight clipping (`vrkaClickable` / `vrkaSelectable` / `vrkaToggleable`), `.imePadding()`, `.navigationBarsPadding()` on snackbars, and `SettingsInfoRow` / `FlowRow` / `heightIn` scaling across `fontScale` `1.0`/`1.15`/`1.3` and Arabic RTL.
- **Transient Top Download Strip:** When outside the Queue tab, `ActiveDownloadStrip` appears for `5,000 ms` on Queue departure or new/resumed transfers, consolidates multiple concurrent downloads, supports immediate dismiss without altering queue state, persists deadlines across configuration changes, and clears immediately when opening Queue or when no active jobs remain.
- **About, Verified `Update All`, Storage & Diagnostics:** Unified App + Component check status in **About**, added configurable **Automatic Checks** schedule (`Every launch`, `Once a day`, `Once a week`, `Manual only`, 24h `Later` snooze) and Wi-Fi-only `WorkManager` update downloads (`NetworkType.UNMETERED`), added adaptive inline **Component Versions** (`yt-dlp` calendar format without `"v"`, `uBlock Origin`, `GeckoView`, and validated `FFmpeg` `-version`), removed obsolete About Release Notes row, added mutex-guarded sequential **Update All** (`yt-dlp` and `uBlock Origin` only; never bundled `GeckoView`/`FFmpeg`) with clear pre-check and partial-failure reporting, streamlined **Storage and files** (**Save Folder**, **Ask Where to Save**, conditional **Cleanup Pending** fixing phantom staging dead-letters), and focused **Diagnostics** on **Failure Logs** + cleanup retry.
- **14-Locale Runtime Switching:** Replaced global `Locale.setDefault` mutation with configuration-aware resource resolution, ICU `RelativeDateTimeFormatter` + localized `"Just now"` (<60s), immediate notification channel resynchronization on language changes, localized failure/status strings, kept subtitle option helper copy focused concisely on the normal `yt-dlp` transfer path, and maintained 100% key and specifier parity across all 14 locales (`ar` RTL, `bn`, `zh-rCN`, `en`, `fr`, `de`, `gu`, `hi`, `kn`, `pt-rBR`, `pt-rPT`, `es`, `ta`, `te`).

### Security & Supply Chain
- **Allowlist Custom Command Policy (`CustomCommandPolicy`):** Replaced the flag blocklist with a canonical option allowlist, per-option arity/value validation, and full assembled `argv` verification (`--ignore-config`, `--no-update`, `-o` last), eliminating optparse prefix abbreviations and short-flag smuggling while keeping invalid saved legacy templates inactive and flagged for review.
- **Real-Path Staging & Custom Runtime Controls:** Added `PathGuards` UUID validation + symlink-aware `toRealPath()` directory confinement before staging cleanup or publication, placed custom `yt-dlp` builds behind an off-by-default switch requiring caller-supplied 64-char SHA-256 checksums + visible repo owner attribution + continuous on-disk hash verification (reverting to Stock on mismatch), added `RoomBlockingIoGuard`, pinned Gradle wrapper `distributionSha256Sum` + CI `gradle/actions/wrapper-validation`, removed orphaned `mozconfig`, and added `-PvrkaUnsignedRelease=true` for credential-isolated release compilation.

### Components & Dependencies
- **GeckoView (`arm64-v8a`):** `159.0.20261022150525` -> `161.0.20261118180411`
- **youtubedl-android:** `0.18.1` (`library` + `ffmpeg`, bundling `FFmpeg 7.1.1`)
- **Stock `yt-dlp` (bundled zipapp):** `2026.08.19` (updatable in-app via verified component updater; e.g., `2026.11.23`)
- **uBlock Origin (bundled XPI):** `1.74.0` (updatable in-app via AMO-verified component updater; e.g., `1.77.4`)
- **Core Libraries & Tooling:** Jetpack Compose BOM `2026.11.01`, Core KTX `1.19.1`, Lifecycle `2.11.0`, Coroutines `1.11.0`, DataStore `1.3.0`, WorkManager `2.12.0`, Room `2.8.5`, Paging `3.5.3`, Media3 `1.11.1`, OkHttp `5.5.1`, BouncyCastle `1.87`, Robolectric `4.18.1`, AndroidX Test (`core` `1.7.0`, `ext:junit` `1.3.0`, `runner` `1.7.0`), `org.json` `20251224`

### Compatibility & Upgrade Notes
- **Package & Platform:** `com.mvrk.vrka`, `versionCode 50200`, Android 8.0–16 (API `26`–`36`), `arm64-v8a` only.
- **Direct Upgrade:** Official `v5.1.5`, `v5.1.4`, `v5.1.3`, and `v5.1.2` installations upgrade in-place via **Settings -> About -> Check Now** or by installing `VRKA-Android-v5.2.0.apk` without uninstalling (Queue, History, Settings, and templates preserved). Installs on `v5.0.2` or older still require a one-time manual install of `VRKA-Android-v5.1.2.apk` first.
- **Known 16 KB Page-Size Native Limitation:** Top-level APK `zipalign -c -P 16 4` passes and `21/21` top-level `.so` files plus `140/140` Python ELFs and `107/112` FFmpeg ELFs are `0x4000` (16 KB) aligned, but five WebP libraries bundled inside `FFmpeg` (`libsharpyuv.so`, `libwebp.so`, `libwebpdecoder.so`, `libwebpdemux.so`, `libwebpmux.so`) remain 4 KB (`0x1000`) aligned. On 16 KB page-size Android devices, FFmpeg operations (merging, cover-art embedding, audio/H.264 conversions) may not start; usual 4 KB page-size devices are unaffected. Planned 16 KB native WebP rebuild is slated for **v5.3**.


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
