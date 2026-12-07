package com.mvrk.vrka

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Canonical UUID and symlink-aware directory containment guards shared across
 * job staging directories, runtime binary storage, and verified updater directories.
 */
internal object PathGuards {
    private val uuidRegex = Regex(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
        RegexOption.IGNORE_CASE,
    )

    fun isUuid(value: String): Boolean {
        if (!uuidRegex.matches(value)) return false
        return runCatching { UUID.fromString(value) }.isSuccess
    }

    fun requireUuid(value: String, label: String = "identifier"): String {
        require(isUuid(value)) { "Invalid $label: expected canonical UUID." }
        return value
    }

    fun isSafeSingleSegmentId(value: String): Boolean =
        value.isNotBlank() &&
            value != "." &&
            value != ".." &&
            '/' !in value &&
            '\\' !in value &&
            '\u0000' !in value

    /**
     * Returns true when [child] resides strictly inside [root] using real-path
     * resolution (`toRealPath()`) on existing components, rejecting symlinks inside
     * the confined subtree and directory-traversal segments while tolerating canonical
     * ancestor symlinks above [root] (such as Android `/data/user/0 -> /data/data`).
     */
    fun isInsideDirectory(root: File, child: File): Boolean = runCatching {
        if (Files.isSymbolicLink(child.toPath())) return@runCatching false
        val rootNormalized = root.absoluteFile.toPath().normalize()
        val childNormalized = child.absoluteFile.toPath().normalize()
        if (childNormalized.startsWith(rootNormalized)) {
            var cursor: Path? = childNormalized
            while (cursor != null && cursor != rootNormalized && cursor.startsWith(rootNormalized)) {
                if (Files.isSymbolicLink(cursor)) return@runCatching false
                cursor = cursor.parent
            }
        }
        val rootPath = resolveRealOrNormalized(root)
        val childPath = resolveRealOrNormalized(child)
        childPath != rootPath && childPath.startsWith(rootPath)
    }.getOrDefault(false)

    fun isInsideOrEqualDirectory(root: File, candidate: File): Boolean = runCatching {
        if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(candidate.toPath())) {
            return@runCatching false
        }
        val rootPath = resolveRealOrNormalized(root)
        val candidatePath = resolveRealOrNormalized(candidate)
        candidatePath == rootPath || isInsideDirectory(root, candidate)
    }.getOrDefault(false)

    /**
     * Replaces [target] inside [root] from verified [source] without following symbolic links on
     * either source, target, or ancestor directories inside [root].
     */
    fun replaceFileAtomic(root: File, source: File, target: File) {
        requireInside(root, source, createDirectory = false)
        requireInside(root, target, createDirectory = false)
        if (Files.isSymbolicLink(source.toPath()) || !source.isFile) {
            throw SecurityException("Refusing invalid or symbolic-link source file: ${source.name}")
        }
        if (Files.isSymbolicLink(target.toPath())) {
            throw SecurityException("Refusing to replace symbolic-link target: ${target.name}")
        }
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            if (Files.isSymbolicLink(target.toPath())) {
                throw SecurityException("Symbolic-link target appeared before replace: ${target.name}")
            }
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        if (!isInsideDirectory(root, target) || Files.isSymbolicLink(target.toPath())) {
            throw SecurityException("Replaced file escaped confined root or became symbolic link: ${target.name}")
        }
    }

    /**
     * Verifies [child] is strictly nested inside [root], optionally creating
     * [child] (and [root] if absent) only after containment verification passes.
     */
    fun requireInside(root: File, child: File, createDirectory: Boolean = false): File {
        if (createDirectory) {
            if (Files.isSymbolicLink(root.toPath())) {
                throw SecurityException("Refusing symbolic-link root directory: ${root.name}")
            }
            if (!root.exists()) {
                root.mkdirs()
            }
        }
        if (!isInsideDirectory(root, child)) {
            throw SecurityException("Path escapes confined root directory: ${child.name}")
        }
        if (createDirectory) {
            if (Files.isSymbolicLink(child.toPath())) {
                throw SecurityException("Symbolic link directory rejected inside confined root.")
            }
            child.mkdirs()
            if (!isInsideDirectory(root, child)) {
                throw SecurityException("Resolved directory escapes confined root: ${child.name}")
            }
        }
        return child
    }

    private fun resolveRealOrNormalized(file: File): Path {
        val normalized = file.absoluteFile.toPath().normalize()
        var cursor: Path? = normalized
        val missingSuffix = ArrayDeque<Path>()
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor.fileName?.let { missingSuffix.addFirst(it) }
            cursor = cursor.parent
        }
        var resolved = if (cursor != null) {
            cursor.toRealPath()
        } else {
            file.canonicalFile.toPath()
        }
        for (segment in missingSuffix) {
            resolved = resolved.resolve(segment).normalize()
        }
        return resolved
    }

    /**
     * Opens a new owner-only (`0600`) file exclusively inside [root] using `O_NOFOLLOW`
     * where available on Android APIs, falling back cleanly to `NOFOLLOW_LINKS` + `CREATE_NEW`
     * on standard JVM environments so temporary credentials, manifests, and staging files
     * cannot follow a symlink during creation.
     */
    fun openPrivateFileExclusive(root: File, targetFile: File): OutputStream {
        requireInside(root, root.parentFile?.let { targetFile } ?: targetFile, createDirectory = false)
        if (!root.exists()) {
            if (Files.isSymbolicLink(root.toPath())) {
                throw SecurityException("Refusing symbolic-link root directory: ${root.name}")
            }
            root.mkdirs()
        }
        if (!isInsideDirectory(root, targetFile)) {
            throw SecurityException("File path escapes confined root directory: ${targetFile.name}")
        }
        val parent = targetFile.parentFile
        if (parent != null && parent != root) {
            requireInside(root, parent, createDirectory = true)
        }
        if (Files.isSymbolicLink(targetFile.toPath())) {
            throw SecurityException("Symbolic-link target rejected: ${targetFile.name}")
        }
        val useAndroidOs = !android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        if (useAndroidOs) {
            try {
                val osClass = Class.forName("android.system.Os")
                val constantsClass = Class.forName("android.system.OsConstants")
                val oWronly = constantsClass.getField("O_WRONLY").getInt(null)
                val oCreat = constantsClass.getField("O_CREAT").getInt(null)
                val oExcl = constantsClass.getField("O_EXCL").getInt(null)
                val oNofollow = constantsClass.getField("O_NOFOLLOW").getInt(null)
                val openMethod = osClass.getMethod(
                    "open",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                val fdObj = openMethod.invoke(
                    null,
                    targetFile.absolutePath,
                    oWronly or oCreat or oExcl or oNofollow,
                    0b110_000_000, // 0600 owner read/write only
                ) as? java.io.FileDescriptor
                if (fdObj != null && fdObj.valid()) {
                    val stat = osClass.getMethod("fstat", java.io.FileDescriptor::class.java).invoke(null, fdObj)
                    val stMode = stat.javaClass.getField("st_mode").getInt(stat)
                    val isReg = constantsClass.getMethod("S_ISREG", Int::class.javaPrimitiveType)
                        .invoke(null, stMode) as Boolean
                    if (!isReg || Files.isSymbolicLink(targetFile.toPath()) || !isInsideDirectory(root, targetFile)) {
                        runCatching { osClass.getMethod("close", java.io.FileDescriptor::class.java).invoke(null, fdObj) }
                        if (isInsideDirectory(root, targetFile)) {
                            runCatching { Files.deleteIfExists(targetFile.toPath()) }
                        }
                        throw SecurityException("Opened descriptor failed post-open regular-file/containment check: ${targetFile.name}")
                    }
                    return FileOutputStream(fdObj)
                }
            } catch (t: Throwable) {
                val unwrapped = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                if (unwrapped is java.io.IOException || unwrapped is SecurityException) {
                    throw SecurityException("Exclusive no-follow file creation failed for ${targetFile.name}", unwrapped)
                }
                if (unwrapped.javaClass.name == "android.system.ErrnoException") {
                    throw SecurityException("Exclusive no-follow file creation failed for ${targetFile.name}", unwrapped)
                }
            }
        }
        // Fallback / JVM path (API 26+ java.nio atomic CREATE_NEW + NOFOLLOW_LINKS)
        return Files.newOutputStream(
            targetFile.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
    }
}
