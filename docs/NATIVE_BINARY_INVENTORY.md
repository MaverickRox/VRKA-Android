# Native Binary Provenance Inventory

The machine-readable inventory is [native-binaries.json](native-binaries.json), and full package-level licensing notices (including Maven transitive dependencies and vendored UI components) are recorded in [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md). SHA-256 values
for Maven artifacts come from `gradle/verification-metadata.xml`; hashes for bundled files are
computed from the checked-in assets.

## Confirmed inventory

| Component | Delivery | Version | Origin | Bundled native/resource payload | Verification |
|---|---|---|---|---|---|
| Mozilla GeckoView | prebuilt AAR (direct, `MPL-2.0`) | 161.0.20261118180411 | Mozilla Maven | `libEGL_angle.so`, `libGLESv2_angle.so`, `libclearkey.so`, `libcrashhelper.so`, `libcrashtools.so`, `libfreebl3.so`, `libgkcodecs.so`, `liblgpllibs.so`, `libmozavcodec.so`, `libmozavutil.so`, `libmozglue.so`, `libnss3.so`, `libplugin-container.so`, `libsoftokn3.so`, `libxul.so`, `assets/omni.ja` | SHA-256 in verification metadata |
| youtubedl-android library | prebuilt AAR (direct, `GPL-3.0`) | 0.18.1 | Maven Central | `libpython.so` (`PSF-2.0`), `libpython.zip.so`, `libqjs.so` (`MIT`) | SHA-256 in verification metadata |
| youtubedl-android FFmpeg | prebuilt AAR (direct, `GPL-3.0-or-later`) | 0.18.1 (FFmpeg 7.1.1) | Maven Central / termux-packages | `libffmpeg.so` (317,120 B), `libffmpeg.zip.so` (repacked 35,584,414 B), `libffprobe.so` (233,664 B) (ARM64; configured `--enable-gpl --enable-version3`, NDK r28c) | SHA-256 in verification metadata & native-binaries.json; recursive `0x4000` ELF check |
| libwebp (`16 KB rebuild`) | checked-in source-built `.so` (`BSD-3-Clause`) | 1.6.0 (`SharpYuv 0.4.2`) | upstream `webmproject/libwebp` `v1.6.0` | `app/third-party/libwebp-1.6.0-16kb/arm64-v8a/lib{sharpyuv,webp,webpdecoder,webpdemux,webpmux}.so` (packed into `libffmpeg.zip.so`) | SHA-256 in `native-binaries.json`; NDK 27.0.12077973 `-Wl,-z,max-page-size=16384` |
| AndroidX Graphics Path | prebuilt AAR (transitive, `Apache-2.0`) | 1.1.0 | Google Maven | `libandroidx.graphics.path.so` (all `PT_LOAD` `0x4000` aligned) | SHA-256 in verification metadata & lockfile |
| AndroidX DataStore Core | prebuilt AAR (transitive, `Apache-2.0`) | 1.3.0 | Google Maven | `libdatastore_shared_counter.so` (all `PT_LOAD` `0x4000` aligned) | SHA-256 in verification metadata & lockfile |
| Stock yt-dlp runtime | bundled raw resource (`app/src/main/res/raw/ytdlp`, `Unlicense`) | `2026.12.06` (`3,074,680` B; updatable in-app via verified updater) | upstream yt-dlp zipapp (`yt-dlp/yt-dlp`) | overrides AAR `res/raw/ytdlp` | `SHA2-256SUMS.sig` OpenPGP verified (`AC0CBBE6848D6A873464AF4E57CF65933B5A7581`) + SHA-256 in `native-binaries.json` |
| yt-dlp OpenPGP key | bundled raw resource (`app/src/main/res/raw/ytdlp_pubkey.asc`) | pinned upstream key | upstream yt-dlp release signing key | trust anchor for `SecureComponentUpdater` | SHA-256 of checked-in asset |
| uBlock Origin | signed Firefox XPI asset (`GPL-3.0`) | pinned bundled XPI (`1.77.4`, `6,414,243` B; updatable in-app via AMO) | upstream uBlock release (`1.77.4` AMO signed) | `app/src/main/assets/extensions/ublock.xpi` | Monotonic floor (`>= 1.77.4`) + XPI PKCS#7/CMS + AMO CA SPKI + SHA-256 (`5ffd52b8...`) |
| VRKA Media Detector | first-party JS extension (`GPL-3.0`) | repository source | this repository | `manifest.json`, `background.js`, `content.js` | source review; LF asset hashes |
| Release public key | ASC resource | pinned v5.1.4–v5.3.0 trust anchor | this repository | `app/src/main/res/raw/vrka_release_pubkey.asc` | SHA-256 and fingerprint checks |

## What is not claimed

- These AARs and `yt-dlp` / `ublock.xpi` assets are downloaded prebuilt artifacts, not built reproducibly in this repository.
- A matching checksum proves artifact integrity relative to the committed metadata; it does not
  prove the upstream project is vulnerability-free.
- The bundled `res/raw/ytdlp` runtime and AAR native libraries (`libpython.so`, `libqjs.so`, `libffmpeg.so`, GeckoView `.so`s) are not independently rebuilt by
  VRKA. The official component updater can replace `yt-dlp` with a signed release artifact.
- Custom runtimes added by the user via GitHub `owner/repo` bypass stock trust-anchor verification and execute with application privileges after SHA-256 pinning and explicit confirmation; users must return to stock to restore stock provenance.
- No full native SBOM or binary-to-source reproducibility attestation is published for v5.1.3 or v5.1.4.
- Custom `yt-dlp` runtimes selected in Settings undergo SHA-256 pin verification, local corruption repair on re-install/update when matching the recorded digest, and explicit experimental-runtime confirmation (`YtDlpRuntimeManager`).
- CI detects changes to checked-in assets, lockfile pins, verification metadata, and dependency versions; it does not rebuild or
  byte-compare upstream native binaries.
- `ublock.xpi` and the checked-in `res/raw/ytdlp` zipapp are not covered by Gradle dependency monitoring; their upstream releases must be reviewed
  manually when updated.

## Update and monitoring procedure

1. Change the AAR version only through a reviewed dependency update and regenerate the lockfile
   and verification metadata.
2. Re-hash bundled assets and update `native-binaries.json`.
3. Review upstream release notes and security advisories for GeckoView, youtubedl-android,
   FFmpeg, and uBlock Origin.
4. Run the full JVM suite, lint, release compilation, and the API 36 provider tests before
   shipping a native dependency change.
5. Do not replace a functioning native binary solely to satisfy an inventory check.

## Android 16 KB Page-Size Alignment Audit (`v5.3.0`)

Verified recursively against `app-debug.apk`, `VRKA-v5.2.0-dev.apk`, and `app-devRelease.aab` using `tools/verify_16kb_alignment.py` (`llvm-readelf -l`) and Android SDK `zipalign -c -P 16 4`:

- **Top-level APK/AAB packaging & `lib/arm64-v8a/*.so`:** `zipalign -c -P 16 4` passes on both `debug` and `devRelease` APKs (`useLegacyPackaging = true`). All **21 / 21** top-level ELF binaries (`15` GeckoView, `2` `youtubedl-android:library`, `2` `youtubedl-android:ffmpeg`, `2` AndroidX) have `PT_LOAD` `p_align >= 0x4000` and congruent `(Offset % 0x4000) == (VirtAddr % 0x4000)`.
- **Extracted Python payload (`lib/arm64-v8a/libpython.zip.so`):** All **140 / 140** nested ELF binaries have `PT_LOAD` `p_align >= 0x4000` and congruent 16 KB page offsets.
- **Extracted FFmpeg payload (`lib/arm64-v8a/libffmpeg.zip.so`):** All **112 / 112** nested ELF binaries (including the 5 source-built `libwebp 1.6.0` libraries `usr/lib/lib{sharpyuv,webp,webpdecoder,webpdemux,webpmux}.so`) are `0x4000` aligned with **0 failures** (`273 / 273` total ELFs across top-level and nested archives). Upstream `io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1` remains the latest Maven Central release (`gradle/verification-metadata.xml` unchanged), while `tools/repack_ffmpeg_16kb.py` deterministically replaces the 5 WebP `.so` files during `merge*NativeLibs` (preserving all 179 remaining entries and 55 Unix symlinks bit-for-bit, changing archive size to `35,584,414` B so `FFmpeg.initFFmpeg` refreshes existing installs on upgrade).
