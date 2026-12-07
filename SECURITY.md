# Security Policy

## Supported Versions

| Version | Supported | Notes |
| :--- | :--- | :--- |
| 5.3.0 | :white_check_mark: | Current official release (`versionCode` 50300) |
| 5.2.0 | :white_check_mark: | Prior stable release |
| 5.1.5 | :white_check_mark: | Prior stable release |
| 5.1.4 | :white_check_mark: | Prior stable release |
| 5.1.3 | :white_check_mark: | Prior stable release |
| 5.1.2 | :white_check_mark: | Prior stable release; supported upgrade bridge for v5.0.2 |
| 5.1.1 | :white_check_mark: | Prior stable release |
| 5.1.0 | :white_check_mark: | Prior stable release |
| 5.0.2 and older | :x: | Unsupported; use the one-time v5.1.2 bridge, then update to v5.1.5 or newer |

## Reporting a Vulnerability

Report vulnerabilities through the [GitHub security page](https://github.com/MaverickRox/VRKA-Android/security). Include reproduction steps and sanitized logs; do not attach cookies, authorization values, signed media URLs, or personal device identifiers.

## Release Integrity

The official production release APKs (`v5.3.0`, `v5.2.0`, `v5.1.5`, `v5.1.4`, `v5.1.3`, `v5.1.2`, `v5.1.1`, and `v5.1.0`) are signed with the VRKA RSA 4096-bit Android signing key (`9BEFDBF4FB00ACEDB72F866CE4016944C95EA99448E205768383B310CA11E1FA`). Verify signatures and SHA-256 against [RELEASE_EVIDENCE.md](RELEASE_EVIDENCE.md) or published [SHA256SUMS](SHA256SUMS) before installation. Release provenance records for official builds are documented in [docs/RELEASE_PROVENANCE.md](docs/RELEASE_PROVENANCE.md).

- **v5.3.0 Release APK:** `VRKA-Android-v5.3.0.apk`
- **v5.3.0 SHA-256:** `14baecfef10722b20a2b1b3fe61d6f372c878f7f9baa12cc270ce514144c73ed`
- **v5.3.0 updater manifest SHA-256:** `3344b45d5b80f4577949fb82fa9ec01f41d1dacb54d14038e1dc13bea792a84e`
- **v5.2.0 Release APK:** `VRKA-Android-v5.2.0.apk`
- **v5.2.0 SHA-256:** `b8580b0852bc5e130a4e160271ce7f07f5dec9c503addbeff447f2836809accf`
- **v5.2.0 updater manifest SHA-256:** `3392073a933371f385672f6d6caaea4a49d51f359168c6f4cabc059555010b4c`
- **v5.1.5 Release APK:** `VRKA-Android-v5.1.5.apk`
- **v5.1.5 SHA-256:** `cb61a6ba2f9ae2994c6c8bc9aa2d6afaacf325529adaa813739bfdece32e7c6b`
- **v5.1.5 updater manifest SHA-256:** `6527bc3041cf3ada52a43f100bc13a7bfcce38f0478b550ee0e36bc62ea10f73`
- **v5.1.4 Release APK:** `VRKA-Android-v5.1.4.apk`
- **v5.1.4 SHA-256:** `5535291ff60c89852f1b2b960379a3b2637576e833ab3951759522110bba5d97`
- **v5.1.4 updater manifest SHA-256:** `3b8cbf09cd3e836fe655714ebde7486d727f4988cb98734ce045a7d8ceb5d18e`
- **v5.1.3 Release APK (historical):** `VRKA-Android-v5.1.3.apk`
- **v5.1.2 SHA-256:** `3a28262db691858757afd9edbded1bedfcbbcef5d1eeeb56743a16d08eeafe9a`
- **v5.1.1 Release APK (historical):** `VRKA-Android-v5.1.1.apk`
- **v5.1.1 SHA-256:** `781d7910d9b5855d4060c247c09ac3f89156ebfd202c8af5385eea816380f4f8`
- **Android Signing Certificate SHA-256:** `9BEFDBF4FB00ACEDB72F866CE4016944C95EA99448E205768383B310CA11E1FA`

The `release` build type requires explicit signing properties; it has no debug-key fallback. Never publish signing properties, keystores, passwords, or private signing keys in this repository or artifact package. Key custody, backup, compromise response, and rotation are documented in [docs/KEY_MANAGEMENT.md](docs/KEY_MANAGEMENT.md); native component provenance is in [docs/NATIVE_BINARY_INVENTORY.md](docs/NATIVE_BINARY_INVENTORY.md); dependency controls are in [docs/DEPENDENCY_MANAGEMENT.md](docs/DEPENDENCY_MANAGEMENT.md).

## OpenPGP Release Signing and Trust Anchor

All official application updates are cryptographically authenticated using detached OpenPGP signatures over versioned release manifests (`VRKA-Android-vX.Y.Z.manifest.json`).

The application binary embeds and pins the official VRKA OpenPGP release signing public key:
- **User ID:** `VRKA Official Release Signer (VRKA Persistent Release Signing Key) <security@vrka.org>`
- **Key ID:** `0xD519380BEBA1B9F7`
- **Key Fingerprint:** `71165A658B3A8612AC2568C6D519380BEBA1B9F7`
- **Key Algorithm:** RSA 4096-bit
- **Resource Location:** `app/src/main/res/raw/vrka_release_pubkey.asc`

### Cryptographic Policy and Downgrade Defense
- **Detached OpenPGP Verification:** Release manifests require a single binary-document detached OpenPGP signature verified via `ReleaseManifestVerifier.verifyDetachedSignature` using the pinned trust anchor key ID and injected/wall clock for signature and key expiration checks. Multi-signature packets, trailing packets, and non-binary signature types are rejected.
- **Algorithm Enforcement:** Release signatures must use exactly SHA-256, SHA-384, or SHA-512. SHA-224, SHA-1, MD5, RIPEMD-160, and every other unspecified digest are rejected. Signature keys must be RSA; DSA and other key algorithms are rejected.
- **Issuer Fingerprint Verification:** Detached signatures must contain an issuer fingerprint subpacket in the **hashed** subpacket section that exactly matches the pinned trust anchor. Fingerprints that are missing, present only in the unhashed section, malformed, or mismatched are rejected.
- **Anti-Rollback Protection:** Monotonically increasing `metadata_revision` numbers prevent replay attacks and downgrade of release metadata. Verified revisions are persisted immediately at update check time and preserved across updates.
- **Anti-Downgrade & Minimum Updater Enforcement:** Updates with `versionCode` less than the currently installed version are rejected before download, and `min_updater_version` in the signed manifest is enforced against the installed version.
- **Anti-Freeze Protection:** Release manifests enforce an expiration timestamp (`expires_at`), preventing freeze attacks where an attacker serves stale but validly signed metadata.
- **Certificate Pinning:** The manifest binds the target APK to the production signing certificate SHA-256 (`9BEFDBF4FB00ACEDB72F866CE4016944C95EA99448E205768383B310CA11E1FA`).

## Privacy and network paths

VRKA contains no application analytics, advertising, or telemetry SDK. It still performs the
documented automatic update checks and user-requested media/browser network traffic; the exact
destinations and data exposure are recorded in [docs/PRIVACY_NETWORK.md](docs/PRIVACY_NETWORK.md).
Do not summarize this as "zero network traffic" or "zero tracking"; the narrower verified claim is
that there is no application analytics/telemetry upload.

## Security Boundaries

- Custom yt-dlp templates are argument arrays passed to yt-dlp, not shell commands. Validation uses a strict canonical option allowlist with explicit arity and per-option argument validation (not a blocklist), plus full assembled command validation before execution; config loading (`--ignore-config`), self-updates (`--no-update`), and unsafe flags/values are rejected, while legacy saved templates outside the policy are preserved as inactive and marked as needing review until edited. VRKA owns staging and publication paths, enforcing real-path (`toRealPath()`) directory containment, symlink rejection, and UUID path guards before staging cleanup or MediaStore/SAF publication.
- Custom yt-dlp runtime binaries are disabled by default behind a Developer Settings toggle (`customRuntimesEnabled = false`), require an explicit out-of-band SHA-256 checksum verified before persistence/activation, display the normalized repository owner (`MaverickRox` or custom fork owner) across install/activation cards and confirmations, and revert to the bundled Stock runtime when disabled.
- Browser Fallback always hands the selected candidate to the standard yt-dlp request path. It keeps the original public page URL as the job source and clears custom template arguments and user-defined headers before transfer construction. Captured browser headers are validated and origin-bound by `HeaderValidation`.
- GeckoView navigates in a task-scoped private session. `ExtensionPermissionPolicy` allowlists only `uBlock0@raymondhill.net` and `media-detector@vrka.mvrk.com` (never granting technical/interaction telemetry, unknown extensions, optional permission prompts, or silent permission expansion across updates), and `GeckoMediaBridge` verifies both the native app identity (`"browser"`) and extension sender identity before accepting candidate messages. The Settings clear action clears GeckoView cookies, DOM storage, auth sessions, site data, caches and the in-memory candidate bridge. It does not cancel an active task.
- Exported `MainActivity` intent routing treats `EXTRA_FALLBACK_JOB_ID`, `EXTRA_OPEN_QUEUE`, and `ACTION_OPEN_APP_UPDATE`/`EXTRA_OPEN_APP_UPDATE` as untrusted inputs: fallback extras require a canonical UUID matching an active `BROWSER_FALLBACK` job, queue extras require existing jobs, update restoration requires a valid pending/ready update, and all notification `PendingIntent`s are explicit and `FLAG_IMMUTABLE`.
- Gradle builds pin the wrapper distribution SHA-256 (`distributionSha256Sum`) and run `gradle/actions/wrapper-validation` pinned by full commit SHA in CI alongside verified dependency locking.
- Room cleanup operations suspend on `Dispatchers.IO` without `runBlocking`, synchronous Room persistence wrappers enforce `RoomBlockingIoGuard` to fail fast rather than blocking the Android main thread, and `OutputPublisher` checks available destination free space (`>= 1.05x`) before creation and verifies MediaStore outputs via size + 3-sample (`first`/`mid`/`last` 8 MiB) digests (escalating to full read-back on mismatch, crash recovery, and all SAF folder exports).
- User URLs are validated HTTP(S) inputs. They remain individual argv values; no shell is used.
- Failed-download diagnostics may retain the original submitted source URL for reproducibility, but credential-like query values, embedded signed CDN URLs, and source-userinfo are redacted. Successful downloads do not add source URLs. Diagnostic export shows a warning and requires an explicit opt-in to include the full original source URL. Avoid sharing diagnostic exports containing site or account identifiers.
- yt-dlp is the normal and Browser Fallback transfer engine. FFmpeg is used for local processing, probing and validation. The active browser extensions are the VRKA media detector and uBlock Origin. Dormant Media3 and gated N_m3u8DL-RE code are not advertised or routed as active download capabilities.

## Out of Scope

VRKA does not bypass DRM, authentication, payment, CAPTCHA, consent, or other site access controls. A compromised operating system or device can defeat application sandbox protections. A site's behavior and third-party component availability can change after release.
