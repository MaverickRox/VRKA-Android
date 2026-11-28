package com.mvrk.vrka

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PathGuardsAndContainmentTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private lateinit var stagingRoot: File
    private lateinit var manager: VrkaDownloadManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stagingRoot = File(tempFolder.root, "staging").apply { mkdirs() }
        manager = VrkaDownloadManager(
            context = context,
            settingsRepository = SettingsRepository(context, scope),
            scope = scope,
            customStore = JobStore(File(tempFolder.root, "jobs.json")),
            customPublisher = OutputPublisher(
                context = context,
                settingsRepository = SettingsRepository(context, scope),
                journal = PublicationJournal(File(tempFolder.root, "journal.json")),
            ),
            customStagingRoot = stagingRoot,
            customStagingCleanupStore = StagingCleanupStore(File(tempFolder.root, "cleanup.json")),
            autoRecoverOnInit = false,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun uuidValidationRejectsTraversalAndNonUuidIdentifiers() {
        val valid = UUID.randomUUID().toString()
        assertEquals(valid, PathGuards.requireUuid(valid, "jobId"))
        assertTrue(PathGuards.isUuid(valid.uppercase()))

        listOf(
            "",
            " ",
            ".",
            "..",
            "../other",
            "job-1",
            "${valid}/../etc",
            "${valid}-extra",
            "00000000-0000-0000-0000-00000000000g",
        ).forEach { invalid ->
            assertFalse("Expected $invalid to fail UUID check", PathGuards.isUuid(invalid))
            assertThrows(IllegalArgumentException::class.java) {
                PathGuards.requireUuid(invalid, "jobId")
            }
        }
    }

    @Test
    fun requireInsideRejectsRootTraversalAndSymbolicLinks() {
        val root = File(tempFolder.root, "confined").apply { mkdirs() }
        val outside = File(tempFolder.root, "outside").apply { mkdirs() }
        val outsideSecret = File(outside, "secret.txt").apply { writeText("secret") }

        val validChild = PathGuards.requireInside(root, File(root, "valid-dir"), createDirectory = true)
        assertTrue(validChild.isDirectory)

        assertThrows(SecurityException::class.java) {
            PathGuards.requireInside(root, File(root, "../outside/evil"), createDirectory = true)
        }
        assertThrows(SecurityException::class.java) {
            PathGuards.requireInside(root, root, createDirectory = false)
        }

        val dirLink = File(root, "escape-dir").toPath()
        Files.createSymbolicLink(dirLink, outside.toPath())
        assertFalse(PathGuards.isInsideDirectory(root, dirLink.toFile()))
        assertFalse(PathGuards.isInsideDirectory(root, File(dirLink.toFile(), "secret.txt")))
        assertThrows(SecurityException::class.java) {
            PathGuards.requireInside(root, dirLink.toFile(), createDirectory = true)
        }

        val fileLink = File(validChild, "leak.mp4").toPath()
        Files.createSymbolicLink(fileLink, outsideSecret.toPath())
        assertFalse(PathGuards.isInsideDirectory(root, fileLink.toFile()))
    }

    @Test
    fun requireInsideSupportsAndroidUserZeroSymlinkAncestorWhileRejectingSubtreeSymlinks() {
        // Simulates Android /data/user/0 -> /data/data symlink above app filesDir.
        val realDataPkg = File(tempFolder.root, "data/data/com.mvrk.vrka").apply { mkdirs() }
        val realFilesDir = File(realDataPkg, "files").apply { mkdirs() }
        val userParent = File(tempFolder.root, "data/user").apply { mkdirs() }
        val userZeroLink = File(userParent, "0").toPath()
        Files.createSymbolicLink(userZeroLink, realDataPkg.toPath())

        val userZeroFiles = File(userZeroLink.toFile(), "files")
        val extXpisDir = PathGuards.requireInside(
            userZeroFiles,
            File(userZeroFiles, "extensions/xpis"),
            createDirectory = true,
        )
        assertTrue(extXpisDir.isDirectory)

        val resolvedChild = File(realFilesDir, "extensions/xpis/ublock.xpi").apply { writeText("xpi") }
        assertTrue(PathGuards.isInsideDirectory(userZeroFiles, resolvedChild))
        assertTrue(PathGuards.isInsideDirectory(realFilesDir, File(userZeroFiles, "extensions/xpis/ublock.xpi")))

        // Intermediate symlinks inside root must still be refused even if targeting another path inside root.
        val innerTarget = File(userZeroFiles, "other-dir").apply { mkdirs() }
        val innerSymlink = File(userZeroFiles, "inner-link").toPath()
        Files.createSymbolicLink(innerSymlink, innerTarget.toPath())
        assertFalse(PathGuards.isInsideDirectory(userZeroFiles, File(innerSymlink.toFile(), "ublock.xpi")))
    }

    @Test
    fun outputPathsOutsideStagingOrViaSymlinkFailJobBeforePublication() {
        val jobId = UUID.randomUUID().toString()
        val jobStaging = File(stagingRoot, jobId).apply { mkdirs() }
        val legit = File(jobStaging, "media.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val outside = File(tempFolder.root, "private-secret.mp4").apply { writeBytes(byteArrayOf(9, 9, 9)) }

        val validResult = manager.resolveVerifiedStagingOutputs(
            stagingDirectory = jobStaging,
            stdout = "__VRKA_OUTPUT__${legit.absolutePath}\n",
            customCommandMode = false,
        )
        assertEquals(listOf(legit), validResult)

        // Even when a valid file is also present, any escaping output path must fail the job.
        val mixedOut = "__VRKA_OUTPUT__${legit.absolutePath}\n__VRKA_OUTPUT__${outside.absolutePath}\n"
        assertThrows(SecurityException::class.java) {
            manager.resolveVerifiedStagingOutputs(
                stagingDirectory = jobStaging,
                stdout = mixedOut,
                customCommandMode = false,
            )
        }

        val traversalOut = "__VRKA_OUTPUT__${jobStaging.absolutePath}/../${outside.name}\n"
        assertThrows(SecurityException::class.java) {
            manager.resolveVerifiedStagingOutputs(
                stagingDirectory = jobStaging,
                stdout = traversalOut,
                customCommandMode = false,
            )
        }

        val symlinkFile = File(jobStaging, "escaped-link.mp4")
        Files.createSymbolicLink(symlinkFile.toPath(), outside.toPath())
        assertThrows(SecurityException::class.java) {
            manager.resolveVerifiedStagingOutputs(
                stagingDirectory = jobStaging,
                stdout = "__VRKA_OUTPUT__${symlinkFile.absolutePath}\n",
                customCommandMode = false,
            )
        }
    }

    @Test
    fun runtimeManagerPathLookupRejectsTraversalAndNonUuidIds() {
        val runtimeManager = YtDlpRuntimeManager(
            context = context,
            scope = scope,
            transport = object : SecureComponentUpdater.HttpTransport {
                override fun fetchBytes(url: String, maxRedirects: Int) = ByteArray(0)
                override fun downloadToFile(url: String, destination: File, maxRedirects: Int) = ""
            },
            versionProbe = { null },
            binaryApplier = { Result.success(Unit) },
        )
        assertThrows(IllegalArgumentException::class.java) {
            runtimeManager.customRuntimePathFor("../stock")
        }
        assertThrows(IllegalArgumentException::class.java) {
            runtimeManager.customRuntimePathFor("not-a-uuid")
        }
        val validId = UUID.randomUUID().toString()
        val validPath = runtimeManager.customRuntimePathFor(validId)
        assertTrue(validPath.absolutePath.contains(validId))
    }
}
