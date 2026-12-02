<div align="center">
  <img src="docs/assets/vrka-wolf-256.png" alt="VRKA Android Logo" width="128" />
  <h1>VRKA Android</h1>
  <p><b>Native Android media downloader with browser-assisted stream discovery</b></p>
  <p>
    <a href="https://github.com/MaverickRox/VRKA-Android/releases/latest"><b>Download</b></a> •
    <a href="docs/user-guide/GETTING_STARTED.md"><b>Getting Started</b></a> •
    <a href="CHANGELOG.md"><b>Changelog</b></a> •
    <a href="docs/README.md"><b>Documentation</b></a> •
    <a href="LICENSE"><b>License</b></a>
  </p>
  <p>
    <a href="https://github.com/MaverickRox/VRKA-Android/releases/latest"><img src="https://img.shields.io/github/v/release/MaverickRox/VRKA-Android?style=flat-square&label=Release&color=6F30D5" alt="Latest GitHub Release" /></a>
    <a href="https://github.com/MaverickRox/VRKA-Android/releases"><img src="https://img.shields.io/github/downloads/MaverickRox/VRKA-Android/total?style=flat-square&label=Downloads&color=2EA043" alt="Total GitHub Release Downloads" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square" alt="GPL-3.0 License" /></a>
    <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" />
    <img src="https://img.shields.io/badge/ABI-arm64--v8a-7B61FF?style=flat-square" alt="arm64-v8a" />
  </p>
  <p>
    <a href="https://orionstore.net/"><img src="https://raw.githubusercontent.com/RookieEnough/Orion-Store/refs/heads/main/assets/orion-badge.png" alt="Get it on Orion Store" height="44" /></a>
    &nbsp;
    <a href="https://fmhy.net/mobile#android-youtube-apps"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/available/fmhy/cozy.svg" alt="Listed on FMHY" height="44" /></a>
    &nbsp;
    <a href="https://www.opensourcealternatives.to"><img src="https://www.opensourcealternatives.to/badge-osa.svg" alt="As seen on Open Source Alternatives" height="44" /></a>
  </p>
  <p><sub>Available on <a href="https://orionstore.net/">Orion Store</a> (search <b>VRKA - Video Downloader</b>) • Listed in <a href="https://fmhy.net/mobile#android-youtube-apps">FMHY</a> (directory entry only, not an endorsement) • Open Source Alternatives submission pending review</sub></p>
</div>

---

**VRKA Android** is the native Kotlin and Jetpack Compose mobile counterpart of desktop [**VRKA**](https://github.com/MaverickRox/VRKA). All media extraction, stream remuxing, and optional local transcoding run on your device using bundled `yt-dlp`, `FFmpeg`, and a private Mozilla `GeckoView` session. There are no application analytics, ad SDKs, or telemetry — see [Privacy & Network Transparency](docs/PRIVACY_NETWORK.md) for details.

## Features

- **Video, audio & playlists:** Download video (`Best available` up to `2160p`, `Prefer 60 FPS`) or audio (`MP3`, `Opus`, `WAV`), trim sections, embed subtitles, and queue bounded playlists or single videos from composite links.
- **Browser-assisted stream discovery:** When direct extraction hits client-side players or anti-bot gates, a private `GeckoView` session with bundled `uBlock Origin` detects streams and lets you complete interactive checks without bypassing DRM, paywalls, or CAPTCHAs.
- **Pause, resume & direct speedups:** Pause and resume queued downloads reliably, with optional concurrent jobs and multi-connection HTTP acceleration for eligible direct links.
- **Local media processing & cover art:** Remux streams, embed JPG cover art on video and non-WAV audio, and optionally convert to H.264 for broader player compatibility.
- **Notifications & themeable UI:** Supports Android 16 Live Alerts and classic progress notifications, Light/Dark/AMOLED themes, `Space Mono` or system font, and 14 languages (including Arabic RTL).
- **Verified updates:** Built-in OpenPGP-verified app updates plus in-app updates for `yt-dlp` and `uBlock Origin` (with optional SHA-256-pinned custom `yt-dlp` builds).

## How it works

```mermaid
flowchart TD
    URL["Media URL"] --> YTDLP["Normal yt-dlp Extraction"]
    URL -->|"Eligible direct file URL"| HTTP["Direct HTTP Downloader<br/>(Multi-connection if range & validators pass;<br/>otherwise sequential HTTP)"]
    YTDLP -->|"Recoverable failure"| FB["Browser Fallback<br/>(Private GeckoView + uBlock Origin + Media Detector)"]
    FB -->|"User verification if prompted<br/>(no protection bypass)"| RANK["Observe, Validate & Rank Candidates"]
    RANK -->|"DIRECT / HLS / DASH"| YTDLP_FB["yt-dlp Transfer"]
    YTDLP --> PROC["Optional FFmpeg Processing & Output Validation"]
    YTDLP_FB --> PROC
    HTTP --> PROC
    PROC --> PUB["Publish to Downloads (MediaStore / SAF)"]
    PUB --> UI["Queue, History & Notifications"]
```

## Screenshots

<div align="center">
  <table>
    <tr>
      <td align="center" width="33%">
        <img src="docs/screenshots/01-playlist-selection.jpg" width="220" alt="Playlist selection dialog" /><br />
        <sub><b>Playlist selection</b></sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/screenshots/02-download-confirmation.jpg" width="220" alt="Download confirmation dialog" /><br />
        <sub><b>Download confirmation</b></sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/screenshots/04-video-options.jpg" width="220" alt="Video download options" /><br />
        <sub><b>Video options</b></sub>
      </td>
    </tr>
    <tr>
      <td align="center" width="33%">
        <img src="docs/screenshots/05-audio-options.jpg" width="220" alt="Audio download options" /><br />
        <sub><b>Audio options</b></sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/screenshots/06-settings.jpg" width="220" alt="Settings hub" /><br />
        <sub><b>Settings</b></sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/screenshots/07-components-and-updates.jpg" width="220" alt="Components and updates status" /><br />
        <sub><b>Components and updates</b></sub>
      </td>
    </tr>
    <tr>
      <td align="center" width="33%">
        <img src="docs/screenshots/08-download-queue.jpg" width="220" alt="Active download queue" /><br />
        <sub><b>Download queue</b></sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/screenshots/09-live-alert.jpg" width="220" alt="Android Live download alert" /><br />
        <sub><b>Live download alert</b></sub>
      </td>
      <td align="center" width="33%">
        <img src="docs/screenshots/10-download-history.jpg" width="220" alt="Completed download history" /><br />
        <sub><b>Download history</b></sub>
      </td>
    </tr>
  </table>
  <table>
    <tr>
      <td align="center" width="50%">
        <img src="docs/screenshots/11-browser-fallback.jpg" width="220" alt="Browser Fallback media detection" /><br />
        <sub><b>Browser Fallback media detection</b></sub>
      </td>
      <td align="center" width="50%">
        <img src="docs/screenshots/12-advanced-settings.jpg" width="220" alt="Advanced settings and verified yt-dlp build" /><br />
        <sub><b>Advanced settings</b></sub>
      </td>
    </tr>
  </table>
</div>

## Download

- **GitHub Releases:** Download the signed APK and checksums from [Latest Release](https://github.com/MaverickRox/VRKA-Android/releases/latest) (or browse [all releases](https://github.com/MaverickRox/VRKA-Android/releases)).
- **Orion Store:** Search for **VRKA - Video Downloader** in [Orion Store](https://orionstore.net/).
- **Install & Upgrade:** Install over an existing official release without uninstalling to keep your Queue, History, and Settings. See [Getting Started](docs/user-guide/GETTING_STARTED.md) for SHA-256 verification and older-version upgrade steps.

## Requirements

Android 8.0+ (API 26–36) on 64-bit ARM (`arm64-v8a`) devices.

## Build from source

See the [Build & Test Guide](docs/developer/BUILD_AND_TEST.md) for offline/strict Gradle build instructions and test setup.

## More information

- [Documentation Hub](docs/README.md) • [Features & Settings](docs/user-guide/FEATURES_AND_SETTINGS.md) • [Troubleshooting](docs/user-guide/TROUBLESHOOTING.md)
- [Changelog](CHANGELOG.md) • [Privacy & Network Transparency](docs/PRIVACY_NETWORK.md) • [Security Policy](SECURITY.md) • [Release Provenance](docs/RELEASE_PROVENANCE.md)

## License

Free software licensed under the [GNU General Public License v3.0](LICENSE). Third-party notices and the GPL-3.0 Section 6 corresponding source offer are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
