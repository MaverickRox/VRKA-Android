package com.mvrk.vrka

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

enum class SizeEstimateKind {
    EXACT,
    APPROXIMATE,
    UNAVAILABLE,
}

@Immutable
data class SizeEstimate(
    val kind: SizeEstimateKind,
    val bytes: Long? = null,
    val title: String = "",
    val detail: String = "",
    /** Local, non-UI explanation of how the estimate was produced or why it failed. */
    val diagnostic: String = "",
    /** Streams the estimate resolved to, so the same selection is auditable. */
    val videoFormatId: String? = null,
    val audioFormatId: String? = null,
) {
    val isAvailable: Boolean
        get() = bytes != null && bytes > 0

    companion object {
        fun unavailable(detail: String = "", diagnostic: String = ""): SizeEstimate =
            SizeEstimate(SizeEstimateKind.UNAVAILABLE, detail = detail, diagnostic = diagnostic)
    }
}

/**
 * Monotonic token source used to reject metadata responses that belong to an older
 * selection. Call [begin] before every preflight and [accepts] before applying a result.
 */
class SizeEstimateGate {
    private var generation = 0

    @Synchronized
    fun begin(): Int = ++generation

    @Synchronized
    fun invalidate() {
        generation++
    }

    @Synchronized
    fun accepts(token: Int): Boolean = token == generation
}

/** One selectable video height with the locally calculated size for that selection. */
@Immutable
data class FormatSizeOption(
    val height: Int,
    val fps: Double? = null,
    val bytes: Long? = null,
)

/**
 * Canonical result of resolving a request against one metadata document: the exact format
 * IDs yt-dlp will fetch, plus the size calculated from those same streams. The share card,
 * the home screen and the size chips all resolve through this path, so a label can never be
 * used as a format ID and two screens can never disagree about which streams were selected.
 */
@Immutable
data class FormatPlan(
    val videoFormatId: String? = null,
    val audioFormatId: String? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val bytes: Long? = null,
    val kind: SizeEstimateKind = SizeEstimateKind.UNAVAILABLE,
) {
    val formatIds: List<String>
        get() = listOfNotNull(videoFormatId, audioFormatId)
}

/**
 * User-facing view of a single metadata document: title, available video heights with local
 * size estimates, and the subtitle languages the source offers. It is derived from the same
 * cached document used by [SizeEstimateCalculator], so the format selector, subtitle summary
 * and share card never trigger separate yt-dlp extractions.
 *
 * Sizes here are always labelled approximate by the UI because they are re-selected locally
 * from the format table rather than reported for a chosen `requested_formats` pair.
 */
@Immutable
data class MetadataSnapshot(
    val title: String = "",
    val durationSeconds: Double? = null,
    val videoOptions: List<FormatSizeOption> = emptyList(),
    /** Local re-selection of the "Best available" option, independent of the current chip. */
    val bestOption: FormatSizeOption? = null,
    val subtitleLanguages: List<String> = emptyList(),
    val automaticCaptionLanguages: List<String> = emptyList(),
    val isPlaylist: Boolean = false,
) {
    val hasSubtitles: Boolean
        get() = subtitleLanguages.isNotEmpty() || automaticCaptionLanguages.isNotEmpty()

    fun sizeFor(height: Int?): FormatSizeOption? =
        height?.let { selected -> videoOptions.firstOrNull { it.height == selected } }
}

/**
 * Turns a yt-dlp `--dump-single-json` payload into a final-output size estimate.
 *
 * The estimate mirrors the options the transfer will use: the same format selector
 * determines `requested_formats`, so merged video+audio components are summed. When a
 * component omits `filesize`/`filesize_approx`, the matching entry from `formats` is
 * consulted, and a bitrate+duration approximation is used as the last resort. Values that
 * are not exact are always reported as approximate.
 */
object SizeEstimateCalculator {
    private const val MAX_TITLE_LENGTH = 200
    private const val DEFAULT_SAMPLE_RATE = 48_000
    private const val DEFAULT_CHANNELS = 2

    /**
     * @param recalculateSelection when the document was produced for a different quality or
     * format, `requested_formats` describes the old selection. In that case the streams are
     * re-selected locally from the cached `formats` table so no second extraction is needed.
     * Those results are always approximate because the local ranking mirrors, but cannot
     * guarantee, yt-dlp's own sort order.
     */
    fun fromMetadataJson(
        jsonText: String,
        request: DownloadRequest,
        recalculateSelection: Boolean = false,
    ): SizeEstimate {
        val root = parseRoot(jsonText)
            ?: return SizeEstimate.unavailable(
                detail = "parse",
                diagnostic = "stdout did not contain a complete JSON object (${jsonText.length} chars)",
            )
        val title = root.optString("title").trim().take(MAX_TITLE_LENGTH)
        val entries = root.optJSONArray("entries")
        return if (root.optString("_type") == "playlist" || entries != null) {
            playlist(entries, request, title, recalculateSelection)
        } else {
            single(root, request, title, recalculateSelection)
        }
    }

    /**
     * Expands playlist entries bounded by [maxItems], preserving repeated video IDs with
     * distinct indices and unique item IDs.
     */
    fun expandPlaylistFromMetadataJson(
        jsonText: String,
        baseRequest: DownloadRequest,
        maxItems: Int = 25,
    ): List<PlaylistItem>? {
        val root = parseRoot(jsonText) ?: return null
        val entries = root.optJSONArray("entries") ?: return null
        if (entries.length() == 0) return emptyList()

        val start = (baseRequest.playlistStart ?: 1).coerceAtLeast(1) - 1
        val end = baseRequest.playlistEnd?.coerceAtMost(entries.length()) ?: entries.length()
        if (start >= end) return emptyList()
        val slice = (start until end).take(maxItems)
        val total = slice.count()
        val playlistTitle = root.optString("title").trim()
            .ifBlank { root.optString("playlist_title").trim() }
            .take(MAX_TITLE_LENGTH)
            .takeUnless { it.equals("playlist", ignoreCase = true) }
            .orEmpty()

        return slice.mapIndexed { idx, entryIndex ->
            val entry = entries.optJSONObject(entryIndex)
            val id = entry?.optString("id").orEmpty()
            val entryUrl = entry?.optString("webpage_url")?.takeIf(String::isNotBlank)
                ?: entry?.optString("url")?.takeIf(String::isNotBlank)
            val url = when {
                entryUrl != null && (entryUrl.startsWith("http://") || entryUrl.startsWith("https://")) -> entryUrl
                id.isNotBlank() -> "https://www.youtube.com/watch?v=$id"
                entryUrl != null -> entryUrl
                else -> baseRequest.url
            }
            val title = entry?.optString("title")?.trim()?.take(MAX_TITLE_LENGTH)?.takeIf(String::isNotBlank)
                ?: "Item ${idx + 1}"
            val estimate = entry?.let { single(it, baseRequest, title, recalculateSelection = true) }
            PlaylistItem(
                url = url,
                title = title,
                playlistItemIndex = idx + 1,
                playlistItemCount = total,
                playlistItemId = UUID.randomUUID().toString(),
                estimate = estimate,
                playlistTitle = playlistTitle,
            )
        }
    }

    /**
     * Resolves the exact streams a request will fetch and the size of those streams. Both the
     * share card and the home screen call this for their estimate, so the same URL, document
     * and option always produce the same format IDs and the same byte total.
     */
    fun planFromMetadataJson(jsonText: String, request: DownloadRequest): FormatPlan? {
        val root = parseRoot(jsonText) ?: return null
        if (root.optString("_type") == "playlist" || root.optJSONArray("entries") != null) return null
        val streams = if (request.mode == MediaMode.AUDIO) {
            listOfNotNull(selectLocalAudio(root, request))
        } else {
            selectLocalVideo(root, request) ?: return null
        }
        if (streams.isEmpty()) return null
        val estimate = single(root, request, root.optString("title"), recalculateSelection = true)
        val first = streams.firstOrNull()
        val audioOnly = request.mode == MediaMode.AUDIO
        return FormatPlan(
            videoFormatId = first?.optString("format_id")?.takeIf(String::isNotBlank)?.takeUnless { audioOnly },
            audioFormatId = when {
                audioOnly -> first?.optString("format_id")?.takeIf(String::isNotBlank)
                streams.size > 1 -> streams.getOrNull(1)?.optString("format_id")?.takeIf(String::isNotBlank)
                else -> null
            },
            height = first?.optInt("height", 0)?.takeIf { it > 0 && !audioOnly },
            fps = first?.optDouble("fps", Double.NaN)?.takeIf { it.isFinite() && it > 0 && !audioOnly },
            bytes = estimate.bytes.takeIf { estimate.isAvailable },
            kind = estimate.kind,
        )
    }

    /**
     * Builds the shared UI metadata view from the same document that answers size questions.
     * Returns null only when the payload is not a JSON object at all.
     */
    fun snapshotFromMetadataJson(jsonText: String, request: DownloadRequest): MetadataSnapshot? {
        val root = parseRoot(jsonText) ?: return null
        val title = root.optString("title").trim().take(MAX_TITLE_LENGTH)
            .ifBlank { root.optString("fulltitle").trim().take(MAX_TITLE_LENGTH) }
        val subtitles = subtitleLanguages(root, "subtitles")
        val automaticCaptions = subtitleLanguages(root, "automatic_captions")
        val entries = root.optJSONArray("entries")
        if (root.optString("_type") == "playlist" || entries != null) {
            return MetadataSnapshot(
                title = title,
                subtitleLanguages = subtitles,
                automaticCaptionLanguages = automaticCaptions,
                isPlaylist = true,
            )
        }
        val duration = root.optDouble("duration", Double.NaN)
            .takeIf { it.isFinite() && it > 0 }
        val options = videoSizeOptions(root, request, duration)
        return MetadataSnapshot(
            title = title,
            durationSeconds = duration,
            videoOptions = options,
            bestOption = bestVideoOption(root, request, duration) ?: options.firstOrNull(),
            subtitleLanguages = subtitles,
            automaticCaptionLanguages = automaticCaptions,
        )
    }

    /**
     * Bounded description of a metadata response for local diagnostics. It records the shape
     * of the payload (format count, heights, selected ids, subtitle languages) instead of the
     * full document, which can be ~100 KB and is never persisted.
     */
    fun summarizeMetadataJson(jsonText: String, maxChars: Int = 700): String {
        val root = parseRoot(jsonText) ?: return "invalid-json (${jsonText.length} chars)"
        val parts = mutableListOf<String>()
        root.optString("title").trim().take(80).takeIf(String::isNotBlank)?.let { parts += "title=$it" }
        root.optDouble("duration", Double.NaN).takeIf { it.isFinite() && it > 0 }?.let {
            parts += "duration=" + String.format(Locale.US, "%.1f", it) + "s"
        }
        val entries = root.optJSONArray("entries")
        if (root.optString("_type") == "playlist" || entries != null) {
            parts += "playlistEntries=${entries?.length() ?: 0}"
        } else {
            val formats = allFormats(root)
            parts += "formats=${formats.size}"
            val heights = formats
                .mapNotNull { format -> format.optInt("height", 0).takeIf { height -> height > 0 } }
                .distinct()
                .sortedDescending()
            if (heights.isNotEmpty()) parts += "heights=${heights.joinToString(",")}"
            requestedFormats(root)?.let { requested ->
                val ids = (0 until requested.length()).mapNotNull { index ->
                    requested.optJSONObject(index)?.optString("format_id")?.takeIf(String::isNotBlank)
                }
                if (ids.isNotEmpty()) parts += "requested=${ids.joinToString(",")}"
            }
            parts += "video=${formats.count { it.isVideoOnly() }} " +
                "audio=${formats.count { it.isAudioOnly() }} " +
                "muxed=${formats.count { it.isProgressive() }}"
        }
        subtitleLanguages(root, "subtitles").takeIf(List<String>::isNotEmpty)
            ?.let { parts += "subtitles=${it.joinToString(",")}" }
        subtitleLanguages(root, "automatic_captions").takeIf(List<String>::isNotEmpty)
            ?.let { parts += "autoCaptions=${it.joinToString(",")}" }
        return parts.joinToString("; ").take(maxChars)
    }

    private fun subtitleLanguages(json: JSONObject, key: String): List<String> =
        json.optJSONObject(key)?.let { table ->
            val names = mutableListOf<String>()
            val iterator = table.keys()
            while (iterator.hasNext()) {
                val code = iterator.next()
                // Live chat is not a downloadable subtitle track.
                if (code.isNotBlank() && code != "live_chat") names += code
            }
            names.distinct().sorted()
        } ?: emptyList()

    /**
     * The size of one selectable height is its best video stream plus the best audio stream,
     * or the progressive stream alone. Merged pairs are summed once; no stream is counted
     * twice and missing components simply leave that height without a size.
     */
    private fun videoSizeOptions(
        json: JSONObject,
        request: DownloadRequest,
        duration: Double?,
    ): List<FormatSizeOption> {
        val formats = allFormats(json)
        val formatsById = indexFormats(json)
        val videoOnly = formats.filter { it.isVideoOnly() }
        val progressive = formats.filter { it.isProgressive() }
        val heights = (videoOnly + progressive)
            .mapNotNull { format -> format.optInt("height", 0).takeIf { it > 0 } }
            .distinct()
            .sortedDescending()
        if (heights.isEmpty()) return emptyList()
        val audio = requestedAudioStream(json, formatsById)
            ?: bestAudioStream(formats.filter { it.isAudioOnly() })
        val effectiveDuration = effectiveDuration(request, duration)
        return heights.mapNotNull { height ->
            // A dedicated video stream is preferred; a progressive stream is the fallback
            // for heights that only exist as a single muxed format.
            val dedicated = videoOnly.filter { it.optInt("height", 0) == height }
            val atHeight = dedicated.ifEmpty {
                progressive.filter { it.optInt("height", 0) == height }
            }
            // Use the same resolved preference as the canonical plan. When the preflight
            // revealed which codec yt-dlp selected, keep that codec preference at every
            // height instead of inventing a new ranking from bitrate alone.
            val preferred = preferredVideoCandidates(atHeight, json, formatsById)
            val fpsCandidates = if (request.prefer60Fps) {
                preferred.filter { it.optDouble("fps", 0.0) >= 60.0 }
            } else {
                emptyList()
            }
            val video = (fpsCandidates.ifEmpty { preferred }).maxWithOrNull(videoPreference)
                ?: return@mapNotNull null
            val videoSize = resolveSize(video, formatsById, duration) ?: return@mapNotNull null
            val audioSize = if (video.isProgressive()) {
                null
            } else {
                audio?.let { resolveSize(it, formatsById, duration) } ?: return@mapNotNull null
            }
            var total = safeAdd(videoSize.bytes, audioSize?.bytes ?: 0L) ?: return@mapNotNull null
            if (isTrimmed(request)) {
                total = scaleForTrim(total, duration, effectiveDuration) ?: return@mapNotNull null
            }
            FormatSizeOption(
                height = height,
                fps = video.optDouble("fps", Double.NaN).takeIf { it.isFinite() && it > 0 },
                bytes = total.takeIf { it > 0 },
            )
        }
    }

    /**
     * Size of the locally resolved "Best available" pick. The chip view must not borrow the
     * estimate of whichever resolution happens to be selected, so this is resolved from the
     * complete format table with a dedicated Best request.
     */
    private fun bestVideoOption(
        json: JSONObject,
        request: DownloadRequest,
        duration: Double?,
    ): FormatSizeOption? {
        if (request.mode == MediaMode.AUDIO) return null
        val streams = selectLocalVideo(json, request.copy(quality = VideoQuality.BEST))
            ?: return null
        val formats = indexFormats(json)
        val authoritativeAudio = requestedAudioStream(json, formats)
        val effectiveStreams = if (streams.size > 1 && authoritativeAudio != null) {
            listOf(streams.first(), authoritativeAudio)
        } else {
            streams
        }
        var total = 0L
        for (stream in effectiveStreams) {
            val resolved = resolveSize(stream, formats, duration) ?: return null
            total = safeAdd(total, resolved.bytes) ?: return null
        }
        val effectiveDuration = effectiveDuration(request, duration)
        if (isTrimmed(request)) {
            total = scaleForTrim(total, duration, effectiveDuration) ?: return null
        }
        val video = effectiveStreams.firstOrNull() ?: return null
        return FormatSizeOption(
            height = video.optInt("height", 0).takeIf { it > 0 } ?: 0,
            fps = video.optDouble("fps", Double.NaN).takeIf { it.isFinite() && it > 0 },
            bytes = total.takeIf { it > 0 },
        )
    }

    private fun requestedVideoStream(
        json: JSONObject,
        formats: Map<String, JSONObject>,
    ): JSONObject? {
        val requested = requestedFormats(json) ?: return null
        for (index in 0 until requested.length()) {
            val entry = requested.optJSONObject(index) ?: continue
            val id = entry.optString("format_id").takeIf(String::isNotBlank) ?: continue
            val format = formats[id] ?: continue
            if (format.isVideoOnly() || format.isProgressive()) return format
        }
        return null
    }

    /**
     * When yt-dlp revealed its video codec in `requested_formats`, restrict the chip
     * candidates to that codec family if the height offers it. This keeps a VP9 choice from
     * being replaced by a locally-preferred AV1 (or vice versa) at other heights.
     */
    private fun preferredVideoCandidates(
        candidates: List<JSONObject>,
        json: JSONObject,
        formats: Map<String, JSONObject>,
    ): List<JSONObject> {
        val authoritative = requestedVideoStream(json, formats) ?: return candidates
        val family = authoritative.vcodec().substringBefore('.')
        if (family == "none" || family.isBlank()) return candidates
        val matching = candidates.filter { it.vcodec().substringBefore('.') == family }
        return matching.ifEmpty { candidates }
    }

    /**
     * The audio stream yt-dlp actually selected for this preflight, when the document has
     * one. Resolution chips should use the same audio rendition as the transfer rather than
     * a second local ranking that can prefer a different codec or bitrate.
     */
    private fun requestedAudioStream(
        json: JSONObject,
        formats: Map<String, JSONObject>,
    ): JSONObject? {
        val requested = requestedFormats(json) ?: return null
        for (index in 0 until requested.length()) {
            val entry = requested.optJSONObject(index) ?: continue
            val id = entry.optString("format_id").takeIf(String::isNotBlank) ?: continue
            val format = formats[id] ?: continue
            if (format.isAudioOnly()) return format
        }
        return null
    }

    /**
     * yt-dlp normally emits a single JSON object, but shells, wrappers, or update notices may
     * add leading/trailing lines. Accept the outermost object so a notice never turns a valid
     * payload into "Size unavailable".
     */
    internal fun parseRoot(jsonText: String): JSONObject? {
        val text = jsonText.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return null
        runCatching { JSONObject(text) }.getOrNull()?.let { return it }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val candidate = text.substring(start, end + 1)
        if (candidate.length <= 1) return null
        return runCatching { JSONObject(candidate) }.getOrNull()
    }

    private fun playlist(
        entries: JSONArray?,
        request: DownloadRequest,
        title: String,
        recalculateSelection: Boolean,
    ): SizeEstimate {
        if (entries == null || entries.length() == 0) {
            return SizeEstimate.unavailable("playlist-empty").copy(title = title)
        }
        var total = 0L
        var exact = true
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index)
                ?: return SizeEstimate.unavailable("playlist-entry").copy(title = title)
            val item = single(entry, request, "", recalculateSelection)
            val bytes = item.bytes
            if (!item.isAvailable || bytes == null) {
                return SizeEstimate.unavailable(
                    detail = "playlist-entry",
                    diagnostic = "entry $index: ${item.detail.ifBlank { "size-missing" }}",
                ).copy(title = title)
            }
            total += bytes
            if (total < 0L) {
                return SizeEstimate.unavailable("overflow").copy(title = title)
            }
            if (item.kind != SizeEstimateKind.EXACT) exact = false
        }
        if (total <= 0) return SizeEstimate.unavailable("playlist-empty").copy(title = title)
        return SizeEstimate(
            kind = if (exact) SizeEstimateKind.EXACT else SizeEstimateKind.APPROXIMATE,
            bytes = total,
            title = title,
            detail = "playlist",
        )
    }

    private fun single(
        json: JSONObject,
        request: DownloadRequest,
        title: String,
        recalculateSelection: Boolean,
    ): SizeEstimate {
        val duration = json.optDouble("duration", Double.NaN)
            .takeIf { it.isFinite() && it > 0 }
        val effectiveDuration = effectiveDuration(request, duration)
        return if (request.mode == MediaMode.AUDIO) {
            audio(json, request, duration, effectiveDuration, title, recalculateSelection)
        } else {
            video(json, request, duration, effectiveDuration, title, recalculateSelection)
        }
    }

    private fun video(
        json: JSONObject,
        request: DownloadRequest,
        rawDuration: Double?,
        effectiveDuration: Double?,
        title: String,
        recalculateSelection: Boolean,
    ): SizeEstimate {
        if (recalculateSelection) {
            return locallySelectedVideo(json, request, rawDuration, effectiveDuration, title)
        }
        val formats = indexFormats(json)
        val requested = requestedFormats(json)
        var total = 0L
        var exact = true
        var merged = false
        val missing = mutableListOf<String>()
        val selectedIds = mutableListOf<String>()
        if (requested != null && requested.length() > 0) {
            merged = requested.length() > 1
            for (index in 0 until requested.length()) {
                val format = requested.optJSONObject(index)
                    ?: return SizeEstimate.unavailable("format-missing").copy(title = title)
                val resolved = resolveSize(format, formats, rawDuration)
                if (resolved == null) {
                    missing += format.optString("format_id").ifBlank { "stream-$index" }
                    continue
                }
                format.optString("format_id").takeIf(String::isNotBlank)?.let(selectedIds::add)
                total = safeAdd(total, resolved.bytes)
                    ?: return SizeEstimate.unavailable("overflow").copy(title = title)
                if (!resolved.exact) exact = false
            }
        } else {
            val resolved = resolveSize(json, formats, rawDuration)
            if (resolved != null) {
                total = resolved.bytes
                exact = resolved.exact
                json.optString("format_id").takeIf(String::isNotBlank)?.let(selectedIds::add)
            } else if (formats.isNotEmpty()) {
                // Some extractors (notably playlist entries) omit requested_formats even
                // when a selector was supplied. Re-select locally from the full table so
                // the entry still gets an honest approximate size instead of unavailable.
                return locallySelectedVideo(json, request, rawDuration, effectiveDuration, title)
            } else {
                return unavailableMissing(title, listOf("selected"))
            }
        }
        if (missing.isNotEmpty() || total <= 0) {
            return unavailableMissing(title, missing.ifEmpty { listOf("selected") })
        }
        val selectedVideoId = if (request.mode == MediaMode.AUDIO) null else selectedIds.getOrNull(0)
        val selectedAudioId = if (request.mode == MediaMode.AUDIO) {
            selectedIds.getOrNull(0)
        } else {
            selectedIds.getOrNull(1)
        }

        // A merged container is never byte-identical to the sum of its source streams, and
        // any post-processing (re-encoding, metadata, embedded subtitles, sponsor cuts)
        // changes the produced file. Only an untouched single stream can be called exact.
        val isExact = exact && !merged && !hasVideoPostProcessing(request)
        val detail = when {
            isTrimmed(request) -> "trim"
            merged -> "merged"
            request.h264CompatibilityMode -> "h264"
            hasVideoPostProcessing(request) -> "postprocessed"
            exact -> ""
            else -> "approx"
        }
        if (isTrimmed(request)) {
            val scaled = scaleForTrim(total, rawDuration, effectiveDuration)
                ?: return SizeEstimate.unavailable("trim-unknown").copy(title = title)
            return SizeEstimate(
                SizeEstimateKind.APPROXIMATE,
                scaled,
                title,
                "trim",
                videoFormatId = selectedVideoId,
                audioFormatId = selectedAudioId,
            )
        }
        return SizeEstimate(
            kind = if (isExact) SizeEstimateKind.EXACT else SizeEstimateKind.APPROXIMATE,
            bytes = total,
            title = title,
            detail = detail,
            videoFormatId = selectedVideoId,
            audioFormatId = selectedAudioId,
        )
    }

    /**
     * Re-selects video streams from the cached format table using the same tier order as
     * [DownloadRequestFactory.buildVideoFormat]. The ranking mirrors yt-dlp's format sort
     * (resolution, then frame rate, then HDR, then codec, then bitrate) where the document
     * exposes those fields, so "Best available" follows yt-dlp's policy instead of assuming
     * the numerically highest resolution.
     */
    private fun locallySelectedVideo(
        json: JSONObject,
        request: DownloadRequest,
        rawDuration: Double?,
        effectiveDuration: Double?,
        title: String,
    ): SizeEstimate {
        val streams = selectLocalVideo(json, request)
            ?: return SizeEstimate.unavailable(
                detail = "selection-unavailable",
                diagnostic = "cached metadata has no usable format table for local selection",
            ).copy(title = title)
        val formats = indexFormats(json)
        var total = 0L
        val missing = mutableListOf<String>()
        streams.forEachIndexed { index, stream ->
            val resolved = resolveSize(stream, formats, rawDuration)
            if (resolved == null) {
                missing += stream.optString("format_id").ifBlank { "stream-$index" }
            } else {
                total = safeAdd(total, resolved.bytes)
                    ?: return SizeEstimate.unavailable("overflow").copy(title = title)
            }
        }
        if (missing.isNotEmpty() || total <= 0) return unavailableMissing(title, missing)

        val merged = streams.size > 1
        val videoId = streams.firstOrNull()?.optString("format_id")?.takeIf(String::isNotBlank)
        val audioId = if (merged) {
            streams.getOrNull(1)?.optString("format_id")?.takeIf(String::isNotBlank)
        } else {
            null
        }

        if (isTrimmed(request)) {
            val scaled = scaleForTrim(total, rawDuration, effectiveDuration)
                ?: return SizeEstimate.unavailable("trim-unknown").copy(title = title)
            return SizeEstimate(
                SizeEstimateKind.APPROXIMATE,
                scaled,
                title,
                "trim",
                videoFormatId = videoId,
                audioFormatId = audioId,
            )
        }
        return SizeEstimate(
            // This is a local re-selection, so it stays approximate even when a single
            // component reports an exact filesize: only yt-dlp can confirm the pick.
            kind = SizeEstimateKind.APPROXIMATE,
            bytes = total,
            title = title,
            detail = if (merged) "local-merged" else "local",
            videoFormatId = videoId,
            audioFormatId = audioId,
        )
    }

    /**
     * Tier order: 60fps video + audio, any video + audio, progressive at the requested
     * height, then any progressive stream. Null means the document cannot be used locally.
     */
    private fun selectLocalVideo(json: JSONObject, request: DownloadRequest): List<JSONObject>? {
        val formats = allFormats(json)
        // Direct-media pages expose a single size on the root document instead of a table.
        if (formats.isEmpty()) return listOf(json)
        if (formats.any { !it.has("vcodec") || !it.has("acodec") }) return listOf(json)
        val heightLimit = request.quality.height?.takeIf { it > 0 }
        val videoOnly = formats.filter { it.isVideoOnly() }
        val audioOnly = formats.filter { it.isAudioOnly() }
        val progressive = formats.filter { it.isProgressive() }
        val preferredVideoOnly = preferredVideoCandidates(videoOnly, json, indexFormats(json))
        val bestAudio = bestAudioStream(audioOnly)

        if (bestAudio != null) {
            if (request.prefer60Fps) {
                bestVideoStream(preferredVideoOnly, heightLimit, minFps = 60.0)?.let {
                    return listOf(it, bestAudio)
                }
            }
            bestVideoStream(preferredVideoOnly, heightLimit, minFps = null)?.let {
                return listOf(it, bestAudio)
            }
        }
        bestProgressiveStream(progressive, heightLimit)?.let { return listOf(it) }
        bestProgressiveStream(progressive, null)?.let { return listOf(it) }
        val anyVideo = bestProgressiveStream(formats.filter { it.vcodec() != "none" }, null)
        return anyVideo?.let { listOf(it) }
    }

    private fun selectLocalAudio(json: JSONObject, request: DownloadRequest): JSONObject? {
        val formats = allFormats(json)
        if (formats.isEmpty()) return null
        if (formats.any { !it.has("acodec") || !it.has("vcodec") }) return null
        val audioOnly = formats.filter { it.isAudioOnly() }
        val preferred = if (request.audioFormat == AudioFormat.OPUS) {
            audioOnly.filter { it.optString("acodec").startsWith("opus", ignoreCase = true) }
        } else {
            emptyList()
        }
        return bestAudioStream(preferred.ifEmpty { audioOnly })
            ?: bestProgressiveStream(formats.filter { it.isProgressive() }, null)
    }

    private fun bestVideoStream(
        candidates: List<JSONObject>,
        heightLimit: Int?,
        minFps: Double?,
    ): JSONObject? = candidates
        .filter { format ->
            val height = format.optInt("height", 0)
            val heightMatches = heightLimit == null || (height > 0 && height <= heightLimit)
            val fpsMatches = minFps == null || format.optDouble("fps", 0.0) >= minFps
            heightMatches && fpsMatches
        }
        .maxWithOrNull(videoPreference)

    private fun bestProgressiveStream(
        candidates: List<JSONObject>,
        heightLimit: Int?,
    ): JSONObject? = candidates
        .filter { format ->
            val height = format.optInt("height", 0)
            heightLimit == null || (height > 0 && height <= heightLimit)
        }
        .maxWithOrNull(videoPreference)

    /**
     * Used with [maxWithOrNull]: ascending keys select the largest resolution/frame rate,
     * the highest HDR rank and the highest bitrate, while the descending codec key prefers
     * the alphabetically first name (av01 before avc1 before vp9), matching yt-dlp's default
     * format sort where the document exposes those fields.
     */
    private val videoPreference = compareBy<JSONObject> { it.optInt("height", 0) }
        .thenBy { it.optDouble("fps", 0.0) }
        .thenBy { hdrRank(it) }
        .thenByDescending { it.optString("vcodec", "") }
        .thenBy { it.optDouble("tbr", 0.0) }

    private fun hdrRank(format: JSONObject): Int {
        val hdr = format.optString("hdr", "")
            .ifBlank { format.optString("dynamic_range", "") }
        return when {
            hdr.contains("dv", ignoreCase = true) || hdr.contains("dolby", ignoreCase = true) -> 4
            hdr.contains("hdr10+", ignoreCase = true) -> 3
            hdr.contains("hdr", ignoreCase = true) -> 2
            hdr.contains("hlg", ignoreCase = true) -> 1
            else -> 0
        }
    }

    private fun bestAudioStream(candidates: List<JSONObject>): JSONObject? =
        candidates.maxWithOrNull(
            compareBy<JSONObject>({ it.optDouble("abr", 0.0) })
                .thenBy { it.optDouble("tbr", 0.0) }
                .thenBy { it.optDouble("asr", 0.0) },
        )

    private fun allFormats(json: JSONObject): List<JSONObject> {
        val formats = json.optJSONArray("formats") ?: return emptyList()
        val result = ArrayList<JSONObject>(formats.length())
        for (index in 0 until formats.length()) {
            formats.optJSONObject(index)?.let { result.add(it) }
        }
        return result
    }

    private fun JSONObject.vcodec(): String = codecOrNone(optString("vcodec"))

    private fun JSONObject.acodec(): String = codecOrNone(optString("acodec"))

    /** yt-dlp uses the literal string "none"; tolerate missing/null fields from wrappers. */
    private fun codecOrNone(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) } ?: "none"

    private fun JSONObject.isVideoOnly(): Boolean = vcodec() != "none" && acodec() == "none"

    private fun JSONObject.isAudioOnly(): Boolean = acodec() != "none" && vcodec() == "none"

    private fun JSONObject.isProgressive(): Boolean = vcodec() != "none" && acodec() != "none"

    private fun safeAdd(left: Long, right: Long): Long? =
        if (right > 0 && left > Long.MAX_VALUE - right) null else left + right

    private fun unavailableMissing(title: String, missing: List<String>): SizeEstimate =
        SizeEstimate.unavailable(
            detail = "size-missing",
            diagnostic = "no filesize/filesize_approx/tbr/abr/vbr for ${missing.joinToString(",")}",
        ).copy(title = title)

    private fun audio(
        json: JSONObject,
        request: DownloadRequest,
        rawDuration: Double?,
        effectiveDuration: Double?,
        title: String,
        recalculateSelection: Boolean,
    ): SizeEstimate {
        val trimmed = isTrimmed(request)
        when (request.audioFormat) {
            AudioFormat.MP3 -> {
                if (effectiveDuration != null) {
                    val bitrate = request.mp3Bitrate.coerceIn(128, 320)
                    val bytes = bitrate * 125.0 * effectiveDuration
                    if (bytes.isFinite() && bytes > 0.0 && bytes <= Long.MAX_VALUE.toDouble()) {
                        return SizeEstimate(SizeEstimateKind.APPROXIMATE, bytes.toLong(), title, "mp3-bitrate")
                    }
                }
            }
            AudioFormat.WAV -> {
                if (effectiveDuration != null) {
                    val sampleRate = json.optInt("asr", DEFAULT_SAMPLE_RATE)
                        .takeIf { it in 8_000..384_000 } ?: DEFAULT_SAMPLE_RATE
                    val channels = json.optInt("audio_channels", DEFAULT_CHANNELS).coerceIn(1, 8)
                    val bytes = effectiveDuration * sampleRate * channels * 2
                    if (bytes.isFinite() && bytes > 0.0 && bytes <= Long.MAX_VALUE.toDouble()) {
                        return SizeEstimate(SizeEstimateKind.APPROXIMATE, bytes.toLong(), title, "pcm")
                    }
                }
            }
            AudioFormat.OPUS -> Unit
        }

        // The final container differs from the source stream, so a source size is only
        // ever an approximation of the produced file.
        val formats = indexFormats(json)
        val requested = requestedFormats(json)
        val local = if (recalculateSelection) selectLocalAudio(json, request) else null
        val source = when {
            local != null -> resolveSize(local, formats, rawDuration)
            requested != null && requested.length() > 0 ->
                requested.optJSONObject(0)?.let { resolveSize(it, formats, rawDuration) }
            else -> resolveSize(json, formats, rawDuration)
        } ?: selectLocalAudio(json, request)?.let { resolveSize(it, formats, rawDuration) }
        ?: return unavailableMissing(title, listOf("audio"))

        var bytes = source.bytes
        if (trimmed) {
            bytes = scaleForTrim(bytes, rawDuration, effectiveDuration)
                ?: return SizeEstimate.unavailable("trim-unknown").copy(title = title)
        }
        if (bytes <= 0) return unavailableMissing(title, listOf("audio"))
        return SizeEstimate(SizeEstimateKind.APPROXIMATE, bytes, title, "source")
    }

    private data class ResolvedSize(val bytes: Long, val exact: Boolean)

    private fun resolveSize(
        value: JSONObject,
        formats: Map<String, JSONObject>,
        duration: Double?,
    ): ResolvedSize? {
        sizeOf(value)?.let { return it }
        val formatId = value.optString("format_id").takeIf { it.isNotBlank() }
        val match = formatId?.let { formats[it] }?.takeIf { it !== value }
        match?.let { sizeOf(it)?.let { resolved -> return resolved } }
        // Bitrates are kbit/s, so one kbit/s for one second is 125 bytes. `tbr` is the
        // total bitrate; audio-only and video-only formats may expose only `abr`/`vbr`.
        val bitrate = bitrateOf(value, match)
        val streamDuration = value.optDouble("duration", Double.NaN)
            .takeIf { it.isFinite() && it > 0 }
            ?: match?.optDouble("duration", Double.NaN)?.takeIf { it.isFinite() && it > 0 }
            ?: duration
        if (bitrate != null && streamDuration != null && streamDuration > 0) {
            val bytes = bitrate * 125.0 * streamDuration
            if (bytes.isFinite() && bytes > 0.0 && bytes <= Long.MAX_VALUE.toDouble()) {
                return ResolvedSize(bytes.toLong(), exact = false)
            }
        }
        return null
    }

    private fun bitrateOf(value: JSONObject, match: JSONObject?): Double? {
        positiveDouble(value, "tbr")?.let { return it }
        match?.let { candidate -> positiveDouble(candidate, "tbr")?.let { return it } }
        val audioOnly = value.isAudioOnly() || match?.isAudioOnly() == true
        val videoOnly = value.isVideoOnly() || match?.isVideoOnly() == true
        val abr = positiveDouble(value, "abr") ?: match?.let { positiveDouble(it, "abr") }
        val vbr = positiveDouble(value, "vbr") ?: match?.let { positiveDouble(it, "vbr") }
        return when {
            audioOnly -> abr ?: vbr
            videoOnly -> vbr ?: abr
            abr != null && vbr != null -> abr + vbr
            else -> abr ?: vbr
        }
    }

    private fun positiveDouble(value: JSONObject, key: String): Double? {
        val raw = value.opt(key) ?: return null
        val number = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull() ?: return null
            else -> return null
        }
        return number.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun indexFormats(json: JSONObject): Map<String, JSONObject> {
        val formats = json.optJSONArray("formats") ?: return emptyMap()
        val result = HashMap<String, JSONObject>(formats.length())
        for (index in 0 until formats.length()) {
            val format = formats.optJSONObject(index) ?: continue
            val id = format.optString("format_id").takeIf { it.isNotBlank() } ?: continue
            result.putIfAbsent(id, format)
        }
        return result
    }

    /**
     * `--dump-single-json` can describe the selected streams in either `requested_formats` or,
     * for some yt-dlp builds, only inside `requested_downloads`. Accept both shapes so a valid
     * merged selection is never reported as unavailable.
     */
    private fun requestedFormats(json: JSONObject): JSONArray? {
        json.optJSONArray("requested_formats")
            ?.takeIf { it.length() > 0 }
            ?.let { return it }
        val downloads = json.optJSONArray("requested_downloads")
            ?.takeIf { it.length() > 0 }
            ?: return null
        val nested = downloads.optJSONObject(0)
            ?.optJSONArray("requested_formats")
            ?.takeIf { it.length() > 0 }
        return nested ?: downloads
    }

    private fun sizeOf(value: JSONObject): ResolvedSize? {
        val exact = value.positiveLong("filesize")
        if (exact != null) return ResolvedSize(exact, true)
        val approximate = value.positiveLong("filesize_approx")
        if (approximate != null) return ResolvedSize(approximate, false)
        return null
    }

    private fun JSONObject.positiveLong(key: String): Long? {
        val raw = opt(key)
        val value = when (raw) {
            null, JSONObject.NULL -> return null
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull() ?: return null
            else -> return null
        }
        return value.takeIf { it > 0 }
    }

    private fun isTrimmed(request: DownloadRequest): Boolean =
        request.trimStart.isNotBlank() || request.trimEnd.isNotBlank()

    private fun hasVideoPostProcessing(request: DownloadRequest): Boolean =
        request.h264CompatibilityMode ||
            request.embedMetadata ||
            request.sponsorBlock ||
            (request.downloadSubtitles && request.embedSubtitles)

    private fun effectiveDuration(request: DownloadRequest, duration: Double?): Double? {
        if (!isTrimmed(request)) return duration
        if (duration == null || duration <= 0) return null
        val start = parseTimestampSeconds(request.trimStart) ?: 0.0
        val end = parseTimestampSeconds(request.trimEnd)?.coerceAtMost(duration) ?: duration
        return (end - start).takeIf { it > 0 }
    }

    private fun scaleForTrim(bytes: Long, rawDuration: Double?, effectiveDuration: Double?): Long? {
        if (rawDuration == null || rawDuration <= 0 || effectiveDuration == null) return null
        val scaled = bytes * (effectiveDuration / rawDuration)
        if (!scaled.isFinite() || scaled <= 0.0 || scaled > Long.MAX_VALUE.toDouble()) return null
        return scaled.toLong().takeIf { it > 0 }
    }

    private fun parseTimestampSeconds(value: String): Double? {
        if (value.isBlank()) return null
        val parts = value.trim().split(':')
        if (parts.size !in 1..3) return null
        val numbers = parts.map { it.toDoubleOrNull() ?: return null }
        if (numbers.any { it < 0 || !it.isFinite() }) return null
        if (parts.size > 1 && numbers.last() >= 60) return null
        if (parts.size == 3 && numbers[1] >= 60) return null
        return numbers.fold(0.0) { total, part -> total * 60 + part }
    }
}

/** Pure preference resolution so the default-enabled contract is testable. */
object SizeConfirmationPreference {
    fun resolve(stored: Boolean?): Boolean = stored ?: true
}
