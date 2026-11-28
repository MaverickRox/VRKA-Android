package com.mvrk.vrka

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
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
}
