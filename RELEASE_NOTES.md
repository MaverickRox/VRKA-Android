# VRKA Android 5.3.0

## What's New

- **More reliable Browser Fallback:** Improved media candidate handling and reliability, using the browser page title as the download filename when extracted stream URLs use generic names, alongside stricter target validation and origin-scoped credential isolation.
- **Smarter download notifications and pause handling:** Prevented duplicate Live Alert and Classic cards for the same download, kept paused progress bars and percentages stable, and prevented stale callbacks from resetting a paused download.
- **Safer direct HTTP downloads:** Added adaptive concurrency handling for eligible direct HTTP transfers while keeping bounded and resumable behavior.
- **Full 16 KB page-size compatibility:** Rebuilt bundled WebP native libraries with 16 KB ELF alignment and verified 16 KB alignment across bundled native libraries and packaging.
- **Updated bundled components:** Updated bundled `yt-dlp` to `2026.12.06` and `uBlock Origin` to `1.77.4`, with executable validation before accepting component updates.
- **Security and diagnostic reliability:** Strengthened origin-scoped cookie/credential handling, private file-operation protections, bounded updater/bridge checks, strict dependency checksum locking, and `DiagnosticStore` persistence so early diagnostic entries are preserved.

## Upgrading

- Install `VRKA-Android-v5.3.0.apk` over an existing official `v5.2.0` or `v5.1.2`–`v5.1.5` installation (or update via **Settings -> About -> Check Now**) without uninstalling to keep Queue, History, Settings, and custom templates.
- Verify the APK against `SHA256SUMS` and the signed release manifest (`VRKA-Android-v5.3.0.manifest.json` + `.asc`).
