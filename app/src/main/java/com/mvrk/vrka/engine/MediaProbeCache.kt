package com.mvrk.vrka.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File

internal data class ProbedMediaInfo(
    val formatName: String = "",
    val durationMs: Long = 0L,
    val bitrateBps: Long = 0L,
    val hasRealVideoStream: Boolean = false,
    val videoCodec: String? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val hasAudioStream: Boolean = false,
    val audioCodec: String = "",
    val audioSampleRate: Int = 0,
    val audioBitDepth: Int = 0,
    val audioBitrateBps: Long = 0L,
    val hasCoverArt: Boolean = false,
    val hasSubtitleStream: Boolean = false,
)

/**
 * Job-scoped cache holding at most one `-show_streams -show_format` ffprobe result per
 * `(absolutePath, length, lastModified)` snapshot so validators, codec checks, and subtitle
 * verification share a single subprocess probe.
 */
internal class MediaProbeCache(
    private val probeRunner: (File, Context, (Process) -> Unit) -> ProbedMediaInfo? = { file, context, onStarted ->
        MediaProbeParser.probeFile(file, context, onStarted)
    },
) {
    private data class CacheKey(val path: String, val length: Long, val lastModified: Long)
    private data class CacheValue(val info: ProbedMediaInfo?)

    private val entries = LinkedHashMap<CacheKey, CacheValue>(16, 0.75f, true)

    fun probe(
        file: File,
        context: Context,
        onProcessStarted: (Process) -> Unit = {},
    ): ProbedMediaInfo? {
        if (!file.isFile || file.length() <= 0L) return null
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified())
        synchronized(entries) {
            entries[key]?.let { return it.info }
        }
        val probed = probeRunner(file, context, onProcessStarted)
        synchronized(entries) {
            if (entries.size >= MAX_ENTRIES) {
                val oldest = entries.keys.firstOrNull()
                if (oldest != null) entries.remove(oldest)
            }
            entries[key] = CacheValue(probed)
        }
        return probed
    }

    fun snapshotCount(): Int = synchronized(entries) { entries.size }

    private companion object {
        const val MAX_ENTRIES = 32
    }
}

internal object MediaProbeParser {
    private val COVER_ART_IMAGE_CODECS = setOf(
        "mjpeg", "png", "webp", "bmp", "gif", "tiff", "jpeg2000", "apng",
    )

    internal fun isCoverArtStream(codecName: String, attachedPicDisposition: Int): Boolean {
        if (attachedPicDisposition == 1) return true
        return codecName.trim().lowercase() in COVER_ART_IMAGE_CODECS
    }

    internal fun parseFfprobeOutput(output: String): ProbedMediaInfo? {
        if (output.isBlank()) return null

        val streamMaps = mutableListOf<Map<String, String>>()
        val formatMap = LinkedHashMap<String, String>()
        var currentSection: String? = null
        var currentStream = LinkedHashMap<String, String>()
        var hasStructuredSections = false

        for (rawLine in output.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when (line) {
                "[STREAM]" -> {
                    hasStructuredSections = true
                    currentSection = "STREAM"
                    currentStream = LinkedHashMap()
                }
                "[/STREAM]" -> {
                    if (currentSection == "STREAM" && currentStream.isNotEmpty()) {
                        streamMaps += currentStream
                    }
                    currentSection = null
                }
                "[FORMAT]" -> {
                    hasStructuredSections = true
                    currentSection = "FORMAT"
                }
                "[/FORMAT]" -> {
                    currentSection = null
                }
                else -> {
                    val idx = line.indexOf('=')
                    if (idx > 0) {
                        val key = line.substring(0, idx).trim()
                        val value = line.substring(idx + 1).trim()
                        when (currentSection) {
                            "STREAM" -> currentStream[key] = value
                            "FORMAT" -> formatMap[key] = value
                            else -> formatMap[key] = value
                        }
                    }
                }
            }
        }
        if (currentSection == "STREAM" && currentStream.isNotEmpty()) {
            streamMaps += currentStream
        }
        if (!hasStructuredSections && formatMap.isNotEmpty()) {
            streamMaps += formatMap
        }
        if (streamMaps.isEmpty() && formatMap.isEmpty()) return null

        var primaryAudio: Map<String, String>? = null
        var primaryVideo: Map<String, String>? = null
        var hasCoverArt = false
        var hasSubtitle = false

        for (stream in streamMaps) {
            val codecType = stream["codec_type"].orEmpty().lowercase()
            val codecName = stream["codec_name"].orEmpty()
            val attachedPic = stream["DISPOSITION:attached_pic"]?.toIntOrNull()
                ?: stream["attached_pic"]?.toIntOrNull()
                ?: 0

            when {
                codecType == "subtitle" -> hasSubtitle = true
                codecType == "audio" ||
                    (codecType.isEmpty() && codecName.isNotBlank() && !isCoverArtStream(codecName, attachedPic)) -> {
                    if (primaryAudio == null) primaryAudio = stream
                }
                codecType == "video" -> {
                    if (isCoverArtStream(codecName, attachedPic)) {
                        hasCoverArt = true
                    } else if (primaryVideo == null) {
                        primaryVideo = stream
                    }
                }
                attachedPic == 1 -> hasCoverArt = true
            }
        }

        val hasAudio = primaryAudio != null &&
            (primaryAudio["codec_type"] == "audio" || !primaryAudio["codec_name"].isNullOrBlank())
        val durationSec = (
            formatMap["duration"]
                ?: primaryVideo?.get("duration")
                ?: primaryAudio?.get("duration")
            )?.toDoubleOrNull() ?: 0.0
        val overallBitrate = formatMap["bit_rate"]?.toLongOrNull() ?: 0L
        val audioBitrate = (primaryAudio?.get("bit_rate") ?: formatMap["bit_rate"])?.toLongOrNull() ?: 0L

        return ProbedMediaInfo(
            formatName = formatMap["format_name"].orEmpty(),
            durationMs = (durationSec * 1000.0).toLong(),
            bitrateBps = overallBitrate,
            hasRealVideoStream = primaryVideo != null,
            videoCodec = primaryVideo?.get("codec_name")?.takeIf { it.isNotBlank() && it != "unknown" },
            videoWidth = primaryVideo?.get("width")?.toIntOrNull()?.takeIf { it > 0 },
            videoHeight = primaryVideo?.get("height")?.toIntOrNull()?.takeIf { it > 0 },
            hasAudioStream = hasAudio,
            audioCodec = primaryAudio?.get("codec_name").orEmpty(),
            audioSampleRate = primaryAudio?.get("sample_rate")?.toIntOrNull() ?: 0,
            audioBitDepth = primaryAudio?.get("bits_per_raw_sample")?.toIntOrNull() ?: 0,
            audioBitrateBps = audioBitrate,
            hasCoverArt = hasCoverArt,
            hasSubtitleStream = hasSubtitle,
        )
    }

    internal fun probeFile(
        file: File,
        context: Context,
        onProcessStarted: (Process) -> Unit = {},
    ): ProbedMediaInfo? {
        probeWithFfprobe(file, context, onProcessStarted)?.let { return it }
        return probeWithFramework(file)
    }

    internal fun probeWithFfprobe(
        file: File,
        context: Context,
        onProcessStarted: (Process) -> Unit = {},
    ): ProbedMediaInfo? = runCatching {
        val nativeDir = context.applicationInfo.nativeLibraryDir ?: return@runCatching null
        val probeBin = File(nativeDir, "libffprobe.so")
        if (!probeBin.exists() || !probeBin.canExecute()) return@runCatching null
        val ffmpegUsrLib = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")
        val pythonUsrLib = File(context.noBackupFilesDir, "youtubedl-android/packages/python/usr/lib")
        MediaAssembly.fixUsrLibSymlinks(ffmpegUsrLib)
        MediaAssembly.fixUsrLibSymlinks(pythonUsrLib)

        val pb = ProcessBuilder(
            probeBin.absolutePath,
            "-v", "error",
            "-show_streams",
            "-show_format",
            file.absolutePath,
        )
        pb.environment()["LD_LIBRARY_PATH"] = buildList {
            if (ffmpegUsrLib.exists()) add(ffmpegUsrLib.absolutePath)
            if (pythonUsrLib.exists()) add(pythonUsrLib.absolutePath)
            add(nativeDir)
        }.joinToString(":")
        pb.redirectErrorStream(true)

        val process = pb.start()
        onProcessStarted(process)
        val output = MediaAssembly.readProcessOutput(
            process,
            timeoutMs = 10_000L,
            maxChars = 65_536,
        ) ?: return@runCatching null
        if (process.exitValue() != 0) return@runCatching null
        parseFfprobeOutput(output)
    }.getOrNull()

    private fun probeWithFramework(file: File): ProbedMediaInfo? = runCatching {
        var videoCodec: String? = null
        var hasSubtitles = false
        var hasVideoTrack = false
        var hasAudioTrack = false
        var audioMime = ""
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                when {
                    mime.startsWith("video/") -> {
                        hasVideoTrack = true
                        if (videoCodec == null) videoCodec = mime
                    }
                    mime.startsWith("audio/") -> {
                        hasAudioTrack = true
                        if (audioMime.isEmpty()) audioMime = mime
                    }
                    mime.startsWith("text/") ||
                        mime.contains("subrip") ||
                        mime.contains("vtt") ||
                        mime.contains("subtitle") ||
                        mime.contains("caption") ||
                        mime.contains("cea-608") ||
                        mime.contains("cea-708") ||
                        mime.contains("quicktime_text") -> {
                        hasSubtitles = true
                    }
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        var durationMs = 0L
        var width: Int? = null
        var height: Int? = null
        var bitrateBps = 0L
        var sampleRate = 0
        var bitDepth = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" || (width ?: 0) > 0) {
                hasVideoTrack = true
            }
            if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes") {
                hasAudioTrack = true
            }
            if (audioMime.isEmpty()) {
                audioMime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                sampleRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                bitDepth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull() ?: 0
            }
        } finally {
            runCatching { retriever.release() }
        }

        val ext = file.extension.lowercase()
        val inferredAudioCodec = when {
            audioMime.contains("mpeg", ignoreCase = true) || audioMime.contains("mp3", ignoreCase = true) || ext == "mp3" -> "mp3"
            audioMime.contains("opus", ignoreCase = true) || ext in setOf("opus", "ogg") -> "opus"
            audioMime.contains("wav", ignoreCase = true) || ext == "wav" -> "pcm"
            else -> audioMime
        }

        if (!hasVideoTrack && !hasAudioTrack && !hasSubtitles && durationMs <= 0L) return@runCatching null
        ProbedMediaInfo(
            formatName = audioMime,
            durationMs = durationMs,
            bitrateBps = bitrateBps,
            hasRealVideoStream = hasVideoTrack,
            videoCodec = videoCodec,
            videoWidth = width,
            videoHeight = height,
            hasAudioStream = hasAudioTrack || ext in setOf("mp3", "opus", "wav", "m4a", "ogg"),
            audioCodec = inferredAudioCodec,
            audioSampleRate = sampleRate,
            audioBitDepth = bitDepth,
            audioBitrateBps = bitrateBps,
            hasSubtitleStream = hasSubtitles,
        )
    }.getOrNull()
}
