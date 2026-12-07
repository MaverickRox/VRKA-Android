package com.mvrk.vrka

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ResumeCredentialBundle(
    val jobId: String,
    val mediaUrl: String,
    val pageUrl: String,
    val mediaKind: String,
    val headers: Map<String, String> = emptyMap(),
    val scopedTransferHeaders: Map<String, String> = emptyMap(),
    val etag: String? = null,
    val lastModified: String? = null,
    val contentLength: Long? = null,
    val expiryEpochSeconds: Long? = null,
    val overlapSha256: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val fromBrowserFallback: Boolean = false,
    val pageTitle: String = "",
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
        if ((nowMillis - createdAt) > ResumeCredentialStore.DEFAULT_TTL_MILLIS) return true
        val expSec = expiryEpochSeconds ?: return false
        return (expSec - (nowMillis / 1000L)) <= 30L
    }
}

internal interface ResumeCipherProvider {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
}

internal class AndroidKeyStoreResumeCipher(
    private val keyAlias: String = KEY_ALIAS,
) : ResumeCipherProvider {
    private val random = SecureRandom()

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        require(iv.size == IV_LENGTH_BYTES) { "Unexpected GCM IV size: ${iv.size}" }
        val sealed = cipher.doFinal(plaintext)
        return ByteArray(1 + IV_LENGTH_BYTES + sealed.size).apply {
            this[0] = FORMAT_VERSION
            System.arraycopy(iv, 0, this, 1, IV_LENGTH_BYTES)
            System.arraycopy(sealed, 0, this, 1 + IV_LENGTH_BYTES, sealed.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size > 1 + IV_LENGTH_BYTES && ciphertext[0] == FORMAT_VERSION) {
            "Malformed encrypted resume credential payload"
        }
        val iv = ciphertext.copyOfRange(1, 1 + IV_LENGTH_BYTES)
        val payload = ciphertext.copyOfRange(1 + IV_LENGTH_BYTES, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(payload)
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "vrka_resume_cred_v2"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
    }
}

/**
 * Encrypted per-job store for Browser Fallback media URLs, scoped session credentials (`Cookie`,
 * `Authorization`, custom headers), HTTP validators, and 24-hour TTL expiration.
 *
 * Credentials are decrypted only in memory when preparing task-scoped HTTP transfer requests
 * and wiped immediately on completion, cancellation, or TTL expiration.
 */
internal class ResumeCredentialStore(
    private val storeDir: File,
    private val cipherProvider: ResumeCipherProvider = AndroidKeyStoreResumeCipher(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        storeDir = File(context.noBackupFilesDir ?: context.filesDir, DIR_NAME),
    )

    private val lock = Any()

    fun save(bundle: ResumeCredentialBundle): Boolean = synchronized(lock) {
        runCatching {
            val file = fileForJob(bundle.jobId)
            file.parentFile?.mkdirs()
            val payload = encodeJson(bundle).toByteArray(Charsets.UTF_8)
            val encrypted = cipherProvider.encrypt(payload)
            file.writeBytes(encrypted)
            true
        }.getOrDefault(false)
    }

    fun load(jobId: String): ResumeCredentialBundle? = synchronized(lock) {
        val file = runCatching { fileForJob(jobId) }.getOrNull() ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        val decoded = runCatching {
            val plaintext = cipherProvider.decrypt(file.readBytes())
            decodeJson(String(plaintext, Charsets.UTF_8))
        }.getOrNull()
        if (decoded == null || decoded.jobId != jobId) {
            runCatching { file.delete() }
            return@synchronized null
        }
        val now = clock()
        if ((now - decoded.createdAt) > DEFAULT_TTL_MILLIS) {
            runCatching { file.delete() }
            return@synchronized null
        }
        decoded
    }

    fun delete(jobId: String) = synchronized(lock) {
        runCatching {
            val file = fileForJob(jobId)
            if (file.exists()) file.delete()
        }
        Unit
    }

    fun pruneExpired() = synchronized(lock) {
        if (!storeDir.isDirectory) return@synchronized
        val now = clock()
        storeDir.listFiles { f -> f.isFile && f.name.endsWith(".enc") }?.forEach { file ->
            val jobId = file.name.removeSuffix(".enc")
            val loaded = runCatching {
                decodeJson(String(cipherProvider.decrypt(file.readBytes()), Charsets.UTF_8))
            }.getOrNull()
            if (loaded == null || loaded.jobId != jobId || (now - loaded.createdAt) > DEFAULT_TTL_MILLIS) {
                runCatching { file.delete() }
            }
        }
    }

    private fun fileForJob(jobId: String): File {
        val safeId = PathGuards.requireUuid(jobId, "jobId")
        return PathGuards.requireInside(storeDir, File(storeDir, "$safeId.enc"))
    }

    private fun encodeJson(bundle: ResumeCredentialBundle): String = JSONObject().apply {
        put("jobId", bundle.jobId)
        put("mediaUrl", bundle.mediaUrl)
        put("pageUrl", bundle.pageUrl)
        put("mediaKind", bundle.mediaKind)
        put("headers", JSONObject().apply { bundle.headers.forEach { (k, v) -> put(k, v) } })
        put("scopedTransferHeaders", JSONObject().apply { bundle.scopedTransferHeaders.forEach { (k, v) -> put(k, v) } })
        bundle.etag?.let { put("etag", it) }
        bundle.lastModified?.let { put("lastModified", it) }
        bundle.contentLength?.let { put("contentLength", it) }
        bundle.expiryEpochSeconds?.let { put("expiryEpochSeconds", it) }
        bundle.overlapSha256?.let { put("overlapSha256", it) }
        put("createdAt", bundle.createdAt)
        put("fromBrowserFallback", bundle.fromBrowserFallback)
        if (bundle.pageTitle.isNotBlank()) put("pageTitle", bundle.pageTitle)
    }.toString()

    private fun decodeJson(raw: String): ResumeCredentialBundle {
        val obj = JSONObject(raw)
        return ResumeCredentialBundle(
            jobId = obj.getString("jobId"),
            mediaUrl = obj.getString("mediaUrl"),
            pageUrl = obj.optString("pageUrl"),
            mediaKind = obj.optString("mediaKind", "direct"),
            headers = readStringMap(obj.optJSONObject("headers")),
            scopedTransferHeaders = readStringMap(obj.optJSONObject("scopedTransferHeaders")),
            etag = obj.optString("etag").takeIf { it.isNotBlank() },
            lastModified = obj.optString("lastModified").takeIf { it.isNotBlank() },
            contentLength = if (obj.has("contentLength")) obj.getLong("contentLength") else null,
            expiryEpochSeconds = if (obj.has("expiryEpochSeconds")) obj.getLong("expiryEpochSeconds") else null,
            overlapSha256 = obj.optString("overlapSha256").takeIf { it.isNotBlank() },
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            fromBrowserFallback = obj.optBoolean("fromBrowserFallback", false),
            pageTitle = GeckoMediaBridge.sanitizeTextField(
                obj.optString("pageTitle"),
                GeckoMediaBridge.MAX_TITLE_CHARS,
            ),
        )
    }

    private fun readStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val result = linkedMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            result[k] = obj.optString(k)
        }
        return result
    }

    companion object {
        private const val DIR_NAME = "resume_credentials"
        const val DEFAULT_TTL_MILLIS: Long = 24L * 60L * 60L * 1000L
    }
}
