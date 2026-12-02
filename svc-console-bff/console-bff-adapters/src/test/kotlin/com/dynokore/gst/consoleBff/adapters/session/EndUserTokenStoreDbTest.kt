package com.dynokore.gst.consoleBff.adapters.session

import com.dynokore.gst.consoleBff.adapters.ConsoleDb
import com.dynokore.gst.consoleBff.application.session.KeyRef
import com.dynokore.gst.consoleBff.application.session.StoredEndUserToken
import com.dynokore.gst.consoleBff.domain.session.SessionId
import com.dynokore.gst.consoleBff.domain.session.SessionIdHash
import com.dynokore.gst.consoleBff.domain.session.SessionIdParse
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** INV-AC-31674: the sealed end-user token in the row of a console session, on the Flyway-built database. */
class EndUserTokenStoreDbTest {
    private val connection: Connection = ConsoleDb.connect(ConsoleDb.RUNTIME, ConsoleDb.RUNTIME_PASSWORD)
    private val fakes = PlatformFakes()
    private val keys = EndUserTokenSealerTest.Keys()
    private val t0 = Instant.parse("2026-12-02T10:00:00Z")
    private val expires = t0.plusSeconds(900)
    private val tenant = "22222222-2222-2222-2222-222222222222"
    private val secret = "END-USER-TOKEN-31675-VALUE"

    private fun store(max: Int = EndUserTokenSealer.DEFAULT_MAX_CIPHERTEXT_BYTES) =
        JooqSessionStore(
            DSL.using(connection, SQLDialect.POSTGRES),
            fakes.binding,
            fakes.runner,
            endUserTokens = EndUserTokenSealer(keys, max),
        )

    private val store = store()

    @AfterEach
    fun clean() {
        ConsoleDb.superuser().use { it.createStatement().execute("truncate console_bff.console_session") }
        connection.close()
    }

    private fun hash(value: String) = SessionIdHash.of((SessionId.parse(value) as SessionIdParse.Parsed).id)

    private fun open(who: String = "p"): String = hash(store.create(tenant, who, 1, t0).cookieValue)

    private fun put(
        h: String,
        token: String = secret,
        subject: String = "user-1",
        at: Instant = expires,
    ) = store.putEndUserToken(h, StoredEndUserToken(tenant, subject, token, at))

    private fun exec(sql: String) = ConsoleDb.superuser().use { it.createStatement().execute(sql) }

    private fun <T> scalar(
        sql: String,
        h: String,
        read: (java.sql.ResultSet) -> T,
    ): T =
        ConsoleDb.superuser().use { c ->
            c.prepareStatement(sql).use {
                it.setString(1, h)
                it.executeQuery().use { rs ->
                    rs.next()
                    read(rs)
                }
            }
        }

    private fun rawCiphertext(h: String): ByteArray? =
        scalar("select end_user_token_ciphertext from console_bff.console_session where session_id_hash = ?", h) {
            it.getBytes(1)
        }

    private fun keyIdOf(h: String): String? =
        scalar("select end_user_token_key_id from console_bff.console_session where session_id_hash = ?", h) {
            it.getString(1)
        }

    private fun rows(h: String): Int =
        scalar("select count(*) from console_bff.console_session where session_id_hash = ?", h) { it.getInt(1) }

    private fun rowCount(): Int =
        ConsoleDb.superuser().use { c ->
            c.createStatement().executeQuery("select count(*) from console_bff.console_session").use {
                it.next()
                it.getInt(1)
            }
        }

    private fun contains(
        hay: ByteArray,
        needle: ByteArray,
    ): Boolean = (0..hay.size - needle.size).any { i -> needle.indices.all { hay[i + it] == needle[it] } }

    @Test
    fun `INV-AC-31674 the stored column holds ciphertext that neither equals nor contains the token`() {
        val h = open()
        put(h) shouldBe true
        val raw = rawCiphertext(h)!!
        raw.contentEquals(secret.toByteArray()) shouldBe false
        contains(raw, secret.toByteArray()) shouldBe false
        raw.size shouldBe 12 + secret.length + 16
    }

    @Test
    fun `INV-AC-31674 the read returns the token tenant subject and expiry while intact and unexpired`() {
        val h = open()
        put(h)
        val read = store.endUserTokenOf(h, t0)!!
        read.token shouldBe secret
        read.tenantId shouldBe tenant
        read.subject shouldBe "user-1"
        read.expiresAt shouldBe expires
        store.endUserTokenOf(h, expires.minusMillis(1))!!.token shouldBe secret
    }

    @Test
    fun `INV-AC-31674 a token whose expiry is not after now reads as absent and equal counts as expired`() {
        val h = open()
        put(h)
        store.endUserTokenOf(h, expires) shouldBe null
        store.endUserTokenOf(h, expires.plusSeconds(1)) shouldBe null
    }

    @Test
    fun `INV-AC-31674 a session without a token and an unknown session read as absent`() {
        store.endUserTokenOf(open(), t0) shouldBe null
        store.endUserTokenOf("f".repeat(64), t0) shouldBe null
        put("f".repeat(64)) shouldBe false
    }

    @Test
    fun `INV-AC-31674 one changed ciphertext byte reads as absent`() {
        val h = open()
        put(h)
        exec(
            "update console_bff.console_session set end_user_token_ciphertext = " +
                "set_byte(end_user_token_ciphertext, 20, get_byte(end_user_token_ciphertext, 20) # 1) " +
                "where session_id_hash = '$h'",
        )
        store.endUserTokenOf(h, t0) shouldBe null
    }

    @Test
    fun `INV-AC-31674 the ciphertext of session X written into the row of session Y reads as absent`() {
        val x = open("x")
        val y = open("y")
        put(x)
        put(y, token = "other-token")
        exec(
            "update console_bff.console_session set end_user_token_ciphertext = " +
                "(select end_user_token_ciphertext from console_bff.console_session where session_id_hash = '$x') " +
                "where session_id_hash = '$y'",
        )
        store.endUserTokenOf(y, t0) shouldBe null
        store.endUserTokenOf(x, t0)!!.token shouldBe secret
    }

    @Test
    fun `INV-AC-31674 a changed tenant column or subject column reads as absent`() {
        val h = open()
        put(h)
        exec(
            "update console_bff.console_session set end_user_token_tenant_id = " +
                "'33333333-3333-3333-3333-333333333333' where session_id_hash = '$h'",
        )
        store.endUserTokenOf(h, t0) shouldBe null
        exec(
            "update console_bff.console_session set end_user_token_tenant_id = '$tenant' " +
                "where session_id_hash = '$h'",
        )
        store.endUserTokenOf(h, t0)!!.token shouldBe secret
        exec("update console_bff.console_session set end_user_token_subject = 'user-2' where session_id_hash = '$h'")
        store.endUserTokenOf(h, t0) shouldBe null
    }

    @Test
    fun `INV-AC-31674 an unknown key id and a key source that throws read as absent without an exception`() {
        val h = open()
        put(h)
        exec("update console_bff.console_session set end_user_token_key_id = 'nope' where session_id_hash = '$h'")
        store.endUserTokenOf(h, t0) shouldBe null
        exec("update console_bff.console_session set end_user_token_key_id = 'k1' where session_id_hash = '$h'")
        store.endUserTokenOf(h, t0)!!.token shouldBe secret
        keys.throwing = true
        val result = runCatching { store.endUserTokenOf(h, t0) }
        result.exceptionOrNull() shouldBe null
        result.getOrNull() shouldBe null
    }

    @Test
    fun `INV-AC-31674 a token sealed under k1 stays readable after current is k2 while byId offers k1`() {
        val h1 = open("a")
        put(h1)
        keyIdOf(h1) shouldBe "k1"
        keys.current = KeyRef("k2", ByteArray(32) { 2 })
        val h2 = open("b")
        put(h2, token = "second-token")
        keyIdOf(h2) shouldBe "k2"
        store.endUserTokenOf(h1, t0)!!.token shouldBe secret
        store.endUserTokenOf(h2, t0)!!.token shouldBe "second-token"
        keys.byId.remove("k1")
        store.endUserTokenOf(h1, t0) shouldBe null
        store.endUserTokenOf(h2, t0)!!.token shouldBe "second-token"
    }

    @Test
    fun `INV-AC-31674 the cap on putEndUserToken stores a sealed form of 16384 and refuses 16385 with nothing stored`() {
        fun token(size: Int) = "t".repeat(size - 28)
        val h = open()
        put(h, token = token(16384)) shouldBe true
        rawCiphertext(h)!!.size shouldBe 16384
        val h2 = open("other")
        val e = runCatching { put(h2, token = token(16385)) }.exceptionOrNull()
        (e is IllegalArgumentException) shouldBe true
        (e!!.message!!.contains("tttttttttt")) shouldBe false
        rawCiphertext(h2) shouldBe null
        keyIdOf(h2) shouldBe null
    }

    @Test
    fun `INV-AC-31674 with maxCiphertextBytes 100 a sealed form of 100 is stored and 101 refused with nothing stored`() {
        val small = store(100)
        val h = open()
        small.putEndUserToken(h, StoredEndUserToken(tenant, "u", "t".repeat(72), expires)) shouldBe true
        rawCiphertext(h)!!.size shouldBe 100
        val h2 = open("other")
        val e = runCatching { small.putEndUserToken(h2, StoredEndUserToken(tenant, "u", "t".repeat(73), expires)) }
        (e.exceptionOrNull() is IllegalArgumentException) shouldBe true
        rawCiphertext(h2) shouldBe null
    }

    @Test
    fun `INV-AC-31674 deleting the session through the store and through the sweeper leaves no row and no token`() {
        val a = open("a")
        put(a)
        store.delete(a)
        rows(a) shouldBe 0
        val old = store.create(tenant, "old", 1, t0.minus(Duration.ofHours(13)))
        val oldHash = hash(old.cookieValue)
        store.touchRows(oldHash, t0)
        put(oldHash)
        val sweeper =
            SessionSweeper(
                store,
                fakes.binding,
                fakes.runner,
                Clock.fixed(t0, ZoneOffset.UTC),
                Duration.ofMinutes(30),
                Duration.ofHours(12),
            )
        sweeper.sweep() shouldBe 1
        rows(oldHash) shouldBe 0
        rowCount() shouldBe 0
        store.endUserTokenOf(oldHash, t0) shouldBe null
    }
}
