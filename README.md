<div align="center">
  <img src="docs/assets/vrka-wolf-256.png" alt="VRKA Android Logo" width="128" />
  <h1>VRKA Android</h1>
  <p><b>Native Android media downloader &amp; passive browser-assisted stream discovery</b></p>
  <p>
    <a href="https://github.com/MaverickRox/VRKA-Android/releases/latest"><b>Download APK (Releases)</b></a> •
    <a href="docs/README.md"><b>Documentation</b></a> •
    <a href="docs/user-guide/GETTING_STARTED.md"><b>Getting Started</b></a> •
    <a href="CHANGELOG.md"><b>Changelog</b></a> •
    <a href="SECURITY.md"><b>Security Policy</b></a> •
    <a href="LICENSE"><b>GPL-3.0</b></a>
  </p>
  <p>
    <a href="https://github.com/MaverickRox/VRKA-Android/releases/latest"><img src="https://img.shields.io/github/v/release/MaverickRox/VRKA-Android?style=flat-square&label=Release&color=6F30D5" alt="Latest GitHub Release" /></a>
    <a href="https://github.com/MaverickRox/VRKA-Android/releases"><img src="https://img.shields.io/github/downloads/MaverickRox/VRKA-Android/total?style=flat-square&label=Downloads&color=2EA043" alt="Total GitHub Release Downloads" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square" alt="GPL-3.0 License" /></a>
    <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026--36)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+ (API 26-36)" />
    <img src="https://img.shields.io/badge/ABI-arm64--v8a-7B61FF?style=flat-square" alt="ARM64 arm64-v8a" />
    <img src="https://img.shields.io/badge/Languages-14%20(RTL)-0A7EA4?style=flat-square" alt="14 Locales with RTL" />
  </p>
</div>

---

## Download & Distribution

- **Official Releases:** Download signed APKs, manifests, detached OpenPGP signatures, and checksums from [GitHub Releases](https://github.com/MaverickRox/VRKA-Android/releases/latest).
- **Package Identity:** `com.mvrk.vrka` • Android `8.0+` (API `26`–`36`) • `arm64-v8a` only • Current branch/source target: **v5.2.0** (`versionCode 50200`; prior published releases: [`v5.1.5`](https://github.com/MaverickRox/VRKA-Android/releases/tag/v5.1.5), [`v5.1.4`](https://github.com/MaverickRox/VRKA-Android/releases/tag/v5.1.4)).

<p>
  <a href="https://orionstore.net/"><img src="https://img.shields.io/badge/Orion%20Store-Available-6F30D5?style=for-the-badge&labelColor=14141F" alt="Available on Orion Store" /></a>
  <a href="https://fmhy.net/mobile#android-youtube-apps"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/available/fmhy/cozy.svg" alt="Featured on FMHY" height="55" /></a>
</p>

[![As seen on Open Source Alternatives](https://www.opensourcealternatives.to/badge-osa.svg)](https://www.opensourcealternatives.to)

<sub><b>Orion Store:</b> Search for <b>VRKA - Video Downloader</b> inside <a href="https://orionstore.net/">Orion Store</a>. <b>FMHY:</b> Listed in the <a href="https://fmhy.net/mobile#android-youtube-apps">Android YouTube Apps</a> index (index entry only; not an endorsement). <b>Open Source Alternatives:</b> Submission badge added as requested during project submission review (approval pending).</sub>

---

## What VRKA Does

**VRKA Android** is a native Kotlin and Jetpack Compose mobile counterpart of desktop [**VRKA**](https://github.com/MaverickRox/VRKA). All media extraction, stream remuxing, and optional local transcoding run directly on your device using bundled `yt-dlp`, `FFmpeg`, and a task-scoped private Mozilla `GeckoView` session.

## Capabilities (`v5.2.0`)

| Area | Capabilities |
| --- | --- |
| **Extraction & Formats** | Direct `yt-dlp` extraction across video (`Best available`, `2160p`–`360p`, `Prefer 60 FPS`) and audio (`MP3` `128`–`320 kbps`, `Opus`, `WAV`), bounded playlists, composite playlist/single-video choice, trim sections, subtitle download/embedding on the `yt-dlp` path, resolution-accurate size confirmation, and opt-in multi-connection HTTP (`1`–`16`, default `8`) strictly for eligible direct HTTP(S) file links with GET-first range/validator checks and sequential fallback. |
| **Browser-Assisted Discovery** | When an eligible extraction hits client-side players or anti-bot gates, VRKA launches a private `GeckoView` session with bundled `uBlock Origin` (`1.74.0` bundled; updatable in-app e.g. to `1.77.4`) and the first-party `VRKA Media Detector` WebExtension, offers user-driven challenge verification overlays without bypassing protections, performs ranked candidate failover, and routes selected `DIRECT`, `HLS`, and `DASH` candidates through `yt-dlp`. |
| **Audio & Video Processing** | Local `FFmpeg` (`7.1.1` via `youtubedl-android` `0.18.1`) container muxing, JPG cover-art thumbnail embedding across Video and non-WAV Audio, stream validation, and optional H.264 (`libx264`) Compatibility Mode. |
| **Queue, Resume & History** | Durable SQLite/Room (`VrkaDatabase`) authority with `PAUSED` queue persistence (`Room` v3 `download_segments`), `64 KiB` overlap checks, encrypted temporary candidate storage, one-shot link refresh, optional `2`–`4` job concurrency (sequential default), kernel-assisted `FileChannel.transferTo` export to `Downloads/VRKA` (MediaStore API 29+) or SAF (API 26–28), sampled read-back verification, and clear `Processing` / `Saving to Downloads` progress. |
| **Notifications & UI** | Android 16 (API 36+) `Live Alert` promoted status-bar pill + card and `Classic` progress notifications (one notification per download), unified permission readiness status & one-tap settings fix, 5-second transient `ActiveDownloadStrip` off the Queue tab, searchable 10-section Settings (`30` settings), Light/Dark/AMOLED/System themes, `Space Mono`/System font, and 14 languages (including Arabic RTL). |
| **Updates & Components** | OpenPGP-signed GitHub release self-updater (`0xD519380BEBA1B9F7`), configurable **Automatic Checks** schedule (`Every launch`, `Daily`, `Weekly`, `Manual only`), Wi-Fi-only update toggle, validated **About -> Component Versions**, sequential **Update All** (`yt-dlp` & `uBlock Origin` only; never bundled `GeckoView`/`FFmpeg`), and developer-gated custom `yt-dlp` builds with SHA-256 verification. |
| **Privacy & Security** | No application analytics, advertising, or crash-reporting SDKs; option-allowlist custom `yt-dlp` templates (no shell execution); real-path UUID staging containment; RFC 7230 header validation and credential redaction; explicit permission allowlists for bundled extensions. |

---

## Installation & Upgrading

- **Requirements:** `arm64-v8a` device running Android `8.0+` (API `26`–`36`); package ID `com.mvrk.vrka`.
- **Upgrading from `v5.1.5`, `v5.1.4`, `v5.1.3`, or `v5.1.2`:** Update in-app via **Settings -> About -> Check Now**, or install `VRKA-Android-v5.2.0.apk` directly over your existing official install without uninstalling. Queue, History, Settings, and custom command templates are preserved.
- **Upgrading from `v5.0.2` or older:** Due to a historical staging filename validation bug in the old `v5.0.2` client, install [`VRKA-Android-v5.1.2.apk`](https://github.com/MaverickRox/VRKA-Android/releases/tag/v5.1.2) manually over `v5.0.2` **without uninstalling**, open the app once, and then update normally to `v5.2.0`.
- **Release Notes & History:** See [RELEASE_NOTES.md](RELEASE_NOTES.md) and [CHANGELOG.md](CHANGELOG.md).

## Release Verification

Verify downloaded production assets using [SHA256SUMS](SHA256SUMS), the release manifest (`VRKA-Android-vX.Y.Z.manifest.json`), detached OpenPGP signature (`VRKA-Android-vX.Y.Z.manifest.json.asc`), and pinned public key [VRKA-Release-Public-Key.asc](VRKA-Release-Public-Key.asc):

- **Signing Certificate SHA-256:** `9BEFDBF4FB00ACEDB72F866CE4016944C95EA99448E205768383B310CA11E1FA`
- **Pinned OpenPGP Trust Anchor:** `0xD519380BEBA1B9F7` (`71165A658B3A8612AC2568C6D519380BEBA1B9F7`)

```bash
gpg --import VRKA-Release-Public-Key.asc
gpg --verify VRKA-Android-v5.2.0.manifest.json.asc VRKA-Android-v5.2.0.manifest.json
sha256sum -c SHA256SUMS --ignore-missing
```

---

## Documentation Navigation

| Audience | Links |
| --- | --- |
| **Users** | [Getting Started](docs/user-guide/GETTING_STARTED.md) • [Features & Settings](docs/user-guide/FEATURES_AND_SETTINGS.md) • [Troubleshooting](docs/user-guide/TROUBLESHOOTING.md) • [Known Limitations](KNOWN_LIMITATIONS.md) |
| **Developers** | [Documentation Hub](docs/README.md) • [Build & Test Guide](docs/developer/BUILD_AND_TEST.md) • [Production Architecture](CURRENT_PRODUCTION_ARCHITECTURE.md) • [Storage Architecture](docs/STORAGE_ARCHITECTURE.md) |
| **Security & Audits** | [Security Policy](SECURITY.md) • [Security Review](SECURITY_REVIEW.md) • [Privacy & Network](docs/PRIVACY_NETWORK.md) • [Updater & Command Model](docs/security/UPDATER_AND_CUSTOM_RUNTIME_MODEL.md) |
| **Supply Chain & Release** | [Release Notes](RELEASE_NOTES.md) • [Release Provenance](docs/RELEASE_PROVENANCE.md) • [Release Evidence](RELEASE_EVIDENCE.md) • [Device Validation](DEVICE_VALIDATION.md) • [Test Results](TEST_RESULTS.md) • [Dependency Management](docs/DEPENDENCY_MANAGEMENT.md) • [CI/CD Security](docs/CI_CD_SECURITY.md) |

---

## Privacy, Security & DRM Boundaries

- VRKA contains **no application analytics**, advertising, or telemetry SDK and never uploads Queue, History, or diagnostic logs to an application backend. Network traffic is strictly limited to user-requested downloads, user-initiated Browser Fallback sessions, and documented GitHub/AMO update checks; see [docs/PRIVACY_NETWORK.md](docs/PRIVACY_NETWORK.md).
- VRKA **never bypasses** DRM encryption, interactive login/payment walls, CAPTCHAs, or anti-bot protections.

## Known Limitations

- **16 KB Page-Size Devices (`arm64-v8a`):** While top-level APK ZIP alignment (`zipalign -P 16`) passes, five bundled WebP shared libraries inside the `FFmpeg` archive (`libsharpyuv.so`, `libwebp.so`, `libwebpdecoder.so`, `libwebpdemux.so`, `libwebpmux.so`) remain 4 KB aligned (`0x1000`). On 16 KB page-size devices, FFmpeg merging/conversion/cover-art tasks may fail to start until the planned **v5.3** rebuild. Standard 4 KB page-size devices are unaffected.
- **API 26–28 Storage:** Android 8.0–9.0 requires selecting a Storage Access Framework folder before starting downloads.
- See [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md) for full details.

---

## Architecture

```mermaid
flowchart TD
    subgraph UI["Jetpack Compose UI (14 Languages / Liquid Glass / Live Alerts)"]
        Home["Download Screen"]
        Queue["Queue &amp; Transient Strip"]
        History["History"]
        Settings["Settings &amp; Diagnostics"]
    end

    subgraph Core["Core Pipeline &amp; Durable Storage"]
        DM["VrkaDownloadManager"]
        DRF["DownloadRequestFactory<br/><i>CustomCommandPolicy Allowlist &amp; Header Redaction</i>"]
        RTM["YtDlpRuntimeManager<br/><i>SHA-256 Pinned Stock / Custom Runtime</i>"]
        MCONN["MultiConnectionHttpDownloader<br/><i>Direct HTTP(S) Links Only (Opt-In)</i>"]
        DB[("VrkaDatabase (Room v3 / SQLite)<br/><i>Jobs, Segments, Attempts, Publication &amp; Cleanup</i>")]
        FGS["Foreground DownloadService"]
    end

    subgraph Fallback["GeckoView Browser Fallback"]
        FBC["BrowserFallbackCoordinator &amp; FallbackEngine"]
        GV["Private GeckoView 161 Session<br/><i>uBlock Origin + VRKA Media Detector</i>"]
        RANK["Candidate Ranker &amp; Challenge Overlay"]
    end

    subgraph Export["Processing &amp; Android Publication"]
        FFMPEG["FFmpeg 7.1.1 (Remux / Cover Art / Optional H.264)"]
        PUB["OutputPublisher (MediaStore TransferTo / SAF)"]
    end

    subgraph SecurityUpdates["Self-Updater &amp; Component Updaters"]
        AUM["AppUpdateManager + ReleaseManifestVerifier<br/><i>Pinned RSA-4096 OpenPGP (0xD519380BEBA1B9F7)</i>"]
        CUM["ComponentUpdateManager<br/><i>Sequential Update All: yt-dlp &amp; uBlock Origin</i>"]
    end

    Home --> DM
    Queue --> DM
    DM --- DB
    DB --> History
    DM --- FGS
    DM -->|Direct file URLs| MCONN -.->|Fallback| DRF
    DM --> DRF --> RTM --> FFMPEG
    RTM -.->|Eligible extraction failure| FBC --> GV --> RANK -->|fromBrowserFallback| DRF
    FFMPEG --> PUB --> DB
    Settings -.-> AUM
    Settings -.-> CUM
```

## Origin, Attribution & License

- **Mobile Edition:** Native Android edition of desktop [**VRKA**](https://github.com/MaverickRox/VRKA) by [MaverickRox](https://github.com/MaverickRox).
- **Third-Party Software:** Uses `yt-dlp` (Unlicense), Mozilla `GeckoView` (MPL-2.0), `uBlock Origin` (GPL-3.0), `FFmpeg` (GPL-3.0-or-later), `Space Mono` (OFL-1.1), `Mornye` switch component (LGPL-3.0 / GPL-3.0), and `liquid_glass_easy` spring parameters (MIT). Full attribution and GNU GPL-3.0 Section 6 source offer are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- **License:** Free software under [GNU General Public License v3.0](LICENSE).
