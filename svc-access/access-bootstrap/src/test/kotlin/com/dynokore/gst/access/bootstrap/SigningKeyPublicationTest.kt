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
import com.dynokore.gst.access.adapters.persistence.SigningKeyRetirement
import com.dynokore.gst.access.adapters.token.SigningKeySlots
import com.dynokore.gst.access.adapters.token.SlotKey
import com.dynokore.gst.access.application.token.SigningKeyUnavailable
import com.dynokore.gst.access.application.token.TokenSettings
import com.dynokore.gst.access.domain.revocation.KeyUse
import com.dynokore.gst.access.domain.revocation.VerificationKey
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.outboxandqueue.StagedOutboxRow
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import com.dynokore.platform.serviceruntime.identity.WorkloadPrincipal
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.jooq.DSLContext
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

/**
 * INV-T-30976, INV-AC-30975: the periodic publication of the six signing-key slots and the recording of the
 * first-current and retirement facts of behaviour 24 (c) of INV-REQ-1101, against a real PostgreSQL, the real beans
 * and the migrated tables. The clock is the `now` handed to the periodic run.
 */
@Suppress("LargeClass", "TooManyFunctions")
class SigningKeyPublicationTest {
    private val mapper = JsonMapper.builder().build()
    private val t0: Instant = Instant.parse("2032-03-01T00:00:00Z")
    private val machine = SigningKeySlots.MACHINE_ACCESS
    private val operator = SigningKeySlots.OPERATOR_SESSION
    private val link = SigningKeySlots.LINK_SESSION
    private val windows = SigningKeySlots.USE_ORDER.associateWith { Duration.ofDays(30) }
    private val tokenNextFile = "access/token-signing-key-next"
    private val files =
        mapOf(
            machine to Pair("access/token-signing-key", tokenNextFile),
            operator to Pair("access/operator-session-signing-key", "access/operator-session-signing-key-next"),
            link to Pair("access/link-session-signing-key", "access/link-session-signing-key-next"),
        )

    private inner class Env(
        val ctx: AssertableWebApplicationContext,
        val mount: Path,
    ) {
        val dsl: DSLContext = ctx.getBean(DSLContext::class.java)
        val tenants: PlatformTenantBinding = ctx.getBean(PlatformTenantBinding::class.java)
        val tx: TransactionRunner = ctx.getBean(TransactionRunner::class.java)
        val slots: SigningKeySlots = ctx.getBean(SigningKeySlots::class.java)
        val actor: String = WorkloadPrincipal(ctx.environment.getRequiredProperty("gst.service")).value

        fun publication(
            outbox: OutboxWriter? = null,
            from: SigningKeySlots = slots,
        ): JooqOperatorKeyPublication {
            val events =
                if (outbox == null) {
                    ctx.getBean(OperatorSessionKeysChangedOutbox::class.java)
                } else {
                    OperatorSessionKeysChangedOutbox(outbox, mapper)
                }
            return JooqOperatorKeyPublication(dsl, tenants, tx, events, actor, from)
        }

        fun run(
            now: Instant,
            from: SigningKeySlots = slots,
        ) = publication(from = from).publishPeriodic(now, windows)

        fun slot(
            use: String,
            next: Boolean,
        ): SlotKey = slots.read().single { it.use == use && it.next == next }

        fun sign(
            slot: SlotKey,
            at: Instant,
        ): List<PublishedKey> {
            val key = PublishedKey(slot.kid, slot.use, slot.alg, slot.publicKey, at, at.plus(Duration.ofDays(30)))
            val pub = publication()
            return if (slot.use == link) {
                pub.publishLinkSessionKeys(listOf(key))
            } else {
                val use = KeyUse.valueOf(slot.use)
                pub
                    .publish(listOf(VerificationKey(key.kid, key.alg, key.publicKey, at, key.validUntil, use)))
                    .map { PublishedKey.of(it) }
            }
        }

        fun store(now: Instant) =
            JooqVerificationKeyStore(dsl, PlatformReads(tenants, tx, actor), slots, Clock.fixed(now, ZoneOffset.UTC))

        fun newKey(use: String): String =
            if (use == link) TestSecrets.newLinkKey().toJSONString() else TestSecrets.newSigningKey().toJSONString()

        /** Fills the next slot of [use] with a fresh key and returns its kid. */
        fun fillNext(use: String): String {
            put(mount, files.getValue(use).second, newKey(use))
            return slot(use, true).kid
        }

        /** Replaces the current slot of [use] by hand with a fresh key and returns its kid. */
        fun replaceCurrent(use: String): String {
            put(mount, files.getValue(use).first, newKey(use))
            return slot(use, false).kid
        }

        /** The two-step move: the next value becomes current, the next entry is removed. */
        fun moveNext(use: String) {
            val text = Files.readString(mount.resolve(files.getValue(use).second))
            put(mount, files.getValue(use).first, text)
            Files.delete(mount.resolve(files.getValue(use).second))
        }
    }

    private fun withEnv(
        tokenNext: Boolean = false,
        block: (Env) -> Unit,
    ) {
        val mount = BoundaryFixture.mountOperator(TestSecrets.newSigningKey(), TestSecrets.newSigningKey())
        TestSecrets.replaceSigningKey(mount, TestSecrets.newSigningKey())
        if (tokenNext) {
            put(mount, tokenNextFile, TestSecrets.newSigningKey().toJSONString())
            put(mount, "access/link-session-signing-key-next", TestSecrets.newLinkKey().toJSONString())
        }
        put(mount, "access/link-session-signing-key", TestSecrets.newLinkKey().toJSONString())
        BoundaryFixture.runner(mounted = mount).run { ctx ->
            ctx.startupFailure?.let { throw it }
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use {
                    it.execute("DELETE FROM access.verification_key")
                    it.execute("DELETE FROM access.link_session_key")
                    it.execute("DELETE FROM access.signing_key_fact")
                }
            }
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

    private fun copyOf(mount: Path): Path {
        val copy = Files.createTempDirectory("access-secrets-stale")
        Files.walk(mount).use { paths ->
            paths.forEach { p ->
                val target = copy.resolve(mount.relativize(p).toString())
                if (Files.isDirectory(p)) Files.createDirectories(target) else Files.copy(p, target)
            }
        }
        copy.toFile().deleteOnExit()
        return copy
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

    private fun items(record: JsonNode): List<JsonNode> {
        val out = mutableListOf<JsonNode>()
        for (node in record["keys"]) out.add(node)
        return out
    }

    private fun kids(record: JsonNode): Set<String> = items(record).map { it["kid"].asString() }.toSet()

    private fun item(
        record: JsonNode,
        kid: String,
    ): JsonNode? = items(record).firstOrNull { it["kid"].asString() == kid }

    private fun count(sql: String): Int =
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use {
                    it.next()
                    it.getInt(1)
                }
            }
        }

    private fun facts(
        kid: String,
        fact: String,
    ) = count("select count(*) from access.signing_key_fact where kid = '$kid' and fact = '$fact'")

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

    private fun min(n: Long): Duration = Duration.ofMinutes(n)

    @Test
    fun `INV-AC-30975 the first run publishes the current key of each use and the token next key when it appears`() =
        withEnv { env ->
            val current = SigningKeySlots.USE_ORDER.associateWith { env.slot(it, false) }
            env.run(t0)
            val first = lastRecord()
            assertThat(kids(first)).containsAll(current.values.map { it.kid })
            current.values.forEach { assertThat(facts(it.kid, "FIRST_CURRENT")).isEqualTo(1) }
            val next = env.fillNext(machine)
            env.run(t0.plusSeconds(60))
            val record = lastRecord()
            assertThat(item(record, next)!!["use"].asString()).isEqualTo("MACHINE_ACCESS")
            assertThat(env.store(t0.plusSeconds(120)).all().map { it.kid }).contains(next)
            assertThat(facts(next, "FIRST_CURRENT")).describedAs("a next key is no first-current fact").isZero()
            assertThat(count("select count(*) from access.signing_key_fact")).isEqualTo(3)
        }

    @Test
    fun `INV-AC-30975 a replaced key is retired after 15 minutes published, ends 30 minutes later, signs until 15`() =
        withEnv { env ->
            val old = env.slot(machine, false)
            env.run(t0)
            val rowBefore = storedUntil(old.kid)
            val fresh = env.replaceCurrent(machine)
            val retiredAt = t0.plus(min(20))
            env.run(retiredAt)
            assertThat(facts(old.kid, "RETIRED")).isEqualTo(1)
            assertThat(facts(fresh, "FIRST_CURRENT")).isEqualTo(1)
            val ends = retiredAt.plus(SigningKeyRetirement.OVERLAP)
            assertThat(item(lastRecord(), old.kid)!!["validUntil"].asString()).isEqualTo(ends.toString())
            assertThat(
                env
                    .store(retiredAt.plus(min(1)))
                    .all()
                    .single { it.kid == old.kid }
                    .validUntil,
            ).isEqualTo(ends)
            assertThat(storedUntil(old.kid)).isEqualTo(rowBefore)
            assertThat(env.sign(old, retiredAt.plus(min(15)).minusSeconds(1)).single().kid).isEqualTo(old.kid)
            val refused = catchThrowable { env.sign(old, retiredAt.plus(min(15))) }
            assertThat(refused).isInstanceOf(SigningKeyUnavailable::class.java)
            env.run(ends.plusSeconds(1))
            assertThat(kids(lastRecord())).doesNotContain(old.kid)
            assertThat(env.store(ends.plusSeconds(1)).all().map { it.kid }).doesNotContain(old.kid)
            assertThat(storedUntil(old.kid)).isEqualTo(rowBefore)
        }

    @Test
    fun `INV-AC-30975 a key that is not yet 15 minutes published is not retired and is recorded by a later run`() =
        withEnv { env ->
            val old = env.slot(machine, false)
            env.run(t0)
            env.replaceCurrent(machine)
            env.run(t0.plus(min(15)).minusSeconds(1))
            assertThat(facts(old.kid, "RETIRED")).isZero()
            env.run(t0.plus(min(15)))
            assertThat(facts(old.kid, "RETIRED")).isEqualTo(1)
            assertThat(SigningKeyRetirement.MIN_PUBLISHED_AGE).isEqualTo(min(15))
        }

    @Test
    fun `INV-AC-30975 a replica reading earlier slots retires neither the new current key nor an unseen next key`() =
        withEnv { env ->
            env.run(t0)
            val stale = SigningKeySlots(MountedFileSecretStore(copyOf(env.mount)))
            val next = env.fillNext(machine)
            env.run(t0.plusSeconds(60))
            env.moveNext(machine)
            env.run(t0.plus(min(20)))
            assertThat(facts(next, "FIRST_CURRENT")).isEqualTo(1)
            val unseen = env.fillNext(machine)
            env.run(t0.plus(min(25)))
            assertThat(facts(unseen, "FIRST_CURRENT")).isZero()
            env.run(t0.plus(min(36)), from = stale)
            assertThat(facts(next, "RETIRED")).describedAs("the new current key").isZero()
            assertThat(facts(unseen, "RETIRED")).describedAs("the unseen next key").isZero()
            assertThat(count("select count(*) from access.signing_key_fact where fact = 'RETIRED'")).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30975 the signing paths record no fact`() =
        withEnv(tokenNext = true) { env ->
            SigningKeySlots.USE_ORDER.forEach { env.sign(env.slot(it, false), t0) }
            env.sign(env.slot(machine, true), t0)
            assertThat(count("select count(*) from access.signing_key_fact")).isZero()
            env.run(t0.plus(min(1)))
            assertThat(count("select count(*) from access.signing_key_fact")).isEqualTo(3)
        }

    @Test
    fun `INV-AC-30975 three two-step replacements of every use never give more than 6 items or 2 per use`() =
        withEnv { env ->
            // the start state has no next key of any use
            Files.delete(env.mount.resolve(files.getValue(operator).second))
            var now = t0
            env.run(now)
            repeat(3) {
                SigningKeySlots.USE_ORDER.forEach { use ->
                    env.fillNext(use)
                    env.run(now)
                    assertShape(lastRecord())
                    now = now.plus(min(15))
                    env.moveNext(use)
                    env.run(now)
                    assertShape(lastRecord())
                    now = now.plus(min(30))
                    env.run(now)
                    assertShape(lastRecord())
                }
            }
        }

    private fun assertShape(record: JsonNode) {
        assertThat(items(record).size).isLessThanOrEqualTo(6)
        items(record).groupBy { it["use"].asString() }.values.forEach { assertThat(it.size).isLessThanOrEqualTo(2) }
    }

    private fun replacedByHand(keepNext: Boolean) =
        withEnv(tokenNext = true) { env ->
            val s = env.slots.read().associateBy { it.use + if (it.next) "-next" else "" }
            env.run(t0)
            val published = t0.plus(min(20))
            if (!keepNext) Files.delete(env.mount.resolve(tokenNextFile))
            val fresh = env.replaceCurrent(machine)
            val expected =
                if (keepNext) {
                    listOf("$machine-next", "$operator-next")
                } else {
                    listOf("$operator-next", "$link-next")
                }.map { s.getValue(it).kid } +
                    listOf(fresh, s.getValue(operator).kid, s.getValue(link).kid, s.getValue(machine).kid)
            assertThat(env.sign(env.slot(machine, false), published).single().kid).isEqualTo(fresh)
            assertThat(kids(lastRecord())).containsExactlyInAnyOrderElementsOf(expected)
            env.run(published)
            assertThat(env.sign(env.slot(machine, false), published).single().kid).isEqualTo(fresh)
            assertThat(kids(lastRecord())).containsExactlyInAnyOrderElementsOf(expected)
        }

    @Test
    fun `INV-AC-30975 a current key replaced by hand with the next entry removed gives six items`() =
        replacedByHand(keepNext = false)

    @Test
    fun `INV-AC-30975 a current key replaced by hand with the next entry kept leaves out the link next key`() =
        replacedByHand(keepNext = true)

    @Test
    fun `INV-AC-30975 an unreadable secret of one use leaves the other uses published and leaks nothing`() =
        withEnv { env ->
            val garbage = "not-a-key-GARBAGE-MATERIAL"
            TestSecrets.writeOperatorKeyText(env.mount, garbage)
            val logged = errors(SigningKeySlots::class.java) { env.run(t0) }
            assertThat(logged).isNotEmpty()
            assertThat(logged).noneMatch { garbage in it }
            val record = kids(lastRecord())
            assertThat(record).contains(env.slot(machine, false).kid, env.slot(link, false).kid)
            assertThat(env.slots.read().filter { it.use == operator && !it.next }).isEmpty()
        }

    @Test
    fun `INV-AC-30975 the token next key is read by its exact name and a look-alike name is never published`() =
        withEnv { env ->
            val lookAlike = TestSecrets.newSigningKey()
            put(env.mount, "access/token-signing-key-nex", lookAlike.toJSONString())
            put(env.mount, "access/token-signing-key-next2", TestSecrets.newSigningKey().toJSONString())
            env.run(t0)
            assertThat(env.slots.read().filter { it.use == machine && it.next }).isEmpty()
            assertThat(count("select count(*) from access.verification_key where use = 'MACHINE_ACCESS'")).isEqualTo(1)
            val next = env.fillNext(machine)
            env.run(t0.plusSeconds(60))
            assertThat(kids(lastRecord())).contains(next)
        }

    @Test
    fun `INV-AC-30975 the lifecycle bean publishes the current keys after start and stops with the context`() {
        val mount = BoundaryFixture.mountOperator(TestSecrets.newSigningKey(), TestSecrets.newSigningKey())
        BoundaryFixture.runner(mounted = mount, keyPublication = true).run { ctx ->
            ctx.startupFailure?.let { throw it }
            val lifecycle = ctx.getBean(SigningKeyPublicationLifecycle::class.java)
            assertThat(lifecycle.isRunning).isTrue()
            val kid =
                ctx
                    .getBean(SigningKeySlots::class.java)
                    .read()
                    .first { !it.next }
                    .kid
            var seen = false
            repeat(WAIT_ATTEMPTS) {
                seen = seen || count("select count(*) from access.signing_key_fact where kid = '$kid'") == 1
                if (!seen) Thread.sleep(WAIT_STEP_MS)
            }
            assertThat(seen).describedAs("the start-up run recorded the first current fact").isTrue()
            lifecycle.stop()
            assertThat(lifecycle.isRunning).isFalse()
        }
    }

    @Test
    fun `INV-AC-30975 the interval is 60 seconds by default, zero or negative stops the start, a failed run goes on`() {
        assertThat(KeyPublicationProperties().interval).isEqualTo(Duration.ofSeconds(60))
        assertThat(catchThrowable { KeyPublicationProperties(Duration.ZERO) })
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(catchThrowable { KeyPublicationProperties(Duration.ofSeconds(-1)) })
            .isInstanceOf(IllegalArgumentException::class.java)
        withEnv { env ->
            val failing =
                object : OutboxWriter {
                    override fun append(
                        events: List<OutboundEvent>,
                        context: EventContext,
                    ): List<Envelope> = error("forced outbox failure")

                    override fun stage(
                        events: List<OutboundEvent>,
                        context: EventContext,
                    ): List<StagedOutboxRow> = error("forced outbox failure")
                }
            val lifecycle =
                SigningKeyPublicationLifecycle(
                    env.publication(failing),
                    env.ctx.getBean(TokenSettings::class.java),
                    Clock.fixed(t0, ZoneOffset.UTC),
                    KeyPublicationProperties(Duration.ofMillis(50)),
                )
            val logged = errors(SigningKeyPublicationLifecycle::class.java) { lifecycle.runOnce() }
            assertThat(logged).hasSize(1)
            assertThat(count("select count(*) from access.verification_key")).isZero()
            lifecycle.start()
            assertThat(lifecycle.isRunning).isTrue()
            lifecycle.stop()
            assertThat(lifecycle.isRunning).isFalse()
        }
    }

    /** Replaces the current key of each use in turn, one run after each, from [from] on; returns old kids in order. */
    private fun retireAll(
        env: Env,
        from: Instant,
    ): List<String> =
        SigningKeySlots.USE_ORDER.mapIndexed { i, use ->
            val old = env.slot(use, false).kid
            env.replaceCurrent(use)
            env.run(from.plus(min(i.toLong())))
            old
        }

    @Test
    fun `INV-AC-30975 over six valid keys the record leaves out only the earliest retired key and logs its kid`() =
        withEnv { env ->
            // the start state has no next key of any use
            Files.delete(env.mount.resolve(files.getValue(operator).second))
            env.run(t0)
            val retired = retireAll(env, t0.plus(min(20))).toMutableList()
            val again = env.slot(machine, false).kid
            val fresh = env.replaceCurrent(machine)
            val at = t0.plus(min(37))
            val logged = errors(JooqOperatorKeyPublication::class.java) { env.run(at) }
            retired.add(again)
            assertThat(facts(again, "RETIRED")).isEqualTo(1)
            val record = kids(lastRecord())
            assertThat(items(lastRecord())).hasSize(6)
            assertThat(record).doesNotContain(retired.first())
            assertThat(record).contains(*retired.drop(1).toTypedArray(), fresh)
            assertThat(logged).hasSize(1)
            assertThat(logged.single()).contains(retired.first())
            SigningKeySlots.USE_ORDER.forEach { use ->
                val slot = env.slot(use, false)
                assertThat(env.sign(slot, at).single().kid).isEqualTo(slot.kid)
            }
        }

    @Test
    fun `INV-AC-30975 three current and three retired keys fill the record, a new next key is not stored and logged`() =
        withEnv { env ->
            // the start state has no next key of any use
            Files.delete(env.mount.resolve(files.getValue(operator).second))
            env.run(t0)
            retireAll(env, t0.plus(min(20)))
            val before = lastRecord()
            assertThat(items(before)).hasSize(6)
            val next = env.fillNext(machine)
            val at = t0.plus(min(23))
            val logged = errors(JooqOperatorKeyPublication::class.java) { env.run(at) }
            assertThat(count("select count(*) from access.verification_key where kid = '$next'")).isZero()
            assertThat(kids(lastRecord())).doesNotContain(next)
            assertThat(logged).hasSize(1)
            assertThat(logged.single()).contains(next)
            SigningKeySlots.USE_ORDER.forEach { use ->
                val slot = env.slot(use, false)
                assertThat(env.sign(slot, at).single().kid).isEqualTo(slot.kid)
            }
        }

    @Test
    fun `INV-AC-30975 with 11 valid machine access rows getVerificationKeys returns 10 including the current key`() =
        withEnv { env ->
            env.run(t0)
            val current = env.slot(machine, false).kid
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use {
                    it.execute(
                        "insert into access.verification_key (id, tenant_id, kid, alg, public_key, valid_from, " +
                            "valid_until, use) select gen_random_uuid(), tenant_id, 'extra-' || n, alg, public_key, " +
                            "valid_from, valid_until, use from access.verification_key, generate_series(1, 10) n " +
                            "where kid = '$current'",
                    )
                }
            }
            assertThat(count("select count(*) from access.verification_key where use = 'MACHINE_ACCESS'"))
                .isEqualTo(11)
            val keys = env.store(t0.plusSeconds(60)).all()
            assertThat(keys).hasSize(10)
            assertThat(keys.map { it.kid }).contains(current)
        }

    @Test
    fun `INV-AC-30975 with the interval lowered the schedule publishes a next key and retires the replaced one`() =
        withEnv { env ->
            val clock = MovableClock(t0)
            val lifecycle =
                SigningKeyPublicationLifecycle(
                    env.publication(),
                    env.ctx.getBean(TokenSettings::class.java),
                    clock,
                    KeyPublicationProperties(Duration.ofMillis(LOWERED_MS)),
                )
            val old = env.slot(machine, false).kid
            lifecycle.start()
            try {
                waitUntil { facts(old, "FIRST_CURRENT") == 1 }
                val next = env.fillNext(machine)
                waitUntil { item(lastRecord(), next) != null }
                assertShape(lastRecord())
                clock.now = t0.plus(min(15))
                env.moveNext(machine)
                waitUntil { facts(next, "FIRST_CURRENT") == 1 && facts(old, "RETIRED") == 1 }
                assertShape(lastRecord())
                assertThat(item(lastRecord(), old)!!["validUntil"].asString())
                    .isEqualTo(clock.now.plus(SigningKeyRetirement.OVERLAP).toString())
            } finally {
                lifecycle.stop()
            }
        }

    private class MovableClock(
        @Volatile var now: Instant,
    ) : Clock() {
        override fun getZone(): java.time.ZoneId = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    private fun waitUntil(condition: () -> Boolean) {
        var ok = false
        repeat(WAIT_ATTEMPTS) {
            ok = ok || condition()
            if (!ok) Thread.sleep(WAIT_STEP_MS)
        }
        assertThat(ok).describedAs("the scheduled run did the work").isTrue()
    }

    private companion object {
        const val WAIT_ATTEMPTS = 100
        const val WAIT_STEP_MS = 100L
        const val LOWERED_MS = 50L
    }
}
