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
                val challengeUrl = challengeObj.optString("url").trim()
                val tabId = challengeObj.optInt("tabId", -1)
                val statusCode = challengeObj.optInt("statusCode", 0)
                val reason = challengeObj.optString("reason", "challenge_detected")
                if (challengeUrl.isNotEmpty() && !CustomCommandPolicy.isHttpUrl(challengeUrl)) return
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
                if (!CustomCommandPolicy.isHttpUrl(url)) return

                val pageUrl = candidateObj.optString("pageUrl")
                val title = candidateObj.optString("title")
                val kind = candidateObj.optString("kind", "Video")
                val resolution = candidateObj.optString("resolution")
                val mimeType = candidateObj.optString("mimeType")
                val source = candidateObj.optString("source", "network")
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
                    val currentList = _candidates.value
                    val existingIndex = currentList.indexOfFirst { it.url == url }
                    val updatedCandidate = if (existingIndex >= 0) {
                        val existing = currentList[existingIndex]
                        candidate.copy(
                            id = UUID.randomUUID().toString(),
                            userStarted = userStarted || existing.userStarted,
                            primaryPlayer = primaryPlayer || existing.primaryPlayer,
                            playing = playing ?: existing.playing,
                            width = width ?: existing.width,
                            height = height ?: existing.height,
                            durationSeconds = durationSeconds ?: existing.durationSeconds,
                            nuisanceScore = maxOf(nuisanceScore, existing.nuisanceScore),
                            headers = existing.headers + headersMap,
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
        }
        _candidates.value = emptyList()
        _challengeSignal.value = null
    }

    fun clearChallengeSignal() {
        _challengeSignal.value = null
    }

    companion object {
        private const val TAG = "VRKA-MediaBridge"
        internal const val EXPECTED_NATIVE_APP = "browser"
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
