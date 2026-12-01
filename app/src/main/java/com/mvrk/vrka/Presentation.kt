package com.mvrk.vrka

import android.content.Context

internal fun requestSummary(request: DownloadRequest): String = when (request.mode) {
    MediaMode.VIDEO -> "Video • ${request.quality.label}"
    MediaMode.AUDIO -> when (request.audioFormat) {
        AudioFormat.MP3 -> "MP3 • ${request.mp3Bitrate} kbps"
        AudioFormat.OPUS -> "Opus • Best Native Opus"
        AudioFormat.WAV -> "WAV • Uncompressed PCM"
    }
}

internal fun requestSummary(context: Context, request: DownloadRequest): String = when (request.mode) {
    MediaMode.VIDEO -> {
        val qLabel = if (request.quality == VideoQuality.BEST) {
            context.getString(R.string.video_quality_best)
        } else {
            request.quality.label
        }
        "${context.getString(R.string.media_mode_video)} • $qLabel"
    }
    MediaMode.AUDIO -> when (request.audioFormat) {
        AudioFormat.MP3 -> "MP3 • ${request.mp3Bitrate} kbps"
        AudioFormat.OPUS -> "Opus • ${context.getString(R.string.audio_quality_native_opus)}"
        AudioFormat.WAV -> "WAV • ${context.getString(R.string.audio_quality_source_pcm)}"
    }
}

internal fun jobMediaSummary(job: DownloadJob): String = when (job.request.mode) {
    MediaMode.VIDEO -> {
        val actual = job.actualResolution
        if (!actual.isNullOrBlank()) {
            if (job.request.quality == VideoQuality.BEST) "Video • $actual (Best available)"
            else if (job.request.quality.label.startsWith(actual)) "Video • $actual"
            else "Video • $actual (requested: ${job.request.quality.label})"
        } else {
            "Video • ${job.request.quality.label}"
        }
    }
    MediaMode.AUDIO -> when (job.request.audioFormat) {
        AudioFormat.MP3 -> "Audio • MP3 (${job.request.mp3Bitrate} kbps)"
        AudioFormat.OPUS -> "Audio • Opus (Native)"
        AudioFormat.WAV -> "Audio • WAV (PCM)"
    }
}

internal fun jobMediaSummary(context: Context, job: DownloadJob): String = when (job.request.mode) {
    MediaMode.VIDEO -> {
        val actual = job.actualResolution
        val videoMode = context.getString(R.string.media_mode_video)
        if (!actual.isNullOrBlank()) {
            if (job.request.quality == VideoQuality.BEST) {
                context.getString(R.string.media_summary_video_best, actual)
            } else if (job.request.quality.label.startsWith(actual)) {
                context.getString(R.string.media_summary_video_actual, actual)
            } else {
                val qLabel = if (job.request.quality == VideoQuality.BEST) {
                    context.getString(R.string.video_quality_best)
                } else {
                    job.request.quality.label
                }
                context.getString(R.string.media_summary_video_requested, actual, qLabel)
            }
        } else {
            val qLabel = if (job.request.quality == VideoQuality.BEST) {
                context.getString(R.string.video_quality_best)
            } else {
                job.request.quality.label
            }
            "$videoMode • $qLabel"
        }
    }
    MediaMode.AUDIO -> when (job.request.audioFormat) {
        AudioFormat.MP3 -> context.getString(R.string.media_summary_audio_mp3, job.request.mp3Bitrate)
        AudioFormat.OPUS -> context.getString(R.string.media_summary_audio_opus)
        AudioFormat.WAV -> context.getString(R.string.media_summary_audio_wav)
    }
}

internal fun isResumingOrRefreshingDetail(detail: String): Boolean {
    val lower = detail.trim().lowercase()
    return lower.startsWith("resuming") || lower.startsWith("refreshing link")
}

internal fun jobStatusLabel(job: DownloadJob): String = when {
    job.state == JobState.QUEUED && job.detail.contains("resuming", true) -> "Resuming…"
    job.state == JobState.PREPARING && job.detail.contains("refreshing link", true) -> "Refreshing link…"
    job.state == JobState.PREPARING && job.detail.contains("resuming", true) -> "Resuming…"
    job.state == JobState.PREPARING && job.detail.contains("runtime", true) -> "Analysing"
    job.state == JobState.DOWNLOADING && job.detail.contains("refreshing link", true) -> "Refreshing link…"
    job.state == JobState.DOWNLOADING && job.detail.contains("resuming", true) &&
        normalizeDownloadSpeedText(job.speed).isBlank() &&
        (job.etaSeconds == null || job.etaSeconds < 0L) -> "Resuming…"
    job.state == JobState.POSTPROCESSING && job.detail.contains("Validating", true) -> "Validating output"
    job.state == JobState.POSTPROCESSING && job.detail.contains("Saving to Downloads", true) -> "Saving to Downloads"
    job.state == JobState.POSTPROCESSING && job.detail.contains("Publishing", true) -> "Saving to Downloads"
    job.state == JobState.POSTPROCESSING && job.detail.contains("Converting", true) -> "Converting"
    job.state == JobState.POSTPROCESSING && job.detail.contains("Processing", true) -> "Processing"
    job.state == JobState.POSTPROCESSING &&
        (job.request.trimStart.isNotBlank() || job.request.trimEnd.isNotBlank()) -> "Trimming"
    job.state == JobState.POSTPROCESSING && job.request.mode == MediaMode.AUDIO -> "Converting"
    job.state == JobState.POSTPROCESSING -> "Merging"
    job.state == JobState.DOWNLOADING && job.activeStream == ActiveStream.VIDEO -> "Downloading video"
    job.state == JobState.DOWNLOADING && job.activeStream == ActiveStream.AUDIO -> "Downloading audio"
    job.state == JobState.DOWNLOADING && job.activeStream == ActiveStream.MEDIA -> "Downloading media"
    else -> job.state.label
}

internal fun jobStatusLabel(context: Context, job: DownloadJob): String = when {
    job.state == JobState.QUEUED && job.detail.contains("resuming", true) -> context.getString(R.string.status_resuming)
    job.state == JobState.PREPARING && job.detail.contains("refreshing link", true) -> context.getString(R.string.status_refreshing_link)
    job.state == JobState.PREPARING && job.detail.contains("resuming", true) -> context.getString(R.string.status_resuming)
    job.state == JobState.PREPARING && job.detail.contains("runtime", true) -> context.getString(R.string.status_analysing)
    job.state == JobState.DOWNLOADING && job.detail.contains("refreshing link", true) -> context.getString(R.string.status_refreshing_link)
    job.state == JobState.DOWNLOADING && job.detail.contains("resuming", true) &&
        normalizeDownloadSpeedText(job.speed).isBlank() &&
        (job.etaSeconds == null || job.etaSeconds < 0L) -> context.getString(R.string.status_resuming)
    job.state == JobState.POSTPROCESSING && job.detail.contains("Validating", true) -> context.getString(R.string.status_validating)
    job.state == JobState.POSTPROCESSING && job.detail.contains("Saving to Downloads", true) -> context.getString(R.string.status_saving_to_downloads)
    job.state == JobState.POSTPROCESSING && job.detail.contains("Publishing", true) -> context.getString(R.string.status_saving_to_downloads)
    job.state == JobState.POSTPROCESSING && job.detail.contains("Converting", true) -> context.getString(R.string.status_converting)
    job.state == JobState.POSTPROCESSING && job.detail.contains("Processing", true) -> context.getString(R.string.status_processing)
    job.state == JobState.POSTPROCESSING &&
        (job.request.trimStart.isNotBlank() || job.request.trimEnd.isNotBlank()) -> context.getString(R.string.status_trimming)
    job.state == JobState.POSTPROCESSING && job.request.mode == MediaMode.AUDIO -> context.getString(R.string.status_converting)
    job.state == JobState.POSTPROCESSING -> context.getString(R.string.status_merging)
    job.state == JobState.DOWNLOADING && job.activeStream == ActiveStream.VIDEO -> context.getString(R.string.status_downloading_video)
    job.state == JobState.DOWNLOADING && job.activeStream == ActiveStream.AUDIO -> context.getString(R.string.status_downloading_audio)
    job.state == JobState.DOWNLOADING && job.activeStream == ActiveStream.MEDIA -> context.getString(R.string.status_downloading_media)
    else -> localizedJobStateLabel(context, job.state)
}

internal fun localizedJobStateLabel(context: Context, state: JobState): String = when (state) {
    JobState.QUEUED -> context.getString(R.string.status_queued)
    JobState.PREPARING -> context.getString(R.string.status_preparing)
    JobState.WAITING_FOR_USER -> context.getString(R.string.status_waiting_for_user)
    JobState.BROWSER_FALLBACK -> context.getString(R.string.status_browser_fallback)
    JobState.PAUSED -> context.getString(R.string.status_paused)
    JobState.DOWNLOADING -> context.getString(R.string.status_downloading)
    JobState.POSTPROCESSING -> context.getString(R.string.status_finishing)
    JobState.DONE -> context.getString(R.string.status_complete)
    JobState.FAILED -> context.getString(R.string.status_failed)
    JobState.CANCELLED -> context.getString(R.string.status_cancelled)
}

private val speedUnitSpacingPattern = Regex("""(\d)([A-Za-z]+/s)\b""")

internal fun normalizeDownloadSpeedText(rawSpeed: String): String {
    val trimmed = rawSpeed.trim()
    if (trimmed.isEmpty()) return ""
    return speedUnitSpacingPattern.replace(trimmed, "$1 $2")
}

internal fun jobProgressSummary(job: DownloadJob): String {
    val speedText = normalizeDownloadSpeedText(job.speed)
    val etaVal = job.etaSeconds?.takeIf { it >= 0L }
    if ((job.state == JobState.QUEUED || job.state == JobState.PREPARING || job.state == JobState.DOWNLOADING) &&
        speedText.isBlank() &&
        etaVal == null
    ) {
        if (job.detail.contains("refreshing link", true)) return "Refreshing link…"
        if (job.detail.contains("resuming", true) || (job.state == JobState.DOWNLOADING && job.progress > 0f)) {
            return "Resuming…"
        }
    }
    return buildList {
        if (job.state == JobState.DOWNLOADING || isDeterminatePostProcessing(job)) {
            add("${job.progress.toInt()}%")
        }
        speedText.takeIf(String::isNotBlank)?.let(::add)
        etaVal?.let { add(formatEtaCompact(it)) }
    }.joinToString(" • ").ifBlank { job.detail }
}

internal fun jobProgressSummary(context: Context, job: DownloadJob): String {
    val speedText = normalizeDownloadSpeedText(job.speed)
    val etaVal = job.etaSeconds?.takeIf { it >= 0L }
    if ((job.state == JobState.QUEUED || job.state == JobState.PREPARING || job.state == JobState.DOWNLOADING) &&
        speedText.isBlank() &&
        etaVal == null
    ) {
        if (job.detail.contains("refreshing link", true)) return context.getString(R.string.status_refreshing_link)
        if (job.detail.contains("resuming", true) || (job.state == JobState.DOWNLOADING && job.progress > 0f)) {
            return context.getString(R.string.status_resuming)
        }
    }
    return buildList {
        if (job.state == JobState.DOWNLOADING || isDeterminatePostProcessing(job)) {
            add("${job.progress.toInt()}%")
        }
        savingProgressBytesLabel(context, job)?.let(::add)
        speedText.takeIf(String::isNotBlank)?.let(::add)
        etaVal?.let { add(formatEtaCompact(context, it)) }
    }.joinToString(" • ").ifBlank { job.detail }
}

internal fun friendlyFailureTitle(job: DownloadJob): String {
    val text = "${job.detail} ${job.error}".lowercase()
    return when {
        "publish" in text || "mediastore" in text || "output file" in text ->
            "Download failed during publishing"
        "timed out" in text && ("browser" in text || "webview" in text) ->
            "Browser session timed out"
        "cloudflare" in text || "cf-mitigated" in text || "cf_mitigated" in text ||
            "site verification required" in text || "verification was not completed" in text ->
            "Site verification required"
        "http 429" in text || "rate limited" in text || "too many requests" in text ->
            "Too many requests (HTTP 429)"
        "http 403" in text || "http error 403" in text || "403 forbidden" in text || "server rejected request" in text ->
            "Request rejected (HTTP 403)"
        "resolve host" in text || "name_not_resolved" in text || "dns" in text ||
            "network is unreachable" in text || "connection timed out" in text ->
            "Couldn’t reach this site"
        "browser fallback could not find" in text || "could not find a media stream" in text ||
            "requested format" in text || "no video formats" in text ||
            "no downloadable" in text -> "Couldn’t find a downloadable format"
        "sign in to confirm" in text || "login required" in text || "account required" in text ||
            "authentication required" in text || "private video" in text || "video is private" in text ->
            "Sign-in may be required"
        "browser fallback closed" in text -> "Browser session closed"
        else -> "Download failed"
    }
}

internal fun friendlyFailureTitle(context: Context, job: DownloadJob): String {
    val text = "${job.detail} ${job.error}".lowercase()
    return when {
        isLocalizedInsufficientStorageMessage(context, job.error) ||
            "saving to downloads" in text ||
            "publish" in text || "mediastore" in text || "output file" in text ->
            context.getString(R.string.failure_publishing_title)
        "timed out" in text && ("browser" in text || "webview" in text) ->
            context.getString(R.string.failure_browser_timeout_title)
        "cloudflare" in text || "cf-mitigated" in text || "cf_mitigated" in text ||
            "site verification required" in text || "verification was not completed" in text ->
            context.getString(R.string.failure_verification_title)
        "http 429" in text || "rate limited" in text || "too many requests" in text ->
            context.getString(R.string.failure_rate_limited_title)
        "http 403" in text || "http error 403" in text || "403 forbidden" in text || "server rejected request" in text ->
            context.getString(R.string.failure_http_forbidden_title)
        "resolve host" in text || "name_not_resolved" in text || "dns" in text ||
            "network is unreachable" in text || "connection timed out" in text ->
            context.getString(R.string.failure_network_title)
        "browser fallback could not find" in text || "could not find a media stream" in text ||
            "requested format" in text || "no video formats" in text ||
            "no downloadable" in text -> context.getString(R.string.failure_no_format_title)
        "sign in to confirm" in text || "login required" in text || "account required" in text ||
            "authentication required" in text || "private video" in text || "video is private" in text ->
            context.getString(R.string.failure_auth_title)
        "browser fallback closed" in text -> context.getString(R.string.failure_browser_closed_title)
        else -> context.getString(R.string.failure_generic_title)
    }
}

private fun isLocalizedInsufficientStorageMessage(context: Context, error: String): Boolean {
    if (error.isBlank()) return false
    if (error.contains("free storage", ignoreCase = true) || error.contains("insufficient", ignoreCase = true)) {
        return true
    }
    val prefix = runCatching {
        context.getString(R.string.error_insufficient_storage_for_save, "__X__", "__Y__", "__Z__")
            .substringBefore("__X__")
            .trim()
    }.getOrDefault("")
    return prefix.length >= 4 && error.startsWith(prefix)
}

internal fun friendlyFailureDetail(job: DownloadJob): String {
    val title = friendlyFailureTitle(job)
    return when {
        title == "Couldn’t reach this site" -> "Check the connection, then try again."
        title == "Couldn’t find a downloadable format" ->
            "The page did not expose a supported non-DRM media format."
        title == "Sign-in may be required" -> "The source may require an authenticated browser session."
        title == "Download failed during publishing" ->
            "The media was processed, but Android could not save the final file."
        title == "Browser session timed out" -> "Retry the browser session or close it safely."
        title == "Site verification required" -> "The page requested anti-bot verification before serving the media."
        title == "Too many requests (HTTP 429)" -> "The server rate-limited this request. Wait a moment and retry."
        title == "Request rejected (HTTP 403)" -> "The server blocked access to this media URL. Details saved to Diagnostics."
        title == "Browser session closed" -> "No downloadable non-DRM media was handed off."
        else -> "Try again. Failure details saved to Diagnostics in Settings."
    }
}

internal fun friendlyFailureDetail(context: Context, job: DownloadJob): String {
    if (isLocalizedInsufficientStorageMessage(context, job.error)) {
        return job.error
    }
    val text = "${job.detail} ${job.error}".lowercase()
    return when {
        "saving to downloads" in text || "publish" in text || "mediastore" in text || "output file" in text ->
            context.getString(R.string.failure_publishing_detail)
        "timed out" in text && ("browser" in text || "webview" in text) ->
            context.getString(R.string.failure_browser_timeout_detail)
        "cloudflare" in text || "cf-mitigated" in text || "cf_mitigated" in text ||
            "site verification required" in text || "verification was not completed" in text ->
            context.getString(R.string.failure_verification_detail)
        "http 429" in text || "rate limited" in text || "too many requests" in text ->
            context.getString(R.string.failure_rate_limited_detail)
        "http 403" in text || "http error 403" in text || "403 forbidden" in text || "server rejected request" in text ->
            context.getString(R.string.failure_http_forbidden_detail)
        "resolve host" in text || "name_not_resolved" in text || "dns" in text ||
            "network is unreachable" in text || "connection timed out" in text ->
            context.getString(R.string.failure_network_detail)
        "browser fallback could not find" in text || "could not find a media stream" in text ||
            "requested format" in text || "no video formats" in text ||
            "no downloadable" in text -> context.getString(R.string.failure_no_format_detail)
        "sign in to confirm" in text || "login required" in text || "account required" in text ||
            "authentication required" in text || "private video" in text || "video is private" in text ->
            context.getString(R.string.failure_auth_detail)
        "browser fallback closed" in text -> context.getString(R.string.failure_browser_closed_detail)
        else -> context.getString(R.string.failure_generic_detail)
    }
}

internal fun formatEtaCompact(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val remainder = seconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d left".format(hours, minutes, remainder)
    } else {
        "%d:%02d left".format(minutes, remainder)
    }
}

internal fun formatEtaCompact(context: Context, seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val remainder = seconds % 60
    return if (hours > 0) {
        context.getString(R.string.eta_format_hours, hours, minutes, remainder)
    } else {
        context.getString(R.string.eta_format_minutes, minutes, remainder)
    }
}
