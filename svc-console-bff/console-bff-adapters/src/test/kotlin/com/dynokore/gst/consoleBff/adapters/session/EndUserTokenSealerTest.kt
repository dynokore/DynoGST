package com.dynokore.gst.consoleBff.adapters.session

import com.dynokore.gst.consoleBff.application.session.EndUserTokenKeys
import com.dynokore.gst.consoleBff.application.session.KeyRef
import com.dynokore.gst.consoleBff.application.session.StoredEndUserToken
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant

/** INV-AC-31674: the sealer on its own, without a database. */
class EndUserTokenSealerTest {
    class Keys(
        var current: KeyRef = KeyRef("k1", ByteArray(32) { 1 }),
    ) : EndUserTokenKeys {
        val byId = mutableMapOf("k1" to ByteArray(32) { 1 }, "k2" to ByteArray(32) { 2 })
        var throwing = false

        override fun current(): KeyRef = current

        override fun byId(id: String): ByteArray? {
            check(!throwing) { "key source down" }
            return byId[id]
        }
    }

    private val keys = Keys()
    private val tenant = "22222222-2222-2222-2222-222222222222"
    private val h = "a".repeat(64)

    private fun sealer(max: Int = EndUserTokenSealer.DEFAULT_MAX_CIPHERTEXT_BYTES) = EndUserTokenSealer(keys, max)

    private fun tokenForSealed(size: Int) =
        "t".repeat(size - EndUserTokenSealer.NONCE_BYTES - EndUserTokenSealer.TAG_BYTES)

    private fun contains(
        hay: ByteArray,
        needle: ByteArray,
    ): Boolean = (0..hay.size - needle.size).any { i -> needle.indices.all { hay[i + it] == needle[it] } }

    @Test
    fun `INV-AC-31674 the sealed bytes neither equal nor contain the token and two seals differ`() {
        val token = "eyJ-end-user-token-31675"
        val a = sealer().seal(h, tenant, "u1", token)
        val b = sealer().seal(h, tenant, "u1", token)
        (a.bytes.contentEquals(token.toByteArray())) shouldBe false
        contains(a.bytes, token.toByteArray()) shouldBe false
        (a.bytes.contentEquals(b.bytes)) shouldBe false
        (a.bytes.copyOfRange(0, 12).contentEquals(b.bytes.copyOfRange(0, 12))) shouldBe false
        a.bytes.size shouldBe 12 + token.length + 16
        sealer().open(h, tenant, "u1", a.keyId, a.bytes) shouldBe token
    }

    @Test
    fun `INV-AC-31674 the associated data binds the row the tenant and the subject`() {
        val s = sealer().seal(h, tenant, "u1", "tok")
        sealer().open("b".repeat(64), tenant, "u1", s.keyId, s.bytes) shouldBe null
        sealer().open(h, "33333333-3333-3333-3333-333333333333", "u1", s.keyId, s.bytes) shouldBe null
        sealer().open(h, tenant, "u2", s.keyId, s.bytes) shouldBe null
        sealer().open(h, tenant, "u1", s.keyId, s.bytes) shouldBe "tok"
    }

    @Test
    fun `INV-AC-31674 the default cap equals 16384 and a sealed form of 16384 is accepted and 16385 refused`() {
        EndUserTokenSealer.DEFAULT_MAX_CIPHERTEXT_BYTES shouldBe 16384
        sealer().seal(h, tenant, "u", tokenForSealed(16384)).bytes.size shouldBe 16384
        val refused = runCatching { sealer().seal(h, tenant, "u", tokenForSealed(16385)) }.exceptionOrNull()
        (refused is IllegalArgumentException) shouldBe true
        (refused!!.message!!.contains("t".repeat(20))) shouldBe false
    }

    @Test
    fun `INV-AC-31674 with maxCiphertextBytes 100 a sealed form of 100 is accepted and 101 refused`() {
        sealer(100).seal(h, tenant, "u", tokenForSealed(100)).bytes.size shouldBe 100
        (runCatching { sealer(100).seal(h, tenant, "u", tokenForSealed(101)) }.exceptionOrNull() != null) shouldBe true
    }

    @Test
    fun `INV-AC-31674 maxCiphertextBytes of 63 16385 0 and minus 1 fails construction naming the parameter`() {
        for (bad in listOf(63, 16385, 0, -1)) {
            val e = runCatching { EndUserTokenSealer(keys, bad) }.exceptionOrNull()
            (e is IllegalArgumentException) shouldBe true
            (e!!.message!!.contains("maxCiphertextBytes")) shouldBe true
        }
        sealer(64).maxCiphertextBytes shouldBe 64
    }

    @Test
    fun `INV-AC-31674 a changed byte an unknown key id and a key source that throws read as absent`() {
        val s = sealer().seal(h, tenant, "u1", "tok")
        val changed = s.bytes.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        sealer().open(h, tenant, "u1", s.keyId, changed) shouldBe null
        sealer().open(h, tenant, "u1", "unknown", s.bytes) shouldBe null
        keys.throwing = true
        sealer().open(h, tenant, "u1", s.keyId, s.bytes) shouldBe null
    }

    @Test
    fun `INV-AC-31674 toString of the holder the key reference and the sealed value holds no token and no key byte`() {
        val token = "REDACT-ME-31675"
        val text = StoredEndUserToken(tenant, "u1", token, Instant.EPOCH).toString()
        (text.contains(token)) shouldBe false
        text.contains("redacted") shouldBe true
        val key = KeyRef("k9", ByteArray(32) { 0x41 })
        (key.toString().contains("AAAA")) shouldBe false
        (key.toString().contains("65")) shouldBe false
        key.toString().contains("redacted") shouldBe true
        sealer().seal(h, tenant, "u1", token).toString().contains(token) shouldBe false
    }
}
