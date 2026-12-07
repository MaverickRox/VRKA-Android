import com.android.build.api.dsl.ApplicationExtension
import java.util.Properties


plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val productionSigningTaskNames = setOf(
    "assembleRelease",
    "bundleRelease",
    "installRelease",
    "packageRelease",
    "signRelease",
    "signReleaseBundle",
    "validateSigningReleaseBundle",
    "validateSigningRelease",
    "verifyReleaseSigning",
)
val productionSigningRequested = gradle.startParameter.taskNames.any { requestedTask ->
    requestedTask.substringAfterLast(':') in productionSigningTaskNames
}
val signingPropertiesFile = if (productionSigningRequested) {
    providers.environmentVariable("VRKA_SIGNING_PROPERTIES")
        .map { file(it) }
        .orElse(providers.provider {
            val localFile = rootProject.file("signing.properties")
            val userHome = System.getProperty("user.home")
            val userHomeFile = if (userHome != null) file("$userHome/.vrka-android-signing/signing.properties") else null
            when {
                localFile.isFile -> localFile
                userHomeFile?.isFile == true -> userHomeFile
                else -> null
            }
        })
        .orNull
} else {
    null
}
val signingProperties = if (productionSigningRequested) {
    signingPropertiesFile?.takeIf { it.isFile }?.inputStream()?.use { input ->
        Properties().apply { load(input) }
    }
} else {
    null
}
val geckoViewVersion = "161.0.20261118180411"
val ffmpegVersion = "7.1.1"

extensions.configure<ApplicationExtension> {
    namespace = "com.mvrk.vrka"
    compileSdk {
        version = release(37) {
            // GeckoView 161 publishes minCompileSdk 37.2; this only affects compilation.
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.mvrk.vrka"
        minSdk {
            version = release(26)
        }
        targetSdk {
            version = release(36)
        }
        versionCode = 50200
        versionName = "5.2.0"
        buildConfigField("String", "GECKOVIEW_VERSION", "\"$geckoViewVersion\"")
        buildConfigField("String", "FFMPEG_VERSION", "\"$ffmpegVersion\"")

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:!CVS:!thumbs.db:!picasa.ini:!*~"
    }

    lint {
        // Release validation must execute lint and fail on lint errors. Existing warnings are
        // tracked in TEST_RESULTS.md; this does not turn the warning backlog into new errors.
        checkReleaseBuilds = true
        abortOnError = true
        warningsAsErrors = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    sourceSets {
        getByName("androidTest") {
            assets.directories.add("$projectDir/schemas")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
        }
        if (signingProperties != null) {
            create("release") {
                val storeFilePath = signingProperties.getProperty("storeFile")
                val storeCandidate = file(storeFilePath)
                storeFile = if (storeCandidate.isAbsolute) {
                    storeCandidate
                } else {
                    signingPropertiesFile?.parentFile?.resolve(storeFilePath) ?: storeCandidate
                }
                storePassword = signingProperties.getProperty("storePassword")
                keyAlias = signingProperties.getProperty("keyAlias")
                keyPassword = signingProperties.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            signingConfig = signingConfigs.findByName("release")
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        create("devRelease") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            isDebuggable = false
            // Development builds are signed locally with the debug keystore; production
            // signing stays confined to the release build type.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

androidComponents {
    onVariants { variant ->
        if (variant.name == "devRelease") {
            variant.outputs.forEach { output ->
                output.outputFileName.set(
                    output.versionName.map { "VRKA-v$it-dev.apk" },
                )
            }
        }
    }
}

val webp16KbDir = layout.projectDirectory.dir("third-party/libwebp-1.6.0-16kb/arm64-v8a")
val repackFfmpeg16KbScript = rootProject.layout.projectDirectory.file("tools/repack_ffmpeg_16kb.py")

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("NativeLibs") }.configureEach {
    inputs.dir(webp16KbDir)
    inputs.file(repackFfmpeg16KbScript)
    val webpPath = webp16KbDir.asFile.absolutePath
    val scriptPath = repackFfmpeg16KbScript.asFile.absolutePath
    doLast {
        val zipTargets = outputs.files.files
            .flatMap { root -> root.walkTopDown().toList() }
            .filter { it.isFile && it.name == "libffmpeg.zip.so" && it.parentFile?.name == "arm64-v8a" }
        if (zipTargets.isEmpty()) {
            throw GradleException("Expected merged arm64-v8a/libffmpeg.zip.so in $name outputs")
        }
        val pythonCmd = listOf("python3", "python").firstOrNull { candidate ->
            try {
                ProcessBuilder(candidate, "--version").start().waitFor() == 0
            } catch (_: Exception) {
                false
            }
        } ?: throw GradleException("Python interpreter (python3/python) is required to repack 16 KB libffmpeg.zip.so")

        for (target in zipTargets) {
            val process = ProcessBuilder(
                pythonCmd,
                scriptPath,
                "--zip",
                target.absolutePath,
                "--webp-dir",
                webpPath,
            ).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw GradleException("repack_ffmpeg_16kb.py failed (exit=$exitCode) for ${target.absolutePath}:\n$out")
            }
            logger.lifecycle("16KB WebP repack ($name): ${out.trim()}")
        }
    }
}

abstract class VerifyReleaseSigningTask : DefaultTask() {
    @get:Input
    abstract val hasCredentials: Property<Boolean>

    @TaskAction
    fun verify() {
        if (!hasCredentials.get()) {
            throw GradleException(
                "Release signing credentials are missing. Release builds require explicit signing credentials.\n" +
                "Please configure VRKA_SIGNING_PROPERTIES environment variable pointing to your signing.properties file,\n" +
                "or place signing.properties in ~/.vrka-android-signing/signing.properties or the project root.\n" +
                "The file must specify storeFile, storePassword, keyAlias, and keyPassword."
            )
        }
    }
}

val hasReleaseSigning = signingProperties != null
val unsignedReleaseForApksigner =
    gradle.startParameter.projectProperties["vrkaUnsignedRelease"]?.toBoolean() == true
val verifyReleaseSigning = tasks.register<VerifyReleaseSigningTask>("verifyReleaseSigning") {
    hasCredentials.set(hasReleaseSigning || unsignedReleaseForApksigner)
}

tasks.matching { it.name in listOf("validateSigningRelease", "packageRelease") }.configureEach {
    dependsOn(verifyReleaseSigning)
}

dependencies {
    val roomVersion = "2.8.5"
    val pagingVersion = "3.5.3"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    implementation("androidx.room:room-paging:$roomVersion")
    implementation("androidx.paging:paging-runtime:$pagingVersion")
    implementation("androidx.paging:paging-compose:$pagingVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20251224")
    testImplementation("xpp3:xpp3:1.1.4c")
    testImplementation("xmlpull:xmlpull:1.1.3.1")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")

    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:$geckoViewVersion")
    implementation("org.bouncycastle:bcpg-jdk18on:1.87")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    val media3Version = "1.11.1"
    implementation("androidx.media3:media3-common:$media3Version")
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-datasource:$media3Version")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.room:room-testing:2.8.5")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}


ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    jvmArgs(
        "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
        "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
    )
}
