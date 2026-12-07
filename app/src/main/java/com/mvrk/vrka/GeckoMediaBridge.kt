package com.mvrk.vrka

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.WebExtension
import java.util.UUID

class GeckoMediaBridge : WebExtension.MessageDelegate, WebExtension.PortDelegate {

    private val _candidates = MutableStateFlow<List<MediaStreamCandidate>>(emptyList())
    val candidates: StateFlow<List<MediaStreamCandidate>> = _candidates.asStateFlow()

    private val _challengeSignal = MutableStateFlow<ChallengeSignal?>(null)
    val challengeSignal: StateFlow<ChallengeSignal?> = _challengeSignal.asStateFlow()

    private var activePort: WebExtension.Port? = null
    private val seenUrls = mutableSetOf<String>()

    override fun onMessage(
        nativeApp: String,
        message: Any,
        sender: WebExtension.MessageSender
    ): GeckoResult<Any>? {
        val senderExtension: WebExtension? = sender.webExtension
        if (nativeApp != EXPECTED_NATIVE_APP || !isTrustedSender(sender)) {
            Log.w(
                TAG,
                "Rejected native message from untrusted sender: app=$nativeApp ext=${senderExtension?.id} env=${sender.environmentType}",
            )
            return GeckoResult.fromValue(JSONObject().put("status", "rejected"))
        }
        Log.d(TAG, "onMessage received from $nativeApp")
        handlePayload(message)
        val response = JSONObject().put("status", "ok")
        return GeckoResult.fromValue(response)
    }

    override fun onConnect(port: WebExtension.Port) {
        val portSenderExt: WebExtension? = port.sender.webExtension
        if (port.name != EXPECTED_NATIVE_APP || !isTrustedSender(port.sender)) {
            Log.w(
                TAG,
                "Rejected native port from untrusted sender: port=${port.name} ext=${portSenderExt?.id} env=${port.sender.environmentType}",
            )
            runCatching { port.disconnect() }
            return
        }
        Log.d(TAG, "Media detector extension port connected")
        activePort = port
        port.setDelegate(this)
    }

    override fun onPortMessage(message: Any, port: WebExtension.Port) {
        val portSenderExt: WebExtension? = port.sender.webExtension
        if (port.name != EXPECTED_NATIVE_APP || !isTrustedSender(port.sender)) {
            Log.w(TAG, "Rejected port message from untrusted sender: port=${port.name} ext=${portSenderExt?.id}")
            runCatching { port.disconnect() }
            return
        }
        handlePayload(message)
    }

    internal fun isTrustedSender(sender: WebExtension.MessageSender?): Boolean {
        val ext: WebExtension? = sender?.webExtension
        return sender != null &&
            ext?.id == GeckoRuntimeManager.MEDIA_DETECTOR_ID &&
            sender.environmentType == WebExtension.MessageSender.ENV_TYPE_EXTENSION
    }

    override fun onDisconnect(port: WebExtension.Port) {
        Log.d(TAG, "Media detector extension port disconnected")
        if (activePort == port) {
            activePort = null
        }
    }

    private fun handlePayload(message: Any) {
        try {
            val json = when (message) {
                is JSONObject -> message
                is String -> JSONObject(message)
                else -> {
                    val str = message.toString()
                    if (str.startsWith("{")) JSONObject(str) else null
                }
            } ?: return

            val type = json.optString("type")
            if (type == "CHALLENGE_DETECTED") {
                val challengeObj = json.optJSONObject("challenge") ?: json
                val challengeUrl = sanitizeUrlField(challengeObj.optString("url"))
                val tabId = challengeObj.optInt("tabId", -1)
                val statusCode = challengeObj.optInt("statusCode", 0)
                val reason = sanitizeTextField(challengeObj.optString("reason", "challenge_detected"), MAX_REASON_CHARS)
                    .ifBlank { "challenge_detected" }
                if (challengeObj.optString("url").isNotBlank() && challengeUrl.isEmpty()) return
                _challengeSignal.value = ChallengeSignal(
                    url = challengeUrl,
                    tabId = tabId,
                    statusCode = statusCode,
                    reason = reason,
                )
                return
            }
            if (type == "MEDIA_DETECTED") {
                val candidateObj = json.optJSONObject("candidate") ?: return
                val url = candidateObj.optString("url").trim()
                if (url.length > MAX_URL_LENGTH || !CustomCommandPolicy.isHttpUrl(url)) return

                val pageUrl = sanitizeUrlField(candidateObj.optString("pageUrl"))
                val title = sanitizeTextField(candidateObj.optString("title"), MAX_TITLE_CHARS)
                val kind = sanitizeTextField(candidateObj.optString("kind", "Video"), MAX_KIND_CHARS).ifBlank { "Video" }
                val resolution = sanitizeTextField(candidateObj.optString("resolution"), MAX_RESOLUTION_CHARS)
                val mimeType = sanitizeTextField(candidateObj.optString("mimeType"), MAX_MIME_CHARS)
                val source = sanitizeTextField(candidateObj.optString("source", "network"), MAX_SOURCE_CHARS).ifBlank { "network" }
                val nuisanceScore = candidateObj.optInt("nuisanceScore", 0)
                val isNuisance = nuisanceScore > 0
                val userStarted = if (candidateObj.has("userStarted")) {
                    candidateObj.optBoolean("userStarted")
                } else {
                    !isNuisance
                }
                val primaryPlayer = if (candidateObj.has("primaryPlayer")) {
                    candidateObj.optBoolean("primaryPlayer")
                } else {
                    !isNuisance
                }
                val playing = if (candidateObj.has("playing")) {
                    candidateObj.optBoolean("playing")
                } else if (!isNuisance) {
                    true
                } else null
                val width = if (candidateObj.has("width")) candidateObj.optInt("width").takeIf { it > 0 } else null
                val height = if (candidateObj.has("height")) candidateObj.optInt("height").takeIf { it > 0 } else null
                val durationSeconds = if (candidateObj.has("duration")) candidateObj.optDouble("duration").takeIf { it > 0 } else null

                val headersMap = mutableMapOf<String, String>()
                var withheldHeaderCount = 0
                val headersObj = candidateObj.optJSONObject("headers")
                if (headersObj != null) {
                    val keys = headersObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = headersObj.optString(key)
                        val trimmedName = key.trim()
                        if (HeaderValidation.isPlaceholderOrBlankValue(value)) {
                            if (value.trim().equals(HeaderValidation.REDACTED_PLACEHOLDER, ignoreCase = true)) {
                                withheldHeaderCount += 1
                            }
                            continue
                        }
                        if (!HeaderValidation.isAllowedSessionHeader(trimmedName)) {
                            if (HeaderValidation.isSensitiveHeader(trimmedName) ||
                                trimmedName.startsWith("x-", ignoreCase = true)
                            ) {
                                withheldHeaderCount += 1
                            }
                            continue
                        }
                        if (value.length <= 8192 &&
                            HeaderValidation.isValidHeaderName(trimmedName) &&
                            HeaderValidation.validateHeaderValue(value) is HeaderValidationResult.Valid &&
                            headersMap.size < 32
                        ) {
                            headersMap[HeaderValidation.canonicalHeaderName(trimmedName)] = value.trim()
                        }
                    }
                }

                val candidate = MediaStreamCandidate(
                    id = UUID.randomUUID().toString(),
                    url = url,
                    pageUrl = pageUrl,
                    title = title,
                    kind = kind,
                    resolution = resolution,
                    mimeType = mimeType,
                    headers = headersMap,
                    source = source,
                    userStarted = userStarted,
                    primaryPlayer = primaryPlayer,
                    playing = playing,
                    width = width,
                    height = height,
                    durationSeconds = durationSeconds,
                    nuisanceScore = nuisanceScore,
                    withheldHeaderCount = withheldHeaderCount,
                )

                val host = runCatching { java.net.URI(candidate.url).host }.getOrNull().orEmpty()
                Log.i(TAG, "Discovered media candidate: ${candidate.kind} (userStarted=$userStarted, primary=$primaryPlayer, host=$host)")

                synchronized(seenUrls) {
                    val isNewUrl = seenUrls.add(url)
                    if (seenUrls.size > MAX_SEEN_URLS) {
                        seenUrls.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
                    }
                    val currentList = _candidates.value
                    val existingIndex = currentList.indexOfFirst { it.url == url }
                    if (!isNewUrl && existingIndex >= 0) {
                        val existing = currentList[existingIndex]
                        if (existing.title == candidate.title &&
                            existing.mimeType == candidate.mimeType &&
                            existing.resolution == candidate.resolution &&
                            existing.userStarted == (candidate.userStarted || existing.userStarted) &&
                            existing.headers == (existing.headers + candidate.headers)
                        ) {
                            return
                        }
                    }
                    val updatedCandidate = if (existingIndex >= 0) {
                        val existing = currentList[existingIndex]
                        candidate.copy(
                            id = UUID.randomUUID().toString(),
                            pageUrl = pageUrl.ifBlank { existing.pageUrl },
                            title = title.ifBlank { existing.title },
                            mimeType = mimeType.ifBlank { existing.mimeType },
                            resolution = resolution.ifBlank { existing.resolution },
                            userStarted = userStarted || existing.userStarted,
                            primaryPlayer = primaryPlayer || existing.primaryPlayer,
                            playing = playing ?: existing.playing,
                            width = width ?: existing.width,
                            height = height ?: existing.height,
                            durationSeconds = durationSeconds ?: existing.durationSeconds,
                            nuisanceScore = maxOf(nuisanceScore, existing.nuisanceScore),
                            headers = HeaderValidation.sanitizeHeaders(existing.headers + headersMap),
                            withheldHeaderCount = maxOf(withheldHeaderCount, existing.withheldHeaderCount),
                        )
                    } else {
                        candidate
                    }

                    _candidates.value = if (existingIndex >= 0) {
                        currentList.toMutableList().apply { set(existingIndex, updatedCandidate) }
                    } else {
                        (currentList + updatedCandidate).takeLast(50)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling media detector payload (${e.javaClass.simpleName})")
        }
    }

    fun clear() {
        synchronized(seenUrls) {
            seenUrls.clear()
            _candidates.value = emptyList()
        }
        _challengeSignal.value = null
    }

    fun clearChallengeSignal() {
        _challengeSignal.value = null
    }

    companion object {
        private const val TAG = "VRKA-MediaBridge"
        internal const val EXPECTED_NATIVE_APP = "browser"
        const val MAX_URL_LENGTH = 8 * 1024
        const val MAX_TITLE_CHARS = 512
        const val MAX_KIND_CHARS = 32
        const val MAX_RESOLUTION_CHARS = 32
        const val MAX_MIME_CHARS = 128
        const val MAX_SOURCE_CHARS = 32
        private const val MAX_REASON_CHARS = 128
        private const val MAX_SEEN_URLS = 500

        internal fun sanitizeTextField(raw: String, maxChars: Int): String {
            if (raw.isEmpty() || maxChars <= 0) return ""
            val sb = StringBuilder(minOf(raw.length, maxChars))
            for (ch in raw) {
                if (sb.length >= maxChars) break
                val code = ch.code
                val isLineBreak = ch == '\r' || ch == '\n' || ch == '\t'
                val isProhibitedControl = (code in 0x00..0x1F && !isLineBreak) || code == 0x7F || code in 0x80..0x9F
                if (isProhibitedControl) continue
                sb.append(if (isLineBreak) ' ' else ch)
            }
            return sb.toString().trim().take(maxChars)
        }

        internal fun sanitizeUrlField(raw: String): String {
            if (raw.length > MAX_URL_LENGTH) return ""
            val cleaned = sanitizeTextField(raw, MAX_URL_LENGTH)
            if (cleaned.isEmpty() || cleaned.length > MAX_URL_LENGTH) return ""
            return if (CustomCommandPolicy.isHttpUrl(cleaned)) cleaned else ""
        }
    }
}

data class ChallengeSignal(
    val url: String = "",
    val tabId: Int = -1,
    val statusCode: Int = 0,
    val reason: String = "challenge_detected",
    val timestamp: Long = System.currentTimeMillis(),
)

data class MediaStreamCandidate(
    val id: String,
    val url: String,
    val pageUrl: String = "",
    val title: String = "",
    val kind: String = "Video", // HLS, DASH, Video, Audio
    val resolution: String = "", // e.g. "1920x1080", "1080p"
    val mimeType: String = "",
    val headers: Map<String, String> = emptyMap(),
    val source: String = "network", // network, dom, playlist
    val userStarted: Boolean = false,
    val primaryPlayer: Boolean = false,
    val playing: Boolean? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationSeconds: Double? = null,
    val nuisanceScore: Int = 0,
    val withheldHeaderCount: Int = 0,
    val timestamp: Long = System.currentTimeMillis(),
) {
    val displayTitle: String
        get() = when {
            title.isNotBlank() -> title
            resolution.isNotBlank() -> "$kind ($resolution)"
            else -> "$kind Stream"
        }

    val displaySubtitle: String
        get() = when {
            url.length > 55 -> url.take(28) + "..." + url.takeLast(24)
            else -> url
        }
}
