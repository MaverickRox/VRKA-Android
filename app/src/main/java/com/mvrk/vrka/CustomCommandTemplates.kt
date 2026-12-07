package com.mvrk.vrka

import java.io.File
import java.net.URI
import java.util.Locale
import java.util.UUID

data class YtDlpCommandTemplate(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val arguments: List<String>,
) {
    /** Returns a validation error if this template is not permitted under [CustomCommandPolicy]. */
    fun validationError(): String? = CustomCommandPolicy.validateTemplate(name, arguments)

    val isValid: Boolean
        get() = validationError() == null
}

internal data class TemplateDeletionResult(
    val templates: List<YtDlpCommandTemplate>,
    val selectedTemplateId: String,
)

/**
 * Strict canonical allowlist policy for yt-dlp command templates and per-job arguments.
 *
 * Python `optparse` accepts unambiguous option prefixes (e.g., `--no-check-c`, `--pat=`,
 * `--prefer-i`) and attached short-option values (`-a/path`), so blocklists are insufficient.
 * Only exact canonical option spellings with arity and per-option value checks are permitted.
 */
internal object CustomCommandPolicy {
    const val MAX_TEMPLATES = 20
    const val MAX_ARGUMENTS = 80
    const val MAX_TEMPLATE_CHARS = 8_000
    private const val MAX_VALUE_CHARS = 512

    private enum class OptionArity {
        FLAG,
        SINGLE_VALUE,
    }

    private data class OptionSpec(
        val arity: OptionArity,
        val validator: ((String) -> String?)? = null,
    )

    private val safeCustomHeaderNames = setOf(
        // Templates persist in preferences and job history, so credential-bearing headers
        // must never be accepted here. Browser-session cookies use the ephemeral handoff path.
        "accept",
        "accept-language",
        "origin",
        "referer",
        "user-agent",
        "x-requested-with",
    )

    private val positiveIntRegex = Regex("""[1-9][0-9]{0,5}""")
    private val floatRegex = Regex("""[0-9]+(\.[0-9]+)?""")
    private val rateRegex = Regex("""[0-9]+(\.[0-9]+)?[kKmMgGtT]?""")
    private val retriesRegex = Regex("""([0-9]{1,3}|infinite)""")
    private val playlistItemsRegex = Regex("""[0-9]+([,:-][0-9]*)*""")
    private val audioFormatValues = setOf("best", "aac", "alac", "flac", "m4a", "mp3", "opus", "vorbis", "wav")
    private val audioQualityRegex = Regex("""([0-9]|10|[0-9]{2,4}[kKmM])""")
    private val thumbnailFormatValues = setOf("jpg", "png", "webp")
    private val containerListRegex = Regex("""[a-z0-9]{2,8}(/[a-z0-9]{2,8})*""")
    private val subLangsRegex = Regex("""[A-Za-z0-9._*,+-]+""")
    private val subFormatRegex = Regex("""[A-Za-z0-9/_-]+""")
    private val tokenListRegex = Regex("""[A-Za-z0-9_ ,+-]+""")
    private val compatRegex = Regex("""[A-Za-z0-9.,_+-]+""")
    private val extractorArgsRegex = Regex("""[A-Za-z0-9.,:;_=+/ -]+""")
    private val waitRangeRegex = Regex("""[0-9]+(-[0-9]+)?""")
    private val downloadSectionsRegex = Regex("""\*?[A-Za-z0-9:._,-]+""")
    private val formatSortRegex = Regex("""[A-Za-z0-9_+,.:-]+""")

    private fun validateRegex(value: String, regex: Regex, errorMessage: String): String? =
        if (regex.matches(value)) null else errorMessage

    private fun validateIntRange(value: String, min: Int, max: Int, label: String): String? {
        val parsed = value.toIntOrNull()
        return if (parsed != null && parsed in min..max) {
            null
        } else {
            "$label must be a whole number between $min and $max."
        }
    }

    private fun validateSleepSeconds(value: String): String? {
        val parsed = value.toDoubleOrNull()
        return if (floatRegex.matches(value) && parsed != null && parsed.isFinite() && parsed <= 3_600.0) {
            null
        } else {
            "Duration must be a number of seconds between 0 and 3600."
        }
    }

    private fun validateHeaderValue(value: String): String? =
        if (containsUnsafeTemplateHeader(value)) {
            "Authorization and credential-like custom headers cannot be used in templates because yt-dlp cannot safely scope them across redirects."
        } else {
            null
        }

    private fun validateRefererValue(value: String): String? =
        if (isHttpUrl(value)) null else "Referer must be a valid http or https URL."

    /** Options permitted in both normal per-job custom arguments and custom templates. */
    private val customArgumentAllowedOptions: Map<String, OptionSpec> = linkedMapOf(
        "--no-cache-dir" to OptionSpec(OptionArity.FLAG),
        "--geo-bypass" to OptionSpec(OptionArity.FLAG),
        "--no-overwrites" to OptionSpec(OptionArity.FLAG),
        "-w" to OptionSpec(OptionArity.FLAG),
        "-c" to OptionSpec(OptionArity.FLAG),
        "--continue" to OptionSpec(OptionArity.FLAG),
        "--no-mtime" to OptionSpec(OptionArity.FLAG),
        "-i" to OptionSpec(OptionArity.FLAG),
        "--ignore-errors" to OptionSpec(OptionArity.FLAG),
        "--no-abort-on-error" to OptionSpec(OptionArity.FLAG),
        "-r" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, rateRegex, "Invalid --limit-rate value.") },
        "--limit-rate" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, rateRegex, "Invalid --limit-rate value.") },
        "--rate-limit" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, rateRegex, "Invalid --limit-rate value.") },
        "-R" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, retriesRegex, "Retries must be 0-999 or infinite.") },
        "--retries" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, retriesRegex, "Retries must be 0-999 or infinite.") },
        "--fragment-retries" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, retriesRegex, "Fragment retries must be 0-999 or infinite.") },
        "--extractor-retries" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, retriesRegex, "Extractor retries must be 0-999 or infinite.") },
        "-N" to OptionSpec(OptionArity.SINGLE_VALUE) { validateIntRange(it, 1, 16, "Concurrent fragments") },
        "--concurrent-fragments" to OptionSpec(OptionArity.SINGLE_VALUE) { validateIntRange(it, 1, 16, "Concurrent fragments") },
        "--sleep-interval" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateSleepSeconds),
        "--min-sleep-interval" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateSleepSeconds),
        "--max-sleep-interval" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateSleepSeconds),
        "--sleep-subtitles" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateSleepSeconds),
        "--socket-timeout" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateSleepSeconds),
        "--compat-options" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, compatRegex, "Invalid --compat-options value.") },
        "--extractor-args" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, extractorArgsRegex, "Invalid --extractor-args value.") },
        "--add-header" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateHeaderValue),
        "--add-headers" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateHeaderValue),
        "--user-agent" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it.isNotBlank() && it.length <= 256) null else "Invalid --user-agent value."
        },
        "--referer" to OptionSpec(OptionArity.SINGLE_VALUE, ::validateRefererValue),
    )

    /** Additional options allowed only in user-authored custom command templates. */
    private val templateOnlyAllowedOptions: Map<String, OptionSpec> = linkedMapOf(
        "--no-playlist" to OptionSpec(OptionArity.FLAG),
        "--yes-playlist" to OptionSpec(OptionArity.FLAG),
        "-x" to OptionSpec(OptionArity.FLAG),
        "--extract-audio" to OptionSpec(OptionArity.FLAG),
        "--embed-thumbnail" to OptionSpec(OptionArity.FLAG),
        "--embed-metadata" to OptionSpec(OptionArity.FLAG),
        "--add-metadata" to OptionSpec(OptionArity.FLAG),
        "--embed-subs" to OptionSpec(OptionArity.FLAG),
        "--embed-chapters" to OptionSpec(OptionArity.FLAG),
        "--add-chapters" to OptionSpec(OptionArity.FLAG),
        "--write-subs" to OptionSpec(OptionArity.FLAG),
        "--write-srt" to OptionSpec(OptionArity.FLAG),
        "--write-auto-subs" to OptionSpec(OptionArity.FLAG),
        "--write-automatic-subs" to OptionSpec(OptionArity.FLAG),
        "--force-keyframes-at-cuts" to OptionSpec(OptionArity.FLAG),
        "--split-chapters" to OptionSpec(OptionArity.FLAG),
        "--split-tracks" to OptionSpec(OptionArity.FLAG),
        "--hls-use-mpegts" to OptionSpec(OptionArity.FLAG),
        "--prefer-free-formats" to OptionSpec(OptionArity.FLAG),
        "-k" to OptionSpec(OptionArity.FLAG),
        "--keep-video" to OptionSpec(OptionArity.FLAG),
        "--no-keep-video" to OptionSpec(OptionArity.FLAG),
        "--live-from-start" to OptionSpec(OptionArity.FLAG),
        "--xattrs" to OptionSpec(OptionArity.FLAG),
        "--xattr" to OptionSpec(OptionArity.FLAG),
        "-f" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it.isNotBlank() && it.length <= 256) null else "Invalid --format selector."
        },
        "--format" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it.isNotBlank() && it.length <= 256) null else "Invalid --format selector."
        },
        "-S" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, formatSortRegex, "Invalid --format-sort value.") },
        "--format-sort" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, formatSortRegex, "Invalid --format-sort value.") },
        "--audio-format" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it in audioFormatValues) null else "Unsupported --audio-format: $it"
        },
        "--audio-quality" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, audioQualityRegex, "Invalid --audio-quality value.") },
        "--convert-thumbnails" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it in thumbnailFormatValues) null else "Unsupported --convert-thumbnails format: $it"
        },
        "--merge-output-format" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, containerListRegex, "Invalid --merge-output-format value.") },
        "--remux-video" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, containerListRegex, "Invalid --remux-video value.") },
        "--recode-video" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, containerListRegex, "Invalid --recode-video value.") },
        "--sub-langs" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, subLangsRegex, "Invalid --sub-langs value.") },
        "--srt-langs" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, subLangsRegex, "Invalid --sub-langs value.") },
        "--sub-format" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, subFormatRegex, "Invalid --sub-format value.") },
        "--playlist-start" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (positiveIntRegex.matches(it)) validateIntRange(it, 1, 100_000, "Playlist start") else "Playlist start must be a positive integer."
        },
        "--playlist-end" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (positiveIntRegex.matches(it)) validateIntRange(it, 1, 100_000, "Playlist end") else "Playlist end must be a positive integer."
        },
        "-I" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, playlistItemsRegex, "Invalid --playlist-items value.") },
        "--playlist-items" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, playlistItemsRegex, "Invalid --playlist-items value.") },
        "--match-filter" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it.isNotBlank() && it.length <= 256) null else "Invalid --match-filter value."
        },
        "--match-filters" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it.isNotBlank() && it.length <= 256) null else "Invalid --match-filters value."
        },
        "--download-sections" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, downloadSectionsRegex, "Invalid --download-sections value.") },
        "--wait-for-video" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, waitRangeRegex, "Invalid --wait-for-video value.") },
        "--sponsorblock-mark" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, tokenListRegex, "Invalid --sponsorblock-mark value.") },
        "--sponsorblock-remove" to OptionSpec(OptionArity.SINGLE_VALUE) { validateRegex(it, tokenListRegex, "Invalid --sponsorblock-remove value.") },
        "--parse-metadata" to OptionSpec(OptionArity.SINGLE_VALUE) {
            if (it.isNotBlank() && it.length <= 200) null else "Invalid --parse-metadata value."
        },
    )

    private val templateAllowedOptions: Map<String, OptionSpec> =
        customArgumentAllowedOptions + templateOnlyAllowedOptions

    /** Additional options emitted exclusively by VRKA itself during assembled-argv checks. */
    private val vrkaInternalOptions: Map<String, OptionSpec> = linkedMapOf(
        "--ignore-config" to OptionSpec(OptionArity.FLAG),
        "--no-update" to OptionSpec(OptionArity.FLAG),
        "--newline" to OptionSpec(OptionArity.FLAG),
        "--progress" to OptionSpec(OptionArity.FLAG),
        "--legacy-server-connect" to OptionSpec(OptionArity.FLAG),
        "--no-warnings" to OptionSpec(OptionArity.FLAG),
        "--simulate" to OptionSpec(OptionArity.FLAG),
        "--dump-single-json" to OptionSpec(OptionArity.FLAG),
        "--flat-playlist" to OptionSpec(OptionArity.FLAG),
        "--print" to OptionSpec(OptionArity.SINGLE_VALUE),
        "-o" to OptionSpec(OptionArity.SINGLE_VALUE),
        "--cache-dir" to OptionSpec(OptionArity.SINGLE_VALUE),
        "--write-info-json" to OptionSpec(OptionArity.FLAG),
        "--load-info-json" to OptionSpec(OptionArity.SINGLE_VALUE),
        "--cookies" to OptionSpec(OptionArity.SINGLE_VALUE),
        "--proxy" to OptionSpec(OptionArity.SINGLE_VALUE),
    )

    private val explicitPlaylistOptionNames = setOf(
        "--yes-playlist",
        "--no-playlist",
        "-I",
        "--playlist-items",
        "--playlist-start",
        "--playlist-end",
    )

    fun containsUnsafeTemplateHeader(argument: String): Boolean {
        val headerName = argument.substringBefore(':').trim()
        val hasColon = ':' in argument
        val headerValue = argument.substringAfter(':', "")
        return !hasColon ||
            headerName.isBlank() ||
            headerValue.isBlank() ||
            headerName.lowercase(Locale.ROOT) !in safeCustomHeaderNames
    }

    fun isHeaderOption(option: String): Boolean =
        option == "--add-header" || option == "--add-headers"

    internal fun shouldForceNoPlaylist(options: DownloadRequest): Boolean {
        if (options.isPlaylist) return false
        return options.commandTemplateArguments.none { arg ->
            arg.substringBefore('=') in explicitPlaylistOptionNames
        }
    }

    /**
     * Filters per-job [DownloadRequest.customArguments] through the strict canonical allowlist
     * excluding template-only mode overrides (`-f`, `--extract-audio`, `-o`, `--paths`, etc.).
     */
    fun filterCustomArguments(
        arguments: List<String>,
        maxTokens: Int = MAX_ARGUMENTS,
    ): List<String> {
        val result = ArrayList<String>(arguments.size)
        var index = 0
        while (index < arguments.size && result.size < maxTokens) {
            val argument = arguments[index]
            if (argument.isEmpty() || argument.length > MAX_VALUE_CHARS || hasControlChars(argument)) {
                index++
                continue
            }
            if (!argument.startsWith('-')) {
                index++
                continue
            }
            val hasEquals = '=' in argument
            val optName = if (hasEquals) argument.substringBefore('=') else argument
            val spec = customArgumentAllowedOptions[optName]
            if (spec == null) {
                // Skip the disallowed flag and a following non-option value so unrecognized
                // flags cannot smuggle their value through as an extra positional token.
                val next = arguments.getOrNull(index + 1)
                index += if (!hasEquals && next != null && !next.startsWith('-')) 2 else 1
                continue
            }
            if (hasEquals) {
                if (!optName.startsWith("--") || spec.arity != OptionArity.SINGLE_VALUE) {
                    index++
                    continue
                }
                val optValue = argument.substringAfter('=')
                if (optValue.isEmpty() || optValue.startsWith('-') || hasControlChars(optValue)) {
                    index++
                    continue
                }
                if (spec.validator?.invoke(optValue) == null) {
                    result += argument
                }
                index++
            } else if (spec.arity == OptionArity.FLAG) {
                result += argument
                index++
            } else {
                val next = arguments.getOrNull(index + 1)
                if (next != null &&
                    next.isNotEmpty() &&
                    next.length <= MAX_VALUE_CHARS &&
                    !next.startsWith('-') &&
                    !hasControlChars(next) &&
                    result.size + 2 <= maxTokens &&
                    spec.validator?.invoke(next) == null
                ) {
                    result += argument
                    result += next
                    index += 2
                } else {
                    index += if (next != null && !next.startsWith('-')) 2 else 1
                }
            }
        }
        return result
    }

    fun validateTemplate(name: String, arguments: List<String>): String? {
        if (name.trim().isEmpty()) return "Give this template a name."
        if (name.length > 80) return "Template names must be 80 characters or fewer."
        if (arguments.isEmpty()) return "Add at least one yt-dlp option."
        if (arguments.size > MAX_ARGUMENTS) return "Templates can contain at most $MAX_ARGUMENTS arguments."
        if (arguments.sumOf(String::length) > MAX_TEMPLATE_CHARS) return "Template text is too long."

        var expectsValueFor: String? = null
        var expectedSpec: OptionSpec? = null
        for (argument in arguments) {
            if (argument.isEmpty()) return "Template arguments cannot be empty."
            if (hasControlChars(argument)) {
                return "Template arguments cannot contain control characters."
            }
            if (expectsValueFor != null && expectedSpec != null) {
                if (argument.startsWith('-')) return "Option values cannot begin with another option."
                if (argument.length > MAX_VALUE_CHARS) return "Option values must be $MAX_VALUE_CHARS characters or fewer."
                expectedSpec.validator?.invoke(argument)?.let { return it }
                expectsValueFor = null
                expectedSpec = null
                continue
            }
            if (!argument.startsWith('-')) {
                return "Templates may contain yt-dlp options and their values, but no extra positional URLs or arguments."
            }
            val hasEquals = '=' in argument
            val optName = if (hasEquals) argument.substringBefore('=') else argument
            val spec = templateAllowedOptions[optName]
                ?: return "Option is not in VRKA's allowlist (exact canonical flags only, no abbreviations): $optName"
            if (hasEquals) {
                if (!optName.startsWith("--")) {
                    return "Use a separated short option ($optName value) instead of '$argument'."
                }
                if (spec.arity != OptionArity.SINGLE_VALUE) {
                    return "Flag option $optName cannot take an inline value."
                }
                val optValue = argument.substringAfter('=')
                if (optValue.isEmpty()) return "Option $optName is missing its value."
                if (optValue.startsWith('-')) return "Option values cannot begin with another option."
                if (optValue.length > MAX_VALUE_CHARS) return "Option values must be $MAX_VALUE_CHARS characters or fewer."
                spec.validator?.invoke(optValue)?.let { return it }
            } else if (spec.arity == OptionArity.SINGLE_VALUE) {
                expectsValueFor = optName
                expectedSpec = spec
            }
        }
        if (expectsValueFor != null) return "The final template option is missing its value."
        return null
    }

    /**
     * Re-validates a fully assembled `yt-dlp` argv vector right before execution.
     * Ensures every flag belongs strictly to VRKA's canonical allowlist + internal VRKA flags,
     * required hardening flags are present, URLs sit isolated at the tail, and `-o` is confined
     * inside [expectedStagingDirectory].
     */
    fun validateAssembledCommand(
        argv: List<String>,
        expectedUrls: List<String>,
        expectedStagingDirectory: File? = null,
        requireNoUpdate: Boolean = true,
        requireIgnoreConfig: Boolean = true,
        requireNoPlaylist: Boolean = false,
        requireOutputLast: Boolean = false,
        trustedSessionHeaders: Set<String> = emptySet(),
        expectedCookieJarDirectory: File? = null,
        allowedProxyUrl: String? = null,
    ): String? {
        if (expectedUrls.isEmpty() || !expectedUrls.all(::isHttpUrl)) {
            return "Download command is missing a valid http or https target URL."
        }
        if (argv.size < expectedUrls.size) {
            return "Assembled yt-dlp command is missing target URLs."
        }
        val urlStartIndex = argv.size - expectedUrls.size
        if (argv.subList(urlStartIndex, argv.size) != expectedUrls) {
            return "Target URLs must remain isolated at the end of yt-dlp argv."
        }
        val optionArgs = argv.subList(0, urlStartIndex)
        val combinedAllowed = templateAllowedOptions + vrkaInternalOptions
        var index = 0
        var seenIgnoreConfig = false
        var seenNoUpdate = false
        var seenNoPlaylist = false
        var seenOutputCount = 0
        var lastOutputValue: String? = null
        var lastOptionIndex = -1

        while (index < optionArgs.size) {
            val argument = optionArgs[index]
            if (argument.isEmpty() || hasControlChars(argument)) {
                return "Assembled yt-dlp command contains an invalid empty or control argument."
            }
            if (!argument.startsWith('-')) {
                return "Assembled yt-dlp command contains unexpected positional argument: $argument"
            }
            val hasEquals = '=' in argument
            val optName = if (hasEquals) argument.substringBefore('=') else argument
            val spec = combinedAllowed[optName]
                ?: return "Assembled yt-dlp command contains unapproved option: $optName"
            lastOptionIndex = index
            when (optName) {
                "--ignore-config" -> seenIgnoreConfig = true
                "--no-update" -> seenNoUpdate = true
                "--no-playlist" -> seenNoPlaylist = true
            }
            if (hasEquals) {
                if (!optName.startsWith("--") || spec.arity != OptionArity.SINGLE_VALUE) {
                    return "Invalid inline option form in assembled command: $argument"
                }
                val optValue = argument.substringAfter('=')
                if (optValue.isEmpty() || optValue.startsWith('-') || hasControlChars(optValue)) {
                    return "Invalid inline option value for $optName."
                }
                if (isHeaderOption(optName)) {
                    val headerName = optValue.substringBefore(':').trim()
                    if (HeaderValidation.isSensitiveHeader(headerName)) {
                        return "Credential headers cannot be passed globally via $optName."
                    }
                }
                if (optName == "--cookies") {
                    val cookieRoot = expectedCookieJarDirectory ?: expectedStagingDirectory
                    if (cookieRoot == null || !PathGuards.isInsideDirectory(cookieRoot, File(optValue))) {
                        return "Cookie jar path escapes confined directory."
                    }
                } else if (optName == "--proxy") {
                    if (allowedProxyUrl == null || optValue != allowedProxyUrl) {
                        return "Proxy option does not match VRKA's local egress proxy."
                    }
                } else if (optName in templateAllowedOptions &&
                    !(isHeaderOption(optName) && optValue in trustedSessionHeaders)
                ) {
                    spec.validator?.invoke(optValue)?.let { return it }
                }
                index++
            } else if (spec.arity == OptionArity.FLAG) {
                index++
            } else {
                val value = optionArgs.getOrNull(index + 1)
                    ?: return "Assembled yt-dlp command is missing value for $optName."
                if (value.isEmpty() || value.startsWith('-') || hasControlChars(value)) {
                    return "Invalid option value for $optName in assembled command."
                }
                if (isHeaderOption(optName)) {
                    val headerName = value.substringBefore(':').trim()
                    if (HeaderValidation.isSensitiveHeader(headerName)) {
                        return "Credential headers cannot be passed globally via $optName."
                    }
                }
                if (optName == "-o") {
                    seenOutputCount++
                    lastOutputValue = value
                } else if (optName == "--load-info-json") {
                    val infoPath = runCatching { File(value).canonicalFile.toPath() }.getOrNull()
                        ?: return "Internal info JSON path is invalid."
                    if (expectedStagingDirectory != null &&
                        !infoPath.startsWith(expectedStagingDirectory.canonicalFile.toPath())
                    ) {
                        return "Internal info JSON path escapes staging directory."
                    }
                } else if (optName == "--cookies") {
                    val cookieRoot = expectedCookieJarDirectory ?: expectedStagingDirectory
                    if (cookieRoot == null || !PathGuards.isInsideDirectory(cookieRoot, File(value))) {
                        return "Cookie jar path escapes confined directory."
                    }
                } else if (optName == "--proxy") {
                    if (allowedProxyUrl == null || value != allowedProxyUrl) {
                        return "Proxy option does not match VRKA's local egress proxy."
                    }
                } else if (optName in templateAllowedOptions &&
                    !(isHeaderOption(optName) && value in trustedSessionHeaders)
                ) {
                    spec.validator?.invoke(value)?.let { return it }
                }
                index += 2
            }
        }

        if (requireIgnoreConfig && !seenIgnoreConfig) {
            return "Assembled yt-dlp command must include --ignore-config."
        }
        if (requireNoUpdate && !seenNoUpdate) {
            return "Assembled yt-dlp command must include --no-update."
        }
        if (requireNoPlaylist && !seenNoPlaylist) {
            return "Assembled yt-dlp command must include --no-playlist."
        }
        if (expectedStagingDirectory != null) {
            if (seenOutputCount != 1 || lastOutputValue == null) {
                return "Assembled yt-dlp command must specify exactly one VRKA staging -o template."
            }
            val expectedStagingRoot = expectedStagingDirectory.canonicalFile.toPath()
            val outFile = File(lastOutputValue)
            val parentDir = outFile.parentFile
                ?: return "Staging output template escapes staging directory."
            val parentPath = parentDir.canonicalFile.toPath()
            val leafName = outFile.name
            if (!parentPath.startsWith(expectedStagingRoot) ||
                leafName.isEmpty() ||
                leafName == "." ||
                leafName == ".." ||
                '/' in leafName ||
                '\\' in leafName
            ) {
                return "Staging output template escapes staging directory."
            }
            if (requireOutputLast && lastOptionIndex != optionArgs.size - 2) {
                return "Staging -o output option must appear last before the target URL."
            }
        }
        return null
    }

    private fun hasControlChars(value: String): Boolean =
        value.any { it == '\u0000' || it == '\r' || it == '\n' }

    /** Parses a human-edited argument line. This handles quoting only; it never invokes a shell. */
    fun parseArgumentLine(text: String): List<String> {
        require(text.length <= MAX_TEMPLATE_CHARS) { "Template text is too long." }
        val result = mutableListOf<String>()
        val token = StringBuilder()
        var quote: Char? = null
        var escaping = false
        var tokenStarted = false

        for (char in text) {
            if (escaping) {
                token.append(char)
                tokenStarted = true
                escaping = false
                continue
            }
            when {
                char == '\\' && quote != '\'' -> {
                    escaping = true
                    tokenStarted = true
                }
                quote != null && char == quote -> quote = null
                quote == null && (char == '\'' || char == '"') -> {
                    quote = char
                    tokenStarted = true
                }
                quote == null && char.isWhitespace() -> {
                    if (tokenStarted) {
                        result += token.toString()
                        token.setLength(0)
                        tokenStarted = false
                    }
                }
                else -> {
                    token.append(char)
                    tokenStarted = true
                }
            }
            require(result.size <= MAX_ARGUMENTS) { "Templates can contain at most $MAX_ARGUMENTS arguments." }
        }
        require(!escaping) { "Template ends with an incomplete escape." }
        require(quote == null) { "Template contains an unmatched quote." }
        if (tokenStarted) result += token.toString()
        require(result.size <= MAX_ARGUMENTS) { "Templates can contain at most $MAX_ARGUMENTS arguments." }
        return result
    }

    fun isHttpUrl(value: String): Boolean {
        if (value.isBlank() || value.length > 16_384 || value.any { it.isWhitespace() || it.isISOControl() }) return false
        return runCatching {
            val uri = URI(value)
            uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
                !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port in 1..65535)
        }.getOrDefault(false)
    }

    fun starterTemplate(): YtDlpCommandTemplate = YtDlpCommandTemplate(
        id = "vrka-safe-starter",
        name = "Safe starter",
        arguments = listOf("--no-playlist"),
    )

    fun deleteTemplate(
        templates: List<YtDlpCommandTemplate>,
        selectedTemplateId: String,
        deleteTemplateId: String,
    ): TemplateDeletionResult {
        val updated = templates.filterNot { it.id == deleteTemplateId }
            .ifEmpty { listOf(starterTemplate()) }
        val selected = if (selectedTemplateId == deleteTemplateId) updated.first().id else selectedTemplateId
        return TemplateDeletionResult(updated, selected)
    }
}
