# Privacy and Network Transparency

VRKA Android does not include an analytics, advertising, crash-reporting, or telemetry SDK. It
does not upload History, queue state, diagnostics, device identifiers, or account credentials to
an application-controlled backend. This is a narrower, source-verifiable claim than "zero
tracking"; the network paths below still exist and are disclosed here.

## Application-controlled requests

| Destination | Initiator | Trigger | Data sent | Persistent identifier |
|---|---|---|---|---|
| `api.github.com/repos/MaverickRox/VRKA-Android/releases/latest` | `AppUpdateManager` | Automatic once per 24 h at app start, or manual Settings check | HTTPS request, `User-Agent: VRKA-Android-AppUpdater`; GitHub receives normal network metadata | No app-generated account or device ID |
| Approved GitHub release asset hosts (`github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, `raw.githubusercontent.com`) | `AppUpdateManager` / `AppUpdateDownloadWorker` | User accepts an available update | HTTPS download of the signed manifest, signature, and APK; `User-Agent: VRKA-Android-AppUpdater` | No app-generated ID |
| `api.github.com/repos/gorhill/uBlock/releases/latest` and GitHub release assets | `ComponentUpdateManager` / `SecureComponentUpdater` | Automatic startup check with 24 h gate, or manual Components check | HTTPS request/User-Agent `VRKA-Android-Updater` or `VRKA-Android-SecureUpdater`; component version checks | No app-generated ID |
| `api.github.com/repos/yt-dlp/*/releases/latest` and GitHub release assets | Component updater / custom runtime manager | Automatic/manual component check, or user-added custom runtime | HTTPS request for release metadata and the selected `yt-dlp` zipapp | No app-generated ID |
| User-supplied media/provider URLs | `yt-dlp`, `MediaHttpTransport`, FFmpeg media assembly | User starts a download | URL, selected format, request headers/cookies required by that site, and transfer bytes | Only data required by the user's request; no analytics ID |
| Websites loaded in GeckoView Browser Fallback | GeckoView private session, uBlock Origin, VRKA Media Detector | User initiates Browser Fallback | Normal browser HTTP(S) traffic, cookies/site storage for that private session, page requests | Site-specific cookies; no VRKA account ID |
| User-entered custom runtime repository | `YtDlpRuntimeManager` through `SecureComponentUpdater.HttpTransport` | User adds/updates a custom runtime | GitHub API request and download of the `yt-dlp` asset | No app-generated ID |

The GitHub and AMO requests necessarily reveal the user's IP address and normal HTTP metadata to those hosts,
as any HTTPS client does. VRKA does not add an advertising ID, Android ID, account token, or
device fingerprint. Under **Settings -> About / Components and updates -> Automatic Checks**, users
can select **On every launch**, **Once a day** (default), **Once a week**, or **Manual only** (which
disables background startup update checks), and can restrict component downloads to Wi-Fi via
**Download over Wi-Fi only**. Manual checks can also be started directly from Settings.

## Local and diagnostic data

- Source URLs may be retained in failed-download diagnostics for reproducibility. Credential-like
  query values, signed CDN URLs, source-userinfo, cookies, and authorization headers are redacted.
  Successful downloads do not add a source URL.
- Diagnostic export is local and requires explicit user action. The export screen warns that a
  full original source URL can be included only with an explicit opt-in.
- History, queue metadata, Room migration records, and cleanup tasks are stored on-device. They
  are not uploaded by VRKA.
- Custom runtime binaries run as native code with the application's privileges; this is a local
  security boundary, not a network telemetry path.

## Component and browser boundaries

- yt-dlp and its site traffic are user-requested media acquisition, not application telemetry.
- Browser Fallback runs a task-scoped private GeckoView session. It loads the user's selected page
  and website resources; uBlock Origin filters requests locally, and the VRKA Media Detector
  observes requests locally without `webRequestBlocking`.
- Media Detector header capture (`background.js`) excludes static web assets and ad requests, keeps
  only bounded per-request state (at most 64 in-flight requests), isolates captured headers and DOM
  player metadata by tab ID and exact origin, purges entries on completion/error/redirect/tab-close/navigation,
  and never stores raw non-allowlisted credentials (`Authorization`, `X-*`).
- Downstream HTTP transfers (`RequestContext`, `HeaderValidation`, `MediaHttpTransport`,
  `MultiConnectionHttpDownloader`, `HlsDashResumableDownloader`, `ScopedCookieJar`, and
  `LoopbackEgressProxy`) scope sensitive credentials (`Cookie`, `Authorization`,
  `Proxy-Authorization`) strictly to exact origin (`scheme + host + port`) or cookie domain/path
  rules inside `yt-dlp`'s cookie jar, and strip sensitive credentials permanently across
  cross-origin redirects and on all cleartext `http://` requests (initial or downgraded).
- `android:usesCleartextTraffic="false"` in `AndroidManifest.xml` restricts the Android framework
  HTTP stack, not native Python / `yt-dlp` / FFmpeg child processes or user-initiated `http://`
  media URLs; media transfers therefore rely on `NetworkTargetPolicy` egress checks and cleartext
  credential stripping rather than claiming all media traffic uses HTTPS.
- `NetworkTargetPolicy` validates URLs and resolved IPs before native transfers and on redirects,
  pinning validated addresses and blocking unapproved private/loopback/link-local targets unless
  explicitly confirmed once by the user in Browser Fallback.
- No Discord integration, scrobbling service, lyrics provider, crash reporter, or application
  backend is present in the source.

## Source references

`AppUpdateManager`, `AppUpdateDownloadWorker`, `ComponentUpdateManager`, `ComponentUpdateWorker`,
`SecureComponentUpdater`, `OpenPgpDetachedVerifier`, `XpiSignatureVerifier`, `YtDlpRuntimeManager`,
`CustomRuntimeSource`, `VrkaDownloadManager`, `OutputPublisher`, `RequestContext`,
`HeaderValidation`, `ScopedCookieJar`, `NetworkTargetPolicy`, `MediaHttpTransport`,
`GeckoRuntimeManager`, and `DiagnosticStore` are the relevant source
classes. Network host allowlists and URL validation are enforced in code; this document does not
claim that third-party sites or GitHub handle data identically.
