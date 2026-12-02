# Build & Test Guide

## Toolchain Requirements

- **JDK:** JDK 21 recommended (JDK 17+ minimum for AGP 9.2; `compileOptions` targets Java 17 bytecode)
- **Compile SDK:** Android API 37, minor level 2 (`compileSdk = 37`, `minorApiLevel = 2` required by GeckoView 161 metadata)
- **Target / Min SDK:** `targetSdk = 36` / `minSdk = 26`
- **Target ABI:** `arm64-v8a` only
- **Android Build-Tools:** 36.0.0+ (`apksigner`, `zipalign`, `aapt2`)
- **Gradle Verification:** Committed `app/gradle.lockfile` + `gradle/verification-metadata.xml` (`--dependency-verification=strict`)

## Environment Setup

### Windows (PowerShell)
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:GRADLE_USER_HOME = "$env:USERPROFILE\.gradle"
```

### Linux / macOS (Bash)
```bash
export JAVA_HOME=/path/to/jbr
export ANDROID_HOME=~/Android/Sdk
```

## Full Local Verification (Matches CI Validation Gate)

Always keep `--dependency-verification=strict` enabled when running verification builds:

### Windows (PowerShell)
```powershell
.\gradlew.bat --no-daemon --no-configuration-cache --dependency-verification=strict --max-workers=2 `
  testDebugUnitTest compileDebugAndroidTestKotlin compileReleaseKotlin `
  lintDevRelease lintRelease assembleDevRelease
```

### Linux / macOS (Bash)
```bash
./gradlew --no-daemon --no-configuration-cache --dependency-verification=strict \
  testDebugUnitTest compileDebugAndroidTestKotlin compileReleaseKotlin \
  lintDevRelease lintRelease assembleDevRelease
```

Confirm lockfile hygiene afterward:
```bash
git diff --exit-code -- app/gradle.lockfile
git diff --check
```

## Build Types & Signing Isolation

| Build Type | Minified (R8) | Signing Config | Credentials Needed | Output Path |
|---|---|---|---|---|
| `debug` | No | Android debug key | No | `app/build/outputs/apk/debug/app-debug.apk` |
| `devRelease` | Yes (`minify + shrinkResources`) | Debug keystore | No | `app/build/outputs/apk/devRelease/` + `mapping.txt` |
| `release` | Yes (`minify + shrinkResources`) | Production `.p12` keystore | Explicit credentials required | `app/build/outputs/apk/release/app-release.apk` |

Production signing properties (`signing.properties`) are **never** committed to Git and **never** loaded by `debug`, `devRelease`, unit tests, or CI jobs. Unsigned release APKs can be built with `-PvrkaUnsignedRelease=true assembleRelease` for offline `zipalign` + `apksigner` signing; Gradle loads signing credentials only when explicit production signing properties are configured.

## API 36 Emulator Provider Instrumentation Tests

With an API 36 Android emulator running (supporting `arm64-v8a` translation or native ABI):

### Windows (PowerShell)
```powershell
.\gradlew.bat --no-daemon connectedDebugAndroidTest `
  '-Pandroid.testInstrumentationRunnerArguments.class=com.mvrk.vrka.SafPublicationIntegrationTest,com.mvrk.vrka.PublicationStorageIntegrationTest'
```

### Linux / macOS (Bash)
```bash
./gradlew --no-daemon connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.mvrk.vrka.SafPublicationIntegrationTest,com.mvrk.vrka.PublicationStorageIntegrationTest
```

## Updating Locked Dependencies

See [Dependency Management](../DEPENDENCY_MANAGEMENT.md) before modifying dependency coordinates or versions in `app/build.gradle.kts` or `.github/workflows/ci.yml`.

## Gradle & CI Supply-Chain Audit

- **Wrapper & CI (`ce460bf`):** Pinned Gradle `9.4.1` `distributionSha256Sum` in `gradle/wrapper/gradle-wrapper.properties` and added commit-pinned `gradle/actions/wrapper-validation` (`v4`) to both CI jobs in `.github/workflows/ci.yml`. All workflow actions are pinned to 40-character commit SHAs, top-level permissions are `contents: read`, and no signing secrets are exposed in CI.
- **Dependencies (`2eb669a`, `2ad0b7d`, `be2004c`, `49e45af`):** Updated GeckoView (`161.0.20261118180411`), Compose BOM (`2026.11.01`) & AndroidX, BouncyCastle (`1.87`), Coroutines (`1.11.0`), OkHttp (`5.5.1`), and test dependencies (`Robolectric 4.18.1`, `androidx.test`), with `app/gradle.lockfile` and `gradle/verification-metadata.xml` regenerated and verified under `--dependency-verification=strict`.
