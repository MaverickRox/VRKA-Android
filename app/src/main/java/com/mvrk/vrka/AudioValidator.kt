package com.mvrk.vrka

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import java.io.File

internal data class AudioStreamInfo(
    val hasAudio: Boolean,
    val formatName: String = "",
    val codecName: String = "",
    val durationMs: Long = 0L,
    val bitrateBps: Long = 0L,
    val sampleRate: Int = 0,
    val bitDepth: Int = 0,
    val hasRealVideoStream: Boolean = false,
    val hasCoverArt: Boolean = false,
)

internal object AudioValidator {
    private val COVER_ART_IMAGE_CODECS = setOf(
        "mjpeg", "png", "webp", "bmp", "gif", "tiff", "jpeg2000", "apng",
    )

    internal fun isCoverArtStream(codecName: String, attachedPicDisposition: Int): Boolean {
        if (attachedPicDisposition == 1) return true
        return codecName.trim().lowercase() in COVER_ART_IMAGE_CODECS
    }

    internal fun parseFfprobeReport(output: String): AudioStreamInfo {
        if (output.isBlank()) return AudioStreamInfo(hasAudio = false)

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

        var primaryAudio: Map<String, String>? = null
        var hasRealVideo = false
        var hasCover = false

        for (stream in streamMaps) {
            val codecType = stream["codec_type"].orEmpty().lowercase()
            val codecName = stream["codec_name"].orEmpty()
            val attachedPic = stream["DISPOSITION:attached_pic"]?.toIntOrNull()
                ?: stream["attached_pic"]?.toIntOrNull()
                ?: 0

            when {
                codecType == "audio" || (codecType.isEmpty() && codecName.isNotBlank() && !isCoverArtStream(codecName, attachedPic)) -> {
                    if (primaryAudio == null) {
                        primaryAudio = stream
                    }
                }
                codecType == "video" -> {
                    if (isCoverArtStream(codecName, attachedPic)) {
                        hasCover = true
                    } else {
                        hasRealVideo = true
                    }
                }
                attachedPic == 1 -> {
                    hasCover = true
                }
            }
        }

        val audio = primaryAudio
        val hasAudio = audio != null && (audio["codec_type"] == "audio" || !audio["codec_name"].isNullOrBlank())
        val durationSec = (formatMap["duration"] ?: audio?.get("duration"))?.toDoubleOrNull() ?: 0.0
        val bitrate = (audio?.get("bit_rate") ?: formatMap["bit_rate"])?.toLongOrNull() ?: 0L

        return AudioStreamInfo(
            hasAudio = hasAudio,
            formatName = formatMap["format_name"].orEmpty(),
            codecName = audio?.get("codec_name").orEmpty(),
            durationMs = (durationSec * 1000).toLong(),
            bitrateBps = bitrate,
            sampleRate = audio?.get("sample_rate")?.toIntOrNull() ?: 0,
            bitDepth = audio?.get("bits_per_raw_sample")?.toIntOrNull() ?: 0,
            hasRealVideoStream = hasRealVideo,
            hasCoverArt = hasCover,
        )
    }

    fun validateAudioOutput(
        file: File,
        format: AudioFormat,
        expectedBitrateKbps: Int?,
        context: Context,
        onProcessStarted: (Process) -> Unit = {},
    ): AudioStreamInfo {
        require(file.isFile && file.length() > 0) {
            "Audio output file is missing or empty: ${file.name}"
        }

        val info = probeWithFfprobe(file, context, onProcessStarted) ?: probeWithMediaMetadataRetriever(file)

        check(info.hasAudio) {
            "Audio validation failed: Output file ${file.name} does not contain a recognized audio stream."
        }
        check(!info.hasRealVideoStream) {
            "Audio validation failed: Output file ${file.name} contains an unexpected video stream."
        }
        check(info.durationMs > 0) {
            "Audio validation failed: Output file ${file.name} duration is zero or invalid (${info.durationMs}ms)."
        }

        val ext = file.extension.lowercase()
        when (format) {
            AudioFormat.MP3 -> {
                check(ext == "mp3") {
                    "Audio validation failed: MP3 output must have .mp3 extension, got .$ext"
                }
                if (info.codecName.isNotBlank()) {
                    check(info.codecName.contains("mp3", ignoreCase = true) || info.codecName.contains("mpeg", ignoreCase = true)) {
                        "Audio validation failed: Expected MP3 codec, got ${info.codecName}"
                    }
                }
                if (expectedBitrateKbps != null && info.bitrateBps > 0) {
                    val actualKbps = info.bitrateBps / 1000
                    Log.i("VRKA", "MP3 stream validated: actual=${actualKbps}kbps, requested=${expectedBitrateKbps}kbps, duration=${info.durationMs}ms")
                }
            }
            AudioFormat.OPUS -> {
                check(ext in setOf("opus", "ogg")) {
                    "Audio validation failed: Opus output must have .opus or .ogg extension, got .$ext"
                }
                if (info.codecName.isNotBlank()) {
                    check(info.codecName.contains("opus", ignoreCase = true)) {
                        "Audio validation failed: Expected Opus codec, got ${info.codecName}"
                    }
                }
                Log.i("VRKA", "Opus stream validated: codec=${info.codecName}, duration=${info.durationMs}ms, sampleRate=${info.sampleRate}")
            }
            AudioFormat.WAV -> {
                check(ext == "wav") {
                    "Audio validation failed: WAV output must have .wav extension, got .$ext"
                }
                if (info.codecName.isNotBlank()) {
                    check(
                        info.codecName.contains("pcm", ignoreCase = true) ||
                            info.codecName.contains("wav", ignoreCase = true)
                    ) {
                        "Audio validation failed: Expected uncompressed PCM audio for WAV, got ${info.codecName}"
                    }
                }
                Log.i("VRKA", "WAV stream validated: codec=${info.codecName}, duration=${info.durationMs}ms, sampleRate=${info.sampleRate}, bitDepth=${info.bitDepth}")
            }
        }
        return info
    }

    private fun probeWithFfprobe(
        file: File,
        context: Context,
        onProcessStarted: (Process) -> Unit,
    ): AudioStreamInfo? {
        return runCatching {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val probeBin = File(nativeDir, "libffprobe.so")
            if (!probeBin.exists() || !probeBin.canExecute()) return null
            val ffmpegUsrLib = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")
            val pythonUsrLib = File(context.noBackupFilesDir, "youtubedl-android/packages/python/usr/lib")
            com.mvrk.vrka.engine.MediaAssembly.fixUsrLibSymlinks(ffmpegUsrLib)
            com.mvrk.vrka.engine.MediaAssembly.fixUsrLibSymlinks(pythonUsrLib)

            val pb = ProcessBuilder(
                probeBin.absolutePath,
                "-v", "error",
                "-show_entries", "stream=codec_type,codec_name,sample_rate,bits_per_raw_sample,bit_rate:stream_disposition=attached_pic:format=format_name,duration,bit_rate",
                file.absolutePath,
            )
            val ldPath = buildList {
                if (ffmpegUsrLib.exists()) add(ffmpegUsrLib.absolutePath)
                if (pythonUsrLib.exists()) add(pythonUsrLib.absolutePath)
                add(nativeDir)
            }.joinToString(":")
            pb.environment()["LD_LIBRARY_PATH"] = ldPath
            pb.redirectErrorStream(true)

            val process = pb.start()
            onProcessStarted(process)
            val output = com.mvrk.vrka.engine.MediaAssembly.readProcessOutput(
                process,
                timeoutMs = 10_000L,
                maxChars = 16_384,
            ) ?: return null
            if (process.exitValue() != 0) return null

            parseFfprobeReport(output)
        }.getOrNull()
    }

    private fun probeWithMediaMetadataRetriever(file: File): AudioStreamInfo {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val ext = file.extension.lowercase()
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes" ||
                ext in setOf("mp3", "opus", "wav", "m4a", "ogg")
            val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            val sampleRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
            } else 0
            val bitDepth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull() ?: 0
            } else 0

            val codecName = when {
                mime.contains("mpeg", ignoreCase = true) || mime.contains("mp3", ignoreCase = true) || ext == "mp3" -> "mp3"
                mime.contains("opus", ignoreCase = true) || ext in setOf("opus", "ogg") -> "opus"
                mime.contains("wav", ignoreCase = true) || ext == "wav" -> "pcm"
                else -> mime
            }

            AudioStreamInfo(
                hasAudio = hasAudio,
                formatName = mime,
                codecName = codecName,
                durationMs = durationMs,
                bitrateBps = bitrateBps,
                sampleRate = sampleRate,
                bitDepth = bitDepth,
            )
        } finally {
            retriever.release()
        }
    }
}
