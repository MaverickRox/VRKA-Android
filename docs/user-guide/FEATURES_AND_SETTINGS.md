# Features & Settings Guide

## Video & Audio Acquisition (`yt-dlp` + `FFmpeg`)

- **Video Resolution & Frame Rate:** Select **Best available** or a target cap (`2160p 4K`, `1440p`, `1080p`, `720p`, `480p`, `360p`), plus **Prefer 60 FPS**.
- **Audio Extraction:** Choose **MP3** (selectable `128`–`320 kbps`), **Opus** (remuxed where native Opus exists, transcoded when needed), or uncompressed 16-bit PCM **WAV** (note: embedded cover thumbnails apply to non-WAV Audio and Video containers that support cover art, falling back cleanly on `.webm`/`.avi`/`.wav`).
- **Cover-Art Thumbnail Embedding:** Enabled by default (`Settings -> Downloads -> Embed cover art by default`) and toggleable per download on Video and non-WAV Audio sheets via `--embed-thumbnail --convert-thumbnails jpg`.
- **Trim, Subtitles & Playlists:** Expand **Advanced Options** to specify a start/end trim range (`Download Sections`), embed subtitles or auto-captions on normal `yt-dlp` transfers, or download a bounded playlist range.
- **Size Estimation Accuracy:**
  - Resolution chips show `~` approximate local estimates computed from the fetched format table so VRKA does not spawn multiple extra network requests on initial URL load.
  - The pre-download **Confirm download** modal runs metadata preflight using the exact `-f` format selector and 60 FPS sort used by the transfer. When a source omits byte sizes, VRKA displays `"Unavailable"` rather than guessing.
- **H.264 compatibility mode:** Off by default. Enable in **Settings -> Downloads** if your device player, gallery, or messaging app rejects VP9/AV1 tracks; FFmpeg re-encodes non-H.264 local video via `libx264` before publishing.

## Queue, Pause/Resume & Multi-Connection Engine

- **Pause & Resume:** Individual jobs or the entire active Queue can be paused (`PAUSED` state backed by Room v3 `download_segments`) and resumed later from staging chunks via `--continue` (for `yt-dlp`) or `.part` byte-range checkpoints without holding active foreground wake locks.
- **Multi-Connection Direct Downloads:** Enabled by default (`8` connections, adjustable `1`–`16` in **Settings -> Network and speed**) strictly for eligible direct non-extractor user-submitted HTTP(S) links (when playlists, trim, subtitles, SponsorBlock, and custom command templates are off) and eligible non-Browser-Fallback resumes. Negotiates with GET-first range and validator checks and automatically falls back sequentially to `yt-dlp` when byte ranges are unsupported or unsafe. Browser Fallback streams (`DIRECT`, `HLS`, `DASH`) hand directly to `yt-dlp`.
- **Sequential vs Concurrent Downloads:** Sequential (`1` job at a time) is enabled by default for thermal and bandwidth predictability. Concurrent mode (`2–4` simultaneous jobs) can be enabled in **Settings -> Network and speed**.
- **Crash-Safe Room Storage:** All queue jobs, retry attempts, pause/resume segments, publication transactions, and staging cleanup tasks are managed transactionally in SQLite/Room (`VrkaDatabase`). Completed files appear in **History** only after provider verification completes.

## Minimal Settings & Android 16 Live Alerts

- **Minimal Settings Hub:** Settings are organized into a continuous rounded Hub card covering 10 sections (*Appearance and language*, *Notifications and Live alerts*, *Downloads*, *Network and speed*, *Storage and files*, *Browser fallback*, *Components and updates*, *Advanced*, *Diagnostics*, *About*) with real-time localized search across 30 settings, breadcrumb paths, 2-line result wrapping, and 1.5 s row highlight navigation.
- **Storage and Files:** Configure the default **Save Folder**, toggle **Ask Where to Save** directly, and surface **Cleanup Pending** / **Retry Now** only when failed cleanup tasks remain. During saving, VRKA checks free space upfront, copies with kernel-assisted `FileChannel.transferTo`, shows determinate `"Saving to Downloads"` percentage and MB counters (and indeterminate `"Processing"` while FFmpeg works), and verifies MediaStore output via 3-sample checks.
- **Android 16 Live Alerts & Notifications:** Choose between **Live Alert** (Android 16 promoted status-bar pill + single card) and **Classic** per-job notifications regardless of current permission state. On first download VRKA requests notification permission once in context, and **Settings -> Notifications and Live alerts** displays a unified **Action Needed** / **Ready** status card with one-tap Android settings fixes when notifications, Live alerts, or channels are blocked. While outside the Queue tab, active downloads surface in a transient 5-second top strip with a dismiss control, while full ongoing progress remains on the Queue tab and in system notifications.
- **Components & Verified Update All:** Under **Settings -> Engine & Browser -> Components**, **Check All Updates** verifies `yt-dlp` and `uBlock Origin` manifests, and **Update All** sequentially updates eligible downloadable components (`yt-dlp` and `uBlock Origin` only; bundled `GeckoView` and `FFmpeg` are never downloaded or overwritten) with clear pre-check, failure, partial-result, and completion statuses.
- **About & Component Versions:** Unified app + component update status card with **Automatic Checks**, expandable **Component Versions** (`yt-dlp`, `uBlock Origin`, `GeckoView`, `FFmpeg`), **Source Code**, and **Report an Issue**.

## Browser Fallback (`GeckoView`)

When a direct `yt-dlp` attempt fails with an eligible anti-bot or client-side player failure:

1. VRKA launches a task-scoped private Mozilla **GeckoView** browser session.
2. Bundled **uBlock Origin** filters intrusive ads/popups locally, while the first-party **VRKA Media Detector** WebExtension observes stream requests and `<video>`/`<audio>` candidates.
3. Discovered candidates are ranked in Kotlin, estimated independently, and downloaded through the normal `yt-dlp` + `FFmpeg` pipeline once you choose a candidate.

*Note: Browser Fallback transfers through `yt-dlp`, and DRM/login/payment/CAPTCHA gates are never bypassed.*

## Advanced Settings & Security Controls

### Custom HTTP Headers
- Add custom `Referer`, `Origin`, or arbitrary request headers on normal requests.
- VRKA validates header names/values against RFC 7230 and blocks CRLF injection.
- Credential-bearing headers (`Authorization`, `Cookie`, tokens) are redacted as `[REDACTED]` in logs, diagnostics, and stored job summaries.

### Custom `yt-dlp` Command Templates
- Create reusable `argv` templates for normal downloads (e.g., `--limit-rate 2M`, `--no-playlist`). Templates are tokenized directly without a shell and validated against a strict canonical option allowlist.
- **Disallowed options:** Shell execution hooks (`--exec*`, `--external-downloader*`, `--downloader*`), output path overrides (`-o`, `-P`), config/plugin/batch files, proxy/insecure SSL overrides (`--proxy`, `--no-check-certificates`, `--prefer-insecure`), unapproved flags/abbreviations, and credential headers (`Cookie`, `Authorization`, `-H...`) are rejected both when saving templates and again when building `yt-dlp` requests. Incompatible legacy templates stay inactive and flagged for review.
- Allowed custom template headers are limited to non-credential metadata headers (`Accept`, `Accept-Language`, `Origin`, `Referer`, `User-Agent`, `X-Requested-With`).

### Custom `yt-dlp` Builds (Advanced)
- By default, VRKA uses the **stock** bundled `yt-dlp` binary (`app/src/main/res/raw/ytdlp`), which receives official OpenPGP-verified updates from **Components and Updates** (`Check All Updates` / `Update All`).
- **Custom yt-dlp Builds** is off by default (`Settings -> Advanced`). Enabling it lets advanced users add a GitHub `owner/repo` fork publishing a Python zipapp asset named `yt-dlp` alongside a caller-supplied 64-character SHA-256 checksum.
- Before installation or activation, VRKA displays an **Untrusted custom runtime** warning dialog with the repository owner, version, and SHA-256 checksum, verifies downloaded size and CPython `--version` execution in staging, and pins the SHA-256 locally. Every subsequent activation or app startup re-verifies the binary's SHA-256 and automatically reverts to **stock** if disabled, missing, or altered.

### Language & Appearance
- Supports **14 languages** (`ar` with full Right-to-Left layout, `bn`, `zh-rCN`, `en`, `fr`, `de`, `gu`, `hi`, `kn`, `pt-rBR`, `pt-rPT`, `es`, `ta`, `te`) plus System Default.
- Switch between **System default**, **Light**, and **Dark** themes (plus **AMOLED Black**), and between **VRKA Font** (`Space Mono`) and **System Font** (`Roboto`) with adaptive Liquid Glass navigation bar rendering (AGSL `RuntimeShader` on API 33+).

### In-App Self-Updater & Diagnostics
- **App Updates:** Checks GitHub Releases automatically according to **Automatic Checks** (*On every launch*, *Once a day* default, *Once a week*, or *Manual only*; 24-hour snooze on *Later*, optional Wi-Fi-only `WorkManager` downloads), verifies an OpenPGP-signed release manifest against the pinned RSA-4096 trust anchor (`0xD519380BEBA1B9F7`), checks version/versionCode monotonicity and expiration, and verifies APK SHA-256, package ID, target version code, and signing certificate before invoking Android's `PackageInstaller`.
- **On-Device Diagnostics:** Failed jobs retain a sanitized trace and optional local failure URLs; successful jobs clear URL context. Exporting diagnostics never sends data over the network unless you share the copied text yourself, and warns before an explicit opt-in for full original failure URLs.
