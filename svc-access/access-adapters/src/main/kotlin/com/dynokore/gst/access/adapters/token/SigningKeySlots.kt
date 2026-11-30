package com.dynokore.gst.access.adapters.token

import com.dynokore.platform.serviceruntime.binding.SecretNotFound
import com.dynokore.platform.serviceruntime.binding.SecretRef
import com.dynokore.platform.serviceruntime.binding.SecretStore
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.RSAKey
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** The public part of the key one slot holds, with the use and slot it sits in. */
data class SlotKey(
    val use: String,
    val next: Boolean,
    val kid: String,
    val alg: String,
    val publicKey: String,
)

/**
 * INV-REQ-1101 behaviour 24 (a), (b): reads the six slots (a current and a next one for each of the machine access
 * token, the operator session and the link session) through [SecretStore], at every call, so a replaced slot needs no
 * restart. A slot that is absent is left out. A slot that cannot be read (an error, or content that is not a private
 * key of the use) is left out and logged by name and use, never with key material; it does not stop the other slots,
 * so signing with another use goes on. Names are compared by equality: a look-alike name is never read.
 */
class SigningKeySlots(
    private val store: SecretStore,
) {
    fun read(): List<SlotKey> = SLOTS.mapNotNull { read(it) }

    private fun read(slot: Slot): SlotKey? {
        val text =
            try {
                store.read(SecretRef(slot.secret)).reveal()
            } catch (_: SecretNotFound) {
                return null
            } catch (_: Exception) {
                return unreadable(slot)
            }
        return try {
            slot.parse(text)
        } catch (_: Exception) {
            unreadable(slot)
        }
    }

    private fun unreadable(slot: Slot): SlotKey? {
        log.error("slot {} of use {} cannot be read; it is left out of the publication", slot.secret, slot.use)
        return null
    }

    private class Slot(
        val use: String,
        val secret: String,
        val parse: (String) -> SlotKey,
    )

    companion object {
        const val MACHINE_ACCESS = "MACHINE_ACCESS"
        const val OPERATOR_SESSION = "OPERATOR_SESSION"
        const val LINK_SESSION = "LINK_SESSION"

        /** The use order of the items (2) and (5) of behaviour 24 (b): machine access, operator session, link. */
        val USE_ORDER: List<String> = listOf(MACHINE_ACCESS, OPERATOR_SESSION, LINK_SESSION)

        /** The next slot of the machine access token (behaviour 24 (a)). */
        const val TOKEN_NEXT_SECRET = "access/token-signing-key-next"
        private const val KID_BYTES = 8
        private val log = LoggerFactory.getLogger(SigningKeySlots::class.java)

        private fun ec(
            use: String,
            next: Boolean,
            secret: String,
        ) = Slot(use, secret) { text ->
            val key = ECKey.parse(text)
            require(key.isPrivate && key.curve == Curve.P_256)
            keyOf(use, next, "ES256", key.toECPublicKey().encoded)
        }

        private fun rsa(
            use: String,
            next: Boolean,
            secret: String,
        ) = Slot(use, secret) { text ->
            val key = RSAKey.parse(text)
            require(key.isPrivate && key.size() >= LinkSessionSigner.MIN_MODULUS_BITS)
            keyOf(use, next, "RS256", key.toRSAPublicKey().encoded)
        }

        private fun keyOf(
            use: String,
            next: Boolean,
            alg: String,
            der: ByteArray,
        ) = SlotKey(
            use,
            next,
            MessageDigest
                .getInstance("SHA-256")
                .digest(der)
                .take(KID_BYTES)
                .joinToString("") { "%02x".format(Locale.ROOT, it) },
            alg,
            Base64.getEncoder().encodeToString(der),
        )

        private val SLOTS: List<Slot> =
            listOf(
                ec(MACHINE_ACCESS, false, NimbusAccessTokenSigner.SIGNING_KEY_SECRET),
                ec(MACHINE_ACCESS, true, TOKEN_NEXT_SECRET),
                ec(OPERATOR_SESSION, false, NimbusOperatorKeys.CURRENT_SECRET),
                ec(OPERATOR_SESSION, true, NimbusOperatorKeys.NEXT_SECRET),
                rsa(LINK_SESSION, false, LinkSessionSigner.CURRENT_SECRET),
                rsa(LINK_SESSION, true, LinkSessionSigner.NEXT_SECRET),
            )
    }
}
