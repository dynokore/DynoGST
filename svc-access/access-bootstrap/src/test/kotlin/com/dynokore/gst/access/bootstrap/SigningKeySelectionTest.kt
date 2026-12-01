package com.dynokore.gst.access.bootstrap

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.dynokore.gst.access.adapters.events.OperatorSessionKeysChangedOutbox
import com.dynokore.gst.access.adapters.events.PublishedKey
import com.dynokore.gst.access.adapters.persistence.JooqOperatorKeyPublication
import com.dynokore.gst.access.adapters.persistence.JooqVerificationKeyStore
import com.dynokore.gst.access.adapters.persistence.PlatformReads
import com.dynokore.gst.access.adapters.persistence.SigningKeyFacts
import com.dynokore.gst.access.adapters.persistence.SigningKeyRetirement
import com.dynokore.gst.access.adapters.token.NimbusAccessTokenSigner
import com.dynokore.gst.access.adapters.token.SigningKeySlots
import com.dynokore.gst.access.adapters.token.SlotKey
import com.dynokore.gst.access.application.keys.VerificationKeys
import com.dynokore.gst.access.application.link.LinkSessionIssuer
import com.dynokore.gst.access.application.token.SigningKeyUnavailable
import com.dynokore.gst.access.application.token.TokenSettings
import com.dynokore.gst.access.domain.revocation.KeyUse
import com.dynokore.gst.access.domain.revocation.VerificationKey
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.outboxandqueue.StagedOutboxRow
import com.dynokore.platform.serviceruntime.binding.SecretStore
import com.dynokore.platform.serviceruntime.identity.WorkloadPrincipal
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * INV-T-31020 (INV-REQ-1101 behaviour 24 (b) and (c), INV-AC-31019): the six-slot selection of the key feed, the
 * recorded retirement of a key, the refusal to sign with a retired key and the serialised publication, against a real
 * PostgreSQL, the real beans and the migrated tables. The facts are inserted with the runtime database role.
 */
@Suppress("LargeClass", "TooManyFunctions")
class SigningKeySelectionTest {
    private val mapper = JsonMapper.builder().build()
    private val t0: Instant = Instant.parse("2031-03-01T00:00:00Z")

    private val machine = SigningKeySlots.MACHINE_ACCESS
    private val operator = SigningKeySlots.OPERATOR_SESSION
    private val link = SigningKeySlots.LINK_SESSION

    private inner class Env(
        val ctx: AssertableWebApplicationContext,
        val mount: Path,
    ) {
        val dsl: DSLContext = ctx.getBean(DSLContext::class.java)
        val tenants: PlatformTenantBinding = ctx.getBean(PlatformTenantBinding::class.java)
        val tx: TransactionRunner = ctx.getBean(TransactionRunner::class.java)
        val slots: SigningKeySlots = ctx.getBean(SigningKeySlots::class.java)
        val actor: String = WorkloadPrincipal(ctx.environment.getRequiredProperty("gst.service")).value

        fun publication(outbox: OutboxWriter? = null): JooqOperatorKeyPublication {
            val events =
                if (outbox == null) {
                    ctx.getBean(OperatorSessionKeysChangedOutbox::class.java)
                } else {
                    OperatorSessionKeysChangedOutbox(outbox, mapper)
                }
            return JooqOperatorKeyPublication(dsl, tenants, tx, events, actor, slots)
        }

        fun slot(
            use: String,
            next: Boolean,
        ): SlotKey = slots.read().single { it.use == use && it.next == next }

        fun fact(
            kid: String,
            fact: String,
            at: Instant,
        ) = tenants.bindPlatform(actor) {
            tx.inTransaction {
                val table = DSL.table(DSL.name("access", "signing_key_fact"))
                dsl
                    .insertInto(table)
                    .set(DSL.field(DSL.name("id"), SQLDataType.UUID), UUID.randomUUID())
                    .set(DSL.field(DSL.name("kid"), SQLDataType.CLOB), kid)
                    .set(DSL.field(DSL.name("fact"), SQLDataType.CLOB), fact)
                    .set(DSL.field(DSL.name("fact_at"), SQLDataType.TIMESTAMPWITHTIMEZONE), at.atOffset(ZoneOffset.UTC))
                    .execute()
            }
        }

        fun retire(
            kid: String,
            firstCurrent: Instant,
            retired: Instant,
        ) {
            fact(kid, SigningKeyFacts.FIRST_CURRENT, firstCurrent)
            fact(kid, SigningKeyFacts.RETIRED, retired)
        }

        fun store(): JooqVerificationKeyStore = store(Clock.fixed(t0, ZoneOffset.UTC))

        fun store(clock: Clock) = JooqVerificationKeyStore(dsl, PlatformReads(tenants, tx, actor), slots, clock)

        /** Publishes [keys] as one call; the first is the key being signed with. */
        fun publish(vararg keys: PublishedKey): List<PublishedKey> {
            val pub = publication()
            return if (keys.first().use == link) {
                pub.publishLinkSessionKeys(keys.toList())
            } else {
                pub
                    .publish(
                        keys.map {
                            toVerification(it)
                        },
                    ).map { PublishedKey.of(it) }
            }
        }
    }

    private fun key(
        slot: SlotKey,
        at: Instant,
    ) = PublishedKey(slot.kid, slot.use, slot.alg, slot.publicKey, at, at.plus(Duration.ofHours(2)))

    private fun fake(
        use: String,
        at: Instant,
        until: Instant = at.plus(Duration.ofHours(2)),
    ): PublishedKey {
        val kid =
            "f" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(15)
        return PublishedKey(kid, use, if (use == link) "RS256" else "ES256", "MFkw-$kid", at, until)
    }

    private fun withEnv(
        tokenNext: Boolean = false,
        block: (Env) -> Unit,
    ) {
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use {
                it.execute("DELETE FROM access.verification_key")
                it.execute("DELETE FROM access.link_session_key")
                it.execute("DELETE FROM access.signing_key_fact")
            }
        }
        val mount = BoundaryFixture.mountOperator(TestSecrets.newSigningKey(), TestSecrets.newSigningKey())
        TestSecrets.replaceSigningKey(mount, TestSecrets.newSigningKey())
        if (tokenNext) {
            put(mount, "access/token-signing-key-next", TestSecrets.newSigningKey().toJSONString())
            put(mount, "access/link-session-signing-key-next", TestSecrets.newLinkKey().toJSONString())
        }
        put(mount, "access/link-session-signing-key", TestSecrets.newLinkKey().toJSONString())
        BoundaryFixture.runner(mounted = mount).run { ctx ->
            ctx.startupFailure?.let { throw it }
            block(Env(ctx, mount))
        }
    }

    private fun put(
        mount: Path,
        name: String,
        text: String,
    ) {
        val file = mount.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        file.toFile().deleteOnExit()
    }

    private fun lastRecord(): JsonNode =
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "select data::text from access.outbox where type like '%OperatorSessionKeysChanged%' " +
                            "order by seq desc limit 1",
                    ).use {
                        it.next()
                        mapper.readTree(it.getString(1))
                    }
            }
        }

    private fun kids(record: JsonNode): Set<String> {
        val out = mutableSetOf<String>()
        for (node in record["keys"]) out.add(node["kid"].asString())
        return out
    }

    private fun item(
        record: JsonNode,
        kid: String,
    ): JsonNode? = record["keys"].firstOrNull { it["kid"].asString() == kid }

    private fun count(sql: String): Int =
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use {
                    it.next()
                    it.getInt(1)
                }
            }
        }

    private fun errors(
        type: Class<*>,
        block: () -> Unit,
    ): List<String> {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(type) as Logger
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }
    }

    @Test
    fun `INV-AC-31019 a retirement fact ends a key at the earlier of its end and retirement plus 30 minutes`() =
        withEnv { env ->
            val retiredAt = t0.plus(Duration.ofMinutes(20))
            val old = fake(machine, t0)
            val short = fake(machine, t0, until = retiredAt.plus(Duration.ofMinutes(20)))
            env.publish(old)
            env.publish(short)
            env.retire(old.kid, t0, retiredAt)
            env.retire(short.kid, t0, retiredAt)
            val during = retiredAt.plus(Duration.ofMinutes(15))
            env.publish(fake(machine, during))
            val first = lastRecord()
            assertThat(item(first, old.kid)!!["validUntil"].asString())
                .isEqualTo(retiredAt.plus(SigningKeyRetirement.OVERLAP).toString())
            assertThat(item(first, short.kid)!!["validUntil"].asString()).isEqualTo(short.validUntil.toString())
            val shown = env.store(Clock.fixed(during, ZoneOffset.UTC)).all().associateBy { it.kid }
            assertThat(shown.getValue(old.kid).validUntil).isEqualTo(retiredAt.plus(SigningKeyRetirement.OVERLAP))
            assertThat(shown.getValue(short.kid).validUntil).isEqualTo(short.validUntil)
            val after = retiredAt.plus(Duration.ofMinutes(31))
            env.publish(fake(machine, after))
            assertThat(kids(lastRecord())).doesNotContain(old.kid)
            assertThat(env.store(Clock.fixed(after, ZoneOffset.UTC)).all().map { it.kid }).doesNotContain(old.kid)
        }

    @Test
    fun `INV-AC-31019 a retired key signs before 15 minutes after retirement, is refused from then, no row changes`() =
        withEnv { env ->
            val retiredAt = t0.plus(Duration.ofMinutes(20))
            val old = fake(machine, t0)
            env.publish(old)
            env.retire(old.kid, t0, retiredAt)
            val rowBefore = count("select count(*) from access.verification_key where kid = '${old.kid}'")
            val untilBefore = storedUntil(old.kid)
            val early = retiredAt.plus(Duration.ofMinutes(15)).minusSeconds(1)
            val stored = env.publish(old.copy(validFrom = early, validUntil = early.plus(Duration.ofHours(2))))
            assertThat(stored.single().kid).isEqualTo(old.kid)
            val late = retiredAt.plus(Duration.ofMinutes(15))
            val failure =
                catchThrowable {
                    env.publish(old.copy(validFrom = late, validUntil = late.plus(Duration.ofHours(2))))
                }
            assertThat(failure).isInstanceOf(SigningKeyUnavailable::class.java)
            assertThat(storedUntil(old.kid)).isEqualTo(untilBefore)
            assertThat(count("select count(*) from access.verification_key where kid = '${old.kid}'"))
                .isEqualTo(rowBefore)
        }

    private fun storedUntil(kid: String): String =
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "select valid_from::text || valid_until::text from access.verification_key where kid = '$kid'",
                    ).use {
                        it.next()
                        it.getString(1)
                    }
            }
        }

    @Test
    fun `INV-AC-31019 a second publication waits for a held one and its record holds the keys of both`() =
        withEnv { env ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val real = env.ctx.getBean(OutboxWriter::class.java)
            val holding =
                object : OutboxWriter {
                    override fun append(
                        events: List<OutboundEvent>,
                        context: EventContext,
                    ): List<Envelope> {
                        entered.countDown()
                        check(release.await(30, TimeUnit.SECONDS))
                        return real.append(events, context)
                    }

                    override fun stage(
                        events: List<OutboundEvent>,
                        context: EventContext,
                    ): List<StagedOutboxRow> = real.stage(events, context)
                }
            val first = fake(machine, t0)
            val second = fake(operator, t0)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val one = pool.submit { env.publication(holding).publish(listOf(toVerification(first))) }
                assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue()
                val two = pool.submit { env.publication().publish(listOf(toVerification(second))) }
                Thread.sleep(WAIT_MS)
                assertThat(two.isDone).describedAs("the second publication waits for the held one").isFalse()
                release.countDown()
                one.get(30, TimeUnit.SECONDS)
                two.get(30, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
            assertThat(kids(lastRecord())).contains(first.kid, second.kid)
        }

    private fun kidsOf(
        s: Map<String, SlotKey>,
        vararg names: String,
    ): Set<String> = names.map { s.getValue(it).kid }.toSet()

    private fun toVerification(k: PublishedKey) =
        VerificationKey(k.kid, k.alg, k.publicKey, k.validFrom, k.validUntil, KeyUse.valueOf(k.use))

    /** Stores the current and the next key of the three uses, each current key recorded as first current. */
    private fun sixStored(env: Env): Map<String, SlotKey> {
        val s = env.slots.read().associateBy { it.use + if (it.next) "-next" else "" }
        env.publish(key(s.getValue("$machine"), t0), key(s.getValue("$machine-next"), t0))
        env.publish(key(s.getValue("$operator"), t0), key(s.getValue("$operator-next"), t0))
        env.publish(key(s.getValue("$link"), t0), key(s.getValue("$link-next"), t0))
        listOf(machine, operator, link).forEach { env.fact(s.getValue(it).kid, SigningKeyFacts.FIRST_CURRENT, t0) }
        return s
    }

    /** Stores only the current key of the three uses, each recorded as first current. */
    private fun currentsStored(env: Env): Map<String, SlotKey> {
        val s =
            env.slots
                .read()
                .filter { !it.next }
                .associateBy { it.use }
        listOf(machine, operator, link).forEach {
            env.publish(key(s.getValue(it), t0))
            env.fact(s.getValue(it).kid, SigningKeyFacts.FIRST_CURRENT, t0)
        }
        return s
    }

    private fun caseSix(
        keepMachineNext: Boolean,
        expected: (Map<String, SlotKey>, SlotKey) -> Set<String>,
    ) = withEnv(tokenNext = true) { env ->
        val before = sixStored(env)
        TestSecrets.replaceSigningKey(env.mount, TestSecrets.newSigningKey())
        if (!keepMachineNext) Files.delete(env.mount.resolve("access/token-signing-key-next"))
        val renewed = env.slot(machine, false)
        val at = t0.plus(Duration.ofMinutes(5))
        val stored = env.publish(key(renewed, at))
        assertThat(stored.single().kid).isEqualTo(renewed.kid)
        val record = lastRecord()
        assertThat(record["keys"].size()).isEqualTo(6)
        assertThat(kids(record)).isEqualTo(expected(before, renewed))
    }

    @Test
    fun `INV-AC-31019 case six with the machine next entry removed holds the new, replaced and other next keys`() =
        caseSix(keepMachineNext = false) { s, new ->
            setOf(new.kid) + kidsOf(s, operator, link, machine, "$operator-next", "$link-next")
        }

    @Test
    fun `INV-AC-31019 case six with the machine next entry kept leaves out the link-session next key`() =
        caseSix(keepMachineNext = true) { s, new ->
            setOf(new.kid) + kidsOf(s, operator, link, machine, "$machine-next", "$operator-next")
        }

    @Test
    fun `INV-AC-31019 with seven valid keys and four retired, only the earliest retired key is left out and logged`() =
        withEnv { env ->
            val s = currentsStored(env)
            val retiredKeys = (1..4).map { fake(machine, t0) }
            retiredKeys.forEachIndexed { i, k ->
                env.publish(k)
                env.retire(k.kid, t0, t0.plus(Duration.ofMinutes(10L + i)))
            }
            val at = t0.plus(Duration.ofMinutes(20))
            val logged =
                errors(JooqOperatorKeyPublication::class.java) {
                    env.publish(key(s.getValue(machine), at))
                }
            val record = lastRecord()
            assertThat(record["keys"].size()).isEqualTo(6)
            assertThat(kids(record)).doesNotContain(retiredKeys[0].kid)
            assertThat(kids(record)).contains(s.getValue(machine).kid, s.getValue(operator).kid, s.getValue(link).kid)
            assertThat(kids(record)).containsAll(retiredKeys.drop(1).map { it.kid })
            assertThat(logged).anyMatch { retiredKeys[0].kid in it }
            assertThat(env.publish(key(s.getValue(operator), at)).single().kid).isEqualTo(s.getValue(operator).kid)
            assertThat(env.publish(key(s.getValue(link), at)).single().kid).isEqualTo(s.getValue(link).kid)
        }

    @Test
    fun `INV-AC-31019 six items of three current and three retired keys keep a newly filled next key unstored`() =
        withEnv { env ->
            val s = currentsStored(env)
            val retiredKeys = (1..3).map { fake(machine, t0) }
            retiredKeys.forEachIndexed { i, k ->
                env.publish(k)
                env.retire(k.kid, t0, t0.plus(Duration.ofMinutes(10L + i)))
            }
            val at = t0.plus(Duration.ofMinutes(20))
            val logged =
                errors(JooqOperatorKeyPublication::class.java) {
                    val next = env.slot(operator, true)
                    val stored = env.publish(key(s.getValue(operator), at), key(next, at))
                    assertThat(stored.map { it.kid }).containsExactly(s.getValue(operator).kid)
                }
            val nextKid = env.slot(operator, true).kid
            assertThat(count("select count(*) from access.verification_key where kid = '$nextKid'")).isZero()
            assertThat(logged).anyMatch { env.slot(operator, true).kid in it }
            assertThat(kids(lastRecord()))
                .containsExactlyInAnyOrder(
                    s.getValue(machine).kid,
                    s.getValue(operator).kid,
                    s.getValue(link).kid,
                    *retiredKeys.map { it.kid }.toTypedArray(),
                )
        }

    @Test
    fun `INV-AC-31019 with 11 valid machine access rows getVerificationKeys returns 10 including the current key`() =
        withEnv { env ->
            val current = env.slot(machine, false)
            env.publish(key(current, t0))
            (1..10).forEach { i -> env.publish(fake(machine, t0.plusSeconds(i.toLong()))) }
            assertThat(count("select count(*) from access.verification_key where use = 'MACHINE_ACCESS'")).isEqualTo(11)
            val clock = Clock.fixed(t0.plusSeconds(60), ZoneOffset.UTC)
            val shown = VerificationKeys(env.store(clock), clock).handle()
            assertThat(shown).hasSize(10)
            assertThat(shown.map { it.kid }).contains(current.kid)
        }

    @Test
    fun `INV-AC-31019 when the key of one use cannot be read signing with another use succeeds and nothing leaks`() =
        withEnv { env ->
            val garbage = "not-a-key-GARBAGE-MATERIAL"
            TestSecrets.writeOperatorKeyText(env.mount, garbage)
            val logged = errors(SigningKeySlots::class.java) { env.slots.read() }
            assertThat(logged).isNotEmpty()
            assertThat(logged).noneMatch { garbage in it }
            assertThat(env.slots.read().filter { it.use == operator && !it.next }).isEmpty()
            val signer = NimbusAccessTokenSigner(env.ctx.getBean(SecretStore::class.java)).open()
            val stored = env.publish(key(env.slot(machine, false), t0))
            assertThat(stored.single().kid).isEqualTo(signer.kid)
        }

    @Test
    fun `INV-AC-31019 the slot reader reads the token next slot by exact name and never a look-alike name`() =
        withEnv { env ->
            assertThat(env.slots.read().filter { it.use == machine && it.next }).isEmpty()
            put(env.mount, "access/token-signing-key-nex", TestSecrets.newSigningKey().toJSONString())
            put(env.mount, "access/token-signing-key-next2", TestSecrets.newSigningKey().toJSONString())
            assertThat(env.slots.read().filter { it.use == machine && it.next }).isEmpty()
            val next = TestSecrets.newSigningKey()
            put(env.mount, "access/token-signing-key-next", next.toJSONString())
            val read = env.slots.read().single { it.use == machine && it.next }
            assertThat(read.alg).isEqualTo("ES256")
            assertThat(env.slots.read()).hasSize(5)
        }

    @Test
    fun `INV-AC-31019 the overlap is at least the signing refusal time plus the longest token lifetime`() {
        assertThat(SigningKeyRetirement.OVERLAP).isEqualTo(Duration.ofMinutes(30))
        assertThat(SigningKeyRetirement.SIGNING_REFUSAL).isEqualTo(Duration.ofMinutes(15))
        val longest = maxOf(Duration.ofSeconds(TokenSettings.DEFAULT_LIFETIME_SECONDS), LinkSessionIssuer.MAX_LIFETIME)
        val needed = SigningKeyRetirement.SIGNING_REFUSAL.plus(longest)
        assertThat(SigningKeyRetirement.OVERLAP).isGreaterThanOrEqualTo(needed)
    }

    @Test
    fun `INV-AC-31019 the fact table is insert-only with forced row level security and unique per kid and fact`() =
        withEnv { env ->
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "select relrowsecurity, relforcerowsecurity from pg_class " +
                                "where oid = 'access.signing_key_fact'::regclass",
                        ).use {
                            it.next()
                            assertThat(it.getBoolean(1)).isTrue()
                            assertThat(it.getBoolean(2)).isTrue()
                        }

                    fun priv(
                        table: String,
                        p: String,
                    ) = st.executeQuery("select has_table_privilege('access_runtime', 'access.$table', '$p')").use {
                        it.next()
                        it.getBoolean(1)
                    }
                    listOf("signing_key_fact", "verification_key", "link_session_key").forEach { table ->
                        assertThat(priv(table, "SELECT")).describedAs("$table select").isTrue()
                        assertThat(priv(table, "INSERT")).describedAs("$table insert").isTrue()
                        listOf("UPDATE", "DELETE", "TRUNCATE").forEach {
                            assertThat(priv(table, it)).describedAs("$table $it").isFalse()
                        }
                    }
                }
            }
            val kid = fake(machine, t0).kid
            env.fact(kid, SigningKeyFacts.RETIRED, t0)
            env.fact(kid, SigningKeyFacts.FIRST_CURRENT, t0)
            assertThat(catchThrowable { env.fact(kid, SigningKeyFacts.RETIRED, t0.plusSeconds(1)) }).isNotNull()
            assertThat(count("select count(*) from access.signing_key_fact where kid = '$kid'")).isEqualTo(2)
        }

    private companion object {
        const val WAIT_MS = 1500L
    }
}
