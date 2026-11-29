package com.dynokore.gst.evidence.bootstrap

import com.dynokore.gst.evidence.adapters.EvidenceDb
import com.dynokore.gst.evidence.adapters.events.RulePackEventsHandler
import com.dynokore.gst.evidence.adapters.persistence.jooq.tables.Outbox
import com.dynokore.gst.evidence.application.cases.BreachTermsReplica
import com.dynokore.gst.evidence.domain.cases.BreachTerms
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EmissionNotPermitted
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.EventLogSchema
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.outboxandqueue.PollResult
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.CurrentConnection
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.platform.outboxandqueue.EntityRef as EventEntityRef

private const val ACTOR = "svc:evidence-svc"
private const val STAGED_TOPIC = "gst.platform.rule-pack-staged.v1"
private const val ACTIVATED_TOPIC = "gst.platform.rule-pack-activated.v1"
private const val STAGED_TYPE = "com.dynokore.gst.platform.RulePackStaged.v1"
private const val ACTIVATED_TYPE = "com.dynokore.gst.platform.RulePackActivated.v1"

/**
 * INV-AC-29316: the composed rule pack consumers of the TPL-18 context, which loads the packaged application.yaml and
 * gets no `inv.tenancy` override (P109), polling the real event-log reader over the event-log DDL of outbox-and-queue
 * on PostgreSQL, in a scratch database per test.
 */
class BreachTermsReplicaWiringTest {
    private val day = LocalDate.parse("2026-03-01")
    private val terms = BreachTerms(Duration.ofHours(72), Duration.ofHours(48))

    private val topics =
        listOf(STAGED_TOPIC, ACTIVATED_TOPIC).map {
            EventLogSchema.Topic(
                name = it,
                producers = emptySet(),
                subscribers = setOf(EvidenceDb.RUNTIME),
                contentTopic = false,
            )
        }

    /** The event log of [EventLogDb], with the two platform rule pack topics added by the same generator. */
    private fun eventLog(): String =
        buildString {
            appendLine(EventLogDb.setup())
            appendLine("SET ROLE ${EventLogDb.MIGRATE};")
            topics.forEach { appendLine(EventLogSchema.topicDdl(it, EventLogDb.SYS)) }
            appendLine(EventLogSchema.functionsDdl(EventLogDb.topics + topics, EventLogDb.SYS, EventLogDb.PURGE))
            appendLine("RESET ROLE;")
        }

    private class Env(
        val context: ApplicationContext,
        val url: String,
    ) {
        val consumers: Map<String, JdbcInboxConsumer> = context.getBeansOfType(JdbcInboxConsumer::class.java)
        val stagedConsumer: JdbcInboxConsumer = consumers.getValue("rulePackStagedConsumer")
        val activatedConsumer: JdbcInboxConsumer = consumers.getValue("rulePackActivatedConsumer")
        val replica: BreachTermsReplica = context.getBean(BreachTermsReplica::class.java)
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val tenant = TenantId(UUID.randomUUID())

        /** A read of the composed replica bean in a transaction of a tenant other than the platform tenant. */
        fun <T> asTenant(read: BreachTermsReplica.() -> T): T =
            scope.bind(tenant, ACTOR) { runner.inTransaction { replica.read() } }

        fun query(sql: String): List<String> =
            EvidenceDb.superuserOf(url).use { c ->
                c.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                    }
                }
            }

        fun replicaRows(): List<String> =
            query(
                "select 'type|' || pack_identifier || '|' || pack_type from evidence.breach_terms_pack_type " +
                    "union all select 'version|' || pack_identifier || '|' || pack_version " +
                    "from evidence.breach_terms_pack_version " +
                    "union all select 'activation|' || pack_identifier || '|' || pack_version " +
                    "from evidence.breach_terms_pack_activation order by 1",
            )

        fun deadLetterReasons(topic: String): List<String> =
            query(
                "select reason from evidence.event_dead_letter " +
                    "where consumer = 'evidence-svc' and topic = '$topic' order by id",
            )

        fun publish(
            topic: String,
            type: String,
            who: TenantId,
            data: String,
        ) {
            val eventId = UUID.randomUUID().toString()
            val envelope =
                EnvelopeJson().write(
                    Envelope(
                        id = EventId(eventId),
                        source = "/gst/rules-svc",
                        type = type,
                        subject = "pack-a",
                        time = Instant.parse("2026-02-01T00:00:00Z"),
                        tenant = who,
                        entity = if (who.isPlatform) EventEntityRef.PLATFORM else EventEntityRef("ENT-1"),
                        docUuid = null,
                        transactionDate = null,
                        docSequence = null,
                        instanceId = "rules-svc-0",
                        correlation = CorrelationId("corr-1"),
                        causation = CausationId("cause-1"),
                        dataJson = data,
                    ),
                )
            EvidenceDb.superuserOf(url).use { c ->
                c
                    .prepareStatement(
                        "insert into eventlog.${EventLogSchema.tableName(topic)} " +
                            "(tenant_id, event_id, subject, envelope) values (?, ?, ?, ?::jsonb)",
                    ).use {
                        it.setObject(1, who.value)
                        it.setString(2, eventId)
                        it.setString(3, "pack-a")
                        it.setString(4, envelope)
                        it.execute()
                    }
            }
        }

        fun staged(
            version: String = "1",
            packType: String = "breach-terms",
            who: TenantId = TenantId.PLATFORM,
            artefact: String =
                """{"contents":{"assessmentWithinHours":72,"notificationWithinHours":48,""" +
                    """"sourceReference":"counsel-1"}}""",
        ) = publish(
            STAGED_TOPIC,
            STAGED_TYPE,
            who,
            """{"packIdentifier":"pack-a","packType":"$packType","version":"$version","artefact":$artefact}""",
        )

        fun activated(
            from: LocalDate,
            version: String = "1",
        ) = publish(
            ACTIVATED_TOPIC,
            ACTIVATED_TYPE,
            TenantId.PLATFORM,
            """{"packIdentifier":"pack-a","version":"$version","effectiveFrom":"$from"}""",
        )
    }

    private fun run(
        dir: Path,
        block: Env.() -> Unit,
    ) {
        EvidenceDb.withScratchDatabase(eventLog()) { url ->
            EvidenceContext.online(dir).withPropertyValues("spring.datasource.url=$url").run { context ->
                Env(context, url).block()
            }
        }
    }

    private fun result(
        applied: Int = 0,
        deadLettered: Int = 0,
    ) = PollResult(applied = applied, ignored = 0, duplicates = 0, stale = 0, deadLettered = deadLettered)

    @Test
    fun `INV-AC-29316 staged then activated gives the active terms to a transaction of another tenant`(
        @TempDir dir: Path,
    ) = run(dir) {
        staged()
        activated(day)
        stagedConsumer.pollOnce() shouldBe result(applied = 1)
        activatedConsumer.pollOnce() shouldBe result(applied = 1)

        asTenant { activeTerms(day) } shouldBe terms
        asTenant { typeOf("pack-a") } shouldBe "breach-terms"
        deadLetterReasons(STAGED_TOPIC) shouldBe emptyList()
        deadLetterReasons(ACTIVATED_TOPIC) shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29316 another packType from another tenant is a dead letter and changes no replica row`(
        @TempDir dir: Path,
    ) = run(dir) {
        staged()
        activated(day)
        stagedConsumer.pollOnce() shouldBe result(applied = 1)
        activatedConsumer.pollOnce() shouldBe result(applied = 1)
        val before = replicaRows()
        before.size shouldBe 3

        staged(packType = "calendar", who = tenant)
        stagedConsumer.pollOnce() shouldBe result(deadLettered = 1)

        deadLetterReasons(STAGED_TOPIC).single() shouldStartWith "PACK_TYPE_CONFLICT"
        replicaRows() shouldBe before
    }

    @Test
    fun `INV-AC-29316 a staged event without contents is a dead letter with no row, the next record is applied`(
        @TempDir dir: Path,
    ) = run(dir) {
        staged(version = "1", artefact = """{"contents":null}""")
        staged(version = "2")
        activated(day, version = "2")
        stagedConsumer.pollOnce() shouldBe result(applied = 1, deadLettered = 1)
        activatedConsumer.pollOnce() shouldBe result(applied = 1)

        deadLetterReasons(STAGED_TOPIC).single() shouldStartWith "PACK_CONTENTS_MISSING"
        replicaRows() shouldBe listOf("activation|pack-a|2", "type|pack-a|breach-terms", "version|pack-a|2")
        asTenant { activeTerms(day) } shouldBe terms
    }

    @Test
    fun `INV-AC-29316 the catalogue holds one entry for each platform rule pack type, as rules-svc publishes it`(
        @TempDir dir: Path,
    ) {
        EvidenceContext.offline(dir).run { context ->
            val entries = context.getBean(EventCatalogue::class.java).entries()
            entries.filter { it.eventType == STAGED_TYPE || it.topic == STAGED_TOPIC } shouldBe
                listOf(entry(STAGED_TYPE, STAGED_TOPIC, retained = true))
            entries.filter { it.eventType == ACTIVATED_TYPE || it.topic == ACTIVATED_TOPIC } shouldBe
                listOf(entry(ACTIVATED_TYPE, ACTIVATED_TOPIC, retained = false))
        }
    }

    @Test
    fun `INV-AC-29316 the emission guard refuses evidence-svc each of the two platform rule pack types`(
        @TempDir dir: Path,
    ) {
        EvidenceContext.online(dir).run { context ->
            val scope = context.getBean(TenantScope::class.java)
            val runner = context.getBean(TransactionRunner::class.java)
            val outbox = context.getBean(OutboxWriter::class.java)
            val dsl = context.getBean(DSLContext::class.java)
            val tenant = TenantId(UUID.randomUUID())
            listOf(STAGED_TYPE, ACTIVATED_TYPE).forEach { type ->
                assertThrows<EmissionNotPermitted> {
                    scope.bind(tenant, ACTOR) {
                        runner.inTransaction {
                            outbox.append(
                                listOf(OutboundEvent(type, "{}")),
                                EventContext(
                                    tenant,
                                    EventEntityRef("E-001"),
                                    null,
                                    null,
                                    UUID.randomUUID().toString(),
                                    null,
                                    CorrelationId("corr-1"),
                                    CausationId("cause-1"),
                                ),
                            )
                        }
                    }
                }
            }
            scope.bind(tenant, ACTOR) { runner.inTransaction { dsl.fetchCount(Outbox.OUTBOX) } } shouldBe 0
        }
    }

    @Test
    fun `INV-AC-29316 each consumer refuses a catalogue without the exact type on the exact topic`() {
        val configuration = BreachTermsReplicaConfiguration()
        val real = EventConfiguration().eventCatalogue().entries()
        val cases =
            listOf(
                Triple(STAGED_TYPE, STAGED_TOPIC, "com.dynokore.gst.rules.RulePackStaged.v1"),
                Triple(ACTIVATED_TYPE, ACTIVATED_TOPIC, "com.dynokore.gst.rules.RulePackActivated.v1"),
            )
        cases.forEach { (type, topic, lookAlike) ->
            val others = real.filterNot { it.eventType == type }
            listOf(
                // the rules-namespace type on the platform topic
                others + entry(lookAlike, topic, retained = false),
                // no entry at all
                others,
                // the exact type on a look-alike topic
                others + entry(type, "${topic}x", retained = false),
            ).forEach { entries ->
                assertThatThrownBy { build(configuration, EventCatalogue(entries), topic) }
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessage("the event catalogue has no $type entry on $topic")
            }
            build(configuration, EventCatalogue(real), topic)
        }
    }

    private fun entry(
        type: String,
        topic: String,
        retained: Boolean,
    ) = CatalogueEntry(
        type,
        topic,
        setOf("rules-svc"),
        contentTopic = false,
        recordTopic = false,
        retainedWhileResolvable = retained,
    )

    private fun build(
        configuration: BreachTermsReplicaConfiguration,
        catalogue: EventCatalogue,
        topic: String,
    ): JdbcInboxConsumer {
        val runner = stub(TransactionRunner::class.java, CurrentConnection::class.java)
        val scope = TenantScope(stub(TenantContext::class.java), runner, runner as CurrentConnection, "evidence-svc")
        val dsl = DSL.using(SQLDialect.POSTGRES)
        val handler = configuration.rulePackEventsHandler(configuration.breachTermsReplica(dsl))
        val factory =
            when (topic) {
                STAGED_TOPIC -> configuration::rulePackStagedConsumer
                else -> configuration::rulePackActivatedConsumer
            }
        return factory(
            catalogue,
            stub(EventLogReader::class.java),
            scope,
            RebuildRequiredSink { },
            Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
            dsl,
            handler,
        )
    }

    private fun <T> stub(
        type: Class<T>,
        vararg more: Class<*>,
    ): T =
        type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type, *more)) { _, method, _ ->
                throw UnsupportedOperationException("test double: ${method.name}")
            },
        )
}
