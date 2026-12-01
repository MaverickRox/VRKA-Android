# VRKA Android 5.2.0

## What's New

- **More reliable Browser Fallback:** Improved stream detection and multi-candidate failover across direct, HLS, and DASH streams, with clearer challenge prompts, truthful failure messages, and fixed `uBlock Origin` checks.
- **Pause, resume & faster direct downloads:** Pause and resume queued downloads reliably, refresh expired links, and accelerate eligible direct file links with multi-connection HTTP downloads.
- **Android 16 Live Alerts & transient banner:** Choose between Live Alert and Classic notifications with one notification per download, one-tap permission fixes in Settings, and a brief dismissible download strip when browsing outside the Queue tab.
- **Redesigned Settings & verified component updates:** Search across 10 Settings sections (including Light/Dark/AMOLED themes, `Space Mono`, and 14 languages with Arabic RTL), check and update `yt-dlp` and `uBlock Origin` sequentially, and view bundled component versions in About.
- **Cover art & faster saving:** Embed JPG cover art into video and non-WAV audio downloads by default, with faster MediaStore file saving and upfront storage checks.
- **Safer custom commands & runtimes:** Stricter allowlist validation for custom `yt-dlp` command templates and optional developer-gated custom `yt-dlp` builds with SHA-256 verification.

## Upgrading

Update directly from **Settings → About → Check Now**, or install the APK from Assets over your existing VRKA installation without uninstalling. Your Queue, History, and Settings are preserved. (Upgrading from `v5.0.2` or older? See the [Getting Started upgrade note](https://github.com/MaverickRox/VRKA-Android/blob/main/docs/user-guide/GETTING_STARTED.md#2-fresh-install-or-upgrade).)
