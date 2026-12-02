package com.dynokore.gst.consoleBff.adapters.session

import com.dynokore.gst.consoleBff.application.session.EndUserTokenKeys
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A sealed end-user token: the id of the key that sealed it and nonce, ciphertext and tag in one array. */
class SealedEndUserToken(
    val keyId: String,
    val bytes: ByteArray,
) {
    override fun toString(): String = "SealedEndUserToken(keyId=$keyId, bytes=${bytes.size})"
}

/**
 * Seals the end-user token of a console session with AES-256-GCM from the Java standard library (INV-AC-31674; NIST
 * SP 800-53 SC-28, NIST SP 800-38D). Each seal draws a fresh 96-bit random nonce (section 5.2.1.1) and prefixes it to
 * the ciphertext. The associated data is the session id hash, the tenant id and the subject, so ciphertext moved to
 * another row or tenant fails the tag. [maxCiphertextBytes] caps the sealed form (nonce, ciphertext and tag together).
 */
class EndUserTokenSealer(
    private val keys: EndUserTokenKeys,
    val maxCiphertextBytes: Int = DEFAULT_MAX_CIPHERTEXT_BYTES,
    private val random: SecureRandom = SecureRandom(),
) {
    init {
        require(maxCiphertextBytes in MIN_MAX_CIPHERTEXT_BYTES..DEFAULT_MAX_CIPHERTEXT_BYTES) {
            "maxCiphertextBytes must be a whole number from $MIN_MAX_CIPHERTEXT_BYTES to " +
                "$DEFAULT_MAX_CIPHERTEXT_BYTES but is $maxCiphertextBytes"
        }
    }

    /** Seals [token] under the current key; throws when the sealed form would exceed [maxCiphertextBytes]. */
    fun seal(
        sessionHash: String,
        tenantId: String,
        subject: String,
        token: String,
    ): SealedEndUserToken {
        val plain = token.toByteArray(Charsets.UTF_8)
        val sealedLength = NONCE_BYTES + plain.size + TAG_BYTES
        require(sealedLength <= maxCiphertextBytes) {
            "sealed end-user token of $sealedLength bytes exceeds maxCiphertextBytes $maxCiphertextBytes"
        }
        val key = keys.current()
        val nonce = ByteArray(NONCE_BYTES)
        random.nextBytes(nonce)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey(key.bytes), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(associatedData(sessionHash, tenantId, subject))
        return SealedEndUserToken(key.id, nonce + cipher.doFinal(plain))
    }

    /**
     * The token, or null for anything that is not intact: a key id the source does not offer, a key source that
     * throws, a changed byte, or another row, tenant or subject. Never throws.
     */
    fun open(
        sessionHash: String,
        tenantId: String,
        subject: String,
        keyId: String,
        sealed: ByteArray,
    ): String? =
        try {
            val keyBytes = keys.byId(keyId)
            if (keyBytes == null || sealed.size < NONCE_BYTES + TAG_BYTES || sealed.size > maxCiphertextBytes) {
                null
            } else {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    aesKey(keyBytes),
                    GCMParameterSpec(TAG_BITS, sealed.copyOfRange(0, NONCE_BYTES)),
                )
                cipher.updateAAD(associatedData(sessionHash, tenantId, subject))
                decodeStrict(cipher.doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES))
            }
        } catch (_: Exception) {
            null
        }

    private fun aesKey(bytes: ByteArray): SecretKeySpec {
        require(bytes.size == KEY_BYTES) { "the sealing key must be $KEY_BYTES bytes" }
        return SecretKeySpec(bytes, "AES")
    }

    private fun decodeStrict(plain: ByteArray): String? =
        try {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(plain))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    /** Length-prefixed parts, so no two different triples give the same bytes. */
    private fun associatedData(vararg parts: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in parts) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            out.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            out.write(bytes)
        }
        return out.toByteArray()
    }

    companion object {
        /** The default and the ceiling of [maxCiphertextBytes]. */
        const val DEFAULT_MAX_CIPHERTEXT_BYTES = 16384

        /** The floor of [maxCiphertextBytes]. */
        const val MIN_MAX_CIPHERTEXT_BYTES = 64

        /** 96 bits, the GCM nonce length of NIST SP 800-38D section 5.2.1.1. */
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        private const val TAG_BITS = TAG_BYTES * 8
        private const val KEY_BYTES = 32
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
