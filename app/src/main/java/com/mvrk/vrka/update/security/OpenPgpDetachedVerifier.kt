package com.mvrk.vrka.update.security

import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openpgp.PGPCompressedData
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureList
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider
import org.bouncycastle.util.encoders.Hex
import java.security.Provider
import java.security.Security

internal class OpenPgpVerificationException(
    message: String,
    cause: Throwable? = null,
) : SecurityException(message, cause)

/**
 * Shared OpenPGP detached-signature policy verifier used by both the VRKA app-update
 * verifier ([ReleaseManifestVerifier]) and native component updater ([com.mvrk.vrka.SecureComponentUpdater])
 * (`SEC-07`).
 *
 * Enforces:
 * - Strict single [PGPSignatureList] with no trailing/ambiguous packets
 * - Exactly 1 [PGPSignature] of type `BINARY_DOCUMENT` (`0x00`)
 * - Key ID and mandatory hashed-subpacket `IssuerFingerprint` match against trusted key
 * - SHA-256 / SHA-384 / SHA-512 hash algorithms only (rejects SHA-1/weak hashes)
 * - RSA signature key algorithms only
 * - Signature creation skew guard, signature expiration, key expiration, and key revocation
 */
internal object OpenPgpDetachedVerifier {

    private const val MAX_FUTURE_CLOCK_SKEW_MS = 12L * 3600L * 1000L

    private val ALLOWED_HASH_ALGORITHMS = setOf(
        HashAlgorithmTags.SHA256,
        HashAlgorithmTags.SHA384,
        HashAlgorithmTags.SHA512,
    )

    private val ALLOWED_KEY_ALGORITHMS = setOf(
        PublicKeyAlgorithmTags.RSA_GENERAL,
        PublicKeyAlgorithmTags.RSA_SIGN,
    )

    private val bundledBouncyCastleProvider: Provider by lazy {
        BouncyCastleProvider()
    }

    fun ensureBouncyCastleProvider(): Provider {
        val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (existing == null) {
            Security.addProvider(bundledBouncyCastleProvider)
        }
        return bundledBouncyCastleProvider
    }

    fun verify(
        dataBytes: ByteArray,
        signatureBytes: ByteArray,
        publicKey: PGPPublicKey,
        currentTimeMillis: Long = System.currentTimeMillis(),
        throwOnVerificationMismatch: Boolean = true,
        enforceCreationNotInFuture: Boolean = true,
    ): Boolean {
        if (signatureBytes.isEmpty()) {
            throw OpenPgpVerificationException("Detached OpenPGP signature payload is empty")
        }
        val provider = ensureBouncyCastleProvider()
        val pgpFact = try {
            val decoder = PGPUtil.getDecoderStream(signatureBytes.inputStream())
            PGPObjectFactory(decoder, JcaKeyFingerprintCalculator().setProvider(provider))
        } catch (e: Exception) {
            throw OpenPgpVerificationException("Unable to decode OpenPGP signature stream", e)
        }

        val obj = try {
            pgpFact.nextObject() ?: throw OpenPgpVerificationException("Empty OpenPGP signature packet")
        } catch (e: Exception) {
            if (e is OpenPgpVerificationException) throw e
            throw OpenPgpVerificationException("Failed to read OpenPGP signature packet: ${e.message}", e)
        }

        val sigList = when (obj) {
            is PGPSignatureList -> obj
            is PGPCompressedData -> {
                val compFact = try {
                    PGPObjectFactory(obj.dataStream, JcaKeyFingerprintCalculator().setProvider(provider))
                } catch (e: Exception) {
                    throw OpenPgpVerificationException("Failed to decode compressed OpenPGP data", e)
                }
                val compObj = try {
                    compFact.nextObject()
                } catch (e: Exception) {
                    throw OpenPgpVerificationException("Failed to read compressed OpenPGP signature", e)
                }
                val list = compObj as? PGPSignatureList
                    ?: throw OpenPgpVerificationException("Compressed packet does not contain signature list")
                if (try { compFact.nextObject() } catch (_: Exception) { null } != null) {
                    throw OpenPgpVerificationException("Unexpected trailing OpenPGP packet inside compressed signature")
                }
                list
            }
            else -> throw OpenPgpVerificationException("Unsupported OpenPGP object type: ${obj.javaClass.name}")
        }

        val trailingObj = try {
            pgpFact.nextObject()
        } catch (e: Exception) {
            throw OpenPgpVerificationException("Malformed trailing OpenPGP object after detached signature", e)
        }
        if (trailingObj != null) {
            throw OpenPgpVerificationException("Unexpected trailing OpenPGP object after detached signature")
        }

        if (sigList.isEmpty) {
            throw OpenPgpVerificationException("Signature list contains no signatures")
        }
        if (sigList.size() != 1) {
            throw OpenPgpVerificationException(
                "Detached signature must contain exactly one OpenPGP signature (found ${sigList.size()})",
            )
        }

        val signature = sigList.get(0)

        if (signature.signatureType != PGPSignature.BINARY_DOCUMENT) {
            throw OpenPgpVerificationException(
                "Detached signature must have binary document type (0x00), found 0x${signature.signatureType.toString(16)}",
            )
        }

        if (signature.keyID != publicKey.keyID) {
            val sigKeyId = java.lang.Long.toHexString(signature.keyID).uppercase()
            val trustedKeyId = java.lang.Long.toHexString(publicKey.keyID).uppercase()
            throw OpenPgpVerificationException(
                "Signature key ID 0x$sigKeyId does not match trusted key ID 0x$trustedKeyId",
            )
        }

        if (signature.hashAlgorithm !in ALLOWED_HASH_ALGORITHMS) {
            throw OpenPgpVerificationException(
                "Insecure hash algorithm rejected for release signature (tag: ${signature.hashAlgorithm})",
            )
        }

        if (signature.keyAlgorithm !in ALLOWED_KEY_ALGORITHMS) {
            throw OpenPgpVerificationException("Non-RSA signature key algorithm rejected: ${signature.keyAlgorithm}")
        }

        // Issuer fingerprint must come strictly from hashed subpackets (unhashed subpackets can be forged).
        val trustedFp = Hex.toHexString(publicKey.fingerprint).uppercase()
        val issuerFpSubpacket = signature.hashedSubPackets?.issuerFingerprint
            ?: throw OpenPgpVerificationException(
                "Mandatory issuer fingerprint subpacket missing from the hashed signature subpackets",
            )
        val subpacketFp = Hex.toHexString(issuerFpSubpacket.fingerprint).uppercase()
        if (subpacketFp != trustedFp) {
            throw OpenPgpVerificationException(
                "Signature issuer fingerprint ($subpacketFp) does not match trusted key fingerprint ($trustedFp)",
            )
        }

        val sigCreationTime = signature.creationTime?.time ?: 0L
        if (sigCreationTime <= 0L) {
            throw OpenPgpVerificationException("OpenPGP signature is missing creation timestamp")
        }
        if (enforceCreationNotInFuture && sigCreationTime > currentTimeMillis + MAX_FUTURE_CLOCK_SKEW_MS) {
            throw OpenPgpVerificationException("OpenPGP signature creation time is in the future")
        }

        val sigExpirationSec = signature.hashedSubPackets?.signatureExpirationTime ?: 0L
        if (sigExpirationSec > 0L) {
            val expirationMillis = sigCreationTime + (sigExpirationSec * 1000L)
            if (currentTimeMillis > expirationMillis) {
                throw OpenPgpVerificationException("OpenPGP release signature has expired")
            }
        }

        if (publicKey.hasRevocation()) {
            throw OpenPgpVerificationException("OpenPGP signing key has been revoked")
        }
        val validSeconds = publicKey.validSeconds
        if (validSeconds > 0L) {
            val keyCreationTime = publicKey.creationTime.time
            val keyExpirationMillis = keyCreationTime + (validSeconds * 1000L)
            if (currentTimeMillis > keyExpirationMillis) {
                throw OpenPgpVerificationException("OpenPGP release signing key has expired")
            }
        }

        val verifierProvider = JcaPGPContentVerifierBuilderProvider().setProvider(provider)
        val verified = try {
            signature.init(verifierProvider, publicKey)
            signature.update(dataBytes)
            signature.verify()
        } catch (e: Exception) {
            throw OpenPgpVerificationException("Cryptographic verification failed: ${e.message}", e)
        }

        if (!verified) {
            if (throwOnVerificationMismatch) {
                throw OpenPgpVerificationException("OpenPGP detached signature verification failed (invalid signature)")
            }
            return false
        }
        return true
    }
}
