package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.events.AccessPointRouteChangedHandler
import com.dynokore.gst.payload.adapters.persistence.JooqEntityConnections
import com.dynokore.gst.payload.application.apcheck.EntityConnections
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.Lane
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.PollResult
import com.dynokore.platform.outboxandqueue.QueueEntry
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.ReplayDelivery
import com.dynokore.platform.outboxandqueue.ReplayOutcome
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.outboxandqueue.WorkQueue
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-31574 in the running payload-svc context over PostgreSQL (P109): the subscription of the consumer bean,
 * the event applied into the replica, and the replay routing of the type next to the two existing routes.
 */
class AccessPointRouteChangedConsumerTest {
    private val doc = UUID.fromString("0b1f2c3d-0000-4000-8000-000000000031")
    private val json = EnvelopeJson()
    private val mapper = ObjectMapper()

    private class Log : EventLogReader {
        private val records = mutableListOf<LogRecord>()

        fun add(envelopeJson: String) {
            records += LogRecord(records.size + 1L, envelopeJson)
        }

        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> = records.filter { it.offset > afterOffset }.take(limit)
    }

    private class Boundary(
        context: ApplicationContext,
    ) {
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val dsl: DSLContext = context.getBean(DSLContext::class.java)
        val queue: WorkQueue = context.getBean(WorkQueue::class.java)
        val replay: ReplayDelivery = context.getBean(ReplayDelivery::class.java)
        val catalogue: EventCatalogue = context.getBean(EventCatalogue::class.java)
        val connections: JooqEntityConnections = context.getBean(JooqEntityConnections::class.java)
        val port: EntityConnections = context.getBean(EntityConnections::class.java)
        val bean: JdbcInboxConsumer = context.getBean("accessPointRouteChangedConsumer", JdbcInboxConsumer::class.java)
        val log = Log()

        /** The consumer of the harness: the real handler over the real replica, the topic read from the memory log. */
        fun consumer() =
            JdbcInboxConsumer(
                ConsumerSubscription(
                    AccessPointRouteChangedConsumerConfiguration.CONSUMER + "-" + UUID.randomUUID(),
                    AccessPointRouteChangedConsumerConfiguration.TOPIC,
                    AccessPointRouteChangedConsumerConfiguration.SCHEMA,
                ),
                catalogue,
                log,
                scope,
                dsl,
                AccessPointRouteChangedHandler(connections),
                RebuildRequiredSink { },
                Clock.systemUTC(),
            )
    }

    private fun run(
        dir: Path,
        block: Boundary.(TenantId) -> Unit,
    ) {
        clearQueue() // the database is shared: no item of another test may be claimed here
        PayloadContext.online(dir).run { context -> Boundary(context).block(TenantId(UUID.randomUUID())) }
    }

    private fun envelope(
        tenant: TenantId,
        type: String,
        data: String,
        sequence: Long = 1,
    ): String =
        json.write(
            Envelope(
                id = EventId("ev-" + UUID.randomUUID()),
                source = "/gst/transport-svc",
                type = type,
                subject = doc.toString(),
                time = Instant.parse("2026-10-20T10:00:00Z"),
                tenant = tenant,
                entity = EntityRef("E-1"),
                docUuid = DocUuid(doc),
                transactionDate = LocalDate.of(2026, 1, 15),
                docSequence = sequence,
                instanceId = "test-0",
                correlation = CorrelationId("corr-1"),
                causation = CausationId("cause-1"),
                dataJson = data,
            ),
        )

    private fun route(
        tenant: TenantId,
        connection: String,
        version: Int,
        vararg entities: String,
    ) = envelope(
        tenant,
        AccessPointRouteChangedConsumerConfiguration.TYPE,
        """{"connectionRef":"$connection","version":$version,"entityRefs":[${entities.joinToString(
            ",",
        ) { "\"$it\"" }}]}""",
    )

    private fun decision(tenant: TenantId) =
        envelope(
            tenant,
            SubmissionTypeDecidedConsumerConfiguration.TYPE,
            """{"docUuid":"$doc","version":1,"docsequence":1,"submissionType":"TYPE_2"}""",
        )

    private fun version(tenant: TenantId) =
        envelope(
            tenant,
            SubmissionTypeDecidedConsumerConfiguration.VERSION_FACTS_TYPE,
            """{"docUuid":"$doc","version":1,"canonicalDocument":{"currency":{"value":"SGD"},""" +
                """"totals":{"value":{"totalIncludingTax":"5.00"}}}}""",
            sequence = 2,
        )

    private fun Boundary.seed(
        tenant: TenantId,
        raw: String,
    ) = scope.bind(tenant, "svc:payload-svc") {
        runner.inTransaction {
            val payload = mapper.createObjectNode().put("raw", raw).toString()
            queue.enqueue(QueueEntry(doc.toString(), Lane.REPLAY, payload, "payload-svc"))
        }
    }

    private fun Boundary.connectionsOf(
        tenant: TenantId,
        entity: String,
    ): Set<String> = scope.bind(tenant, "svc:payload-svc") { runner.inTransaction { port.connectionsOf(entity) } }

    private fun count(
        table: String,
        tenant: TenantId,
    ): Int =
        PayloadDb.superuser().use { c ->
            c.prepareStatement("select count(*) from payload.$table where tenant_id = ?").use { st ->
                st.setObject(1, tenant.value)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun clearQueue() =
        PayloadDb.superuser().use { c ->
            c.createStatement().use { it.executeUpdate("delete from payload.work_queue") }
        }

    private fun subscriptionOf(consumer: JdbcInboxConsumer): ConsumerSubscription {
        val field = JdbcInboxConsumer::class.java.declaredFields.single { it.type == ConsumerSubscription::class.java }
        field.isAccessible = true
        return field.get(consumer) as ConsumerSubscription
    }

    @Test
    fun `INV-AC-31574 the consumer bean is subscribed under payload-svc to exactly the route topic`(
        @TempDir dir: Path,
    ) = run(dir) { _ ->
        val subscription = subscriptionOf(bean)
        subscription.consumer shouldBe "payload-svc"
        subscription.topic shouldBe "gst.transport.access-point-route-changed.v1"
        subscription.schema shouldBe "payload"
        AccessPointRouteChangedConsumerConfiguration.TYPE shouldBe
            "com.dynokore.gst.transport.AccessPointRouteChanged.v1"
        (port === connections) shouldBe true
    }

    @Test
    fun `INV-AC-31574 the event catalogue lists the route type on the route topic`(
        @TempDir dir: Path,
    ) = run(dir) { _ ->
        val entry = catalogue.find(AccessPointRouteChangedConsumerConfiguration.TYPE)
        (entry != null) shouldBe true
        entry!!.topic shouldBe AccessPointRouteChangedConsumerConfiguration.TOPIC
        entry.producers shouldBe setOf("transport-svc")
        // a consumed event, not a produced one: the entry sits in consumedEntries and not in entries
        PayloadEvents.consumedEntries.count {
            it.eventType == AccessPointRouteChangedConsumerConfiguration.TYPE
        } shouldBe
            1
        PayloadEvents.entries.count { it.eventType == AccessPointRouteChangedConsumerConfiguration.TYPE } shouldBe 0
    }

    @Test
    fun `INV-AC-31574 the event stores its list into the replica`(
        @TempDir dir: Path,
    ) = run(dir) { t1 ->
        log.add(route(t1, "C-1", 1, "E-1", "E-2"))
        consumer().pollOnce() shouldBe PollResult(applied = 1, ignored = 0, duplicates = 0, stale = 0, deadLettered = 0)
        connectionsOf(t1, "E-1") shouldBe setOf("C-1")
        connectionsOf(t1, "E-2") shouldBe setOf("C-1")
        connectionsOf(TenantId(UUID.randomUUID()), "E-1") shouldBe emptySet()
    }

    @Test
    fun `INV-AC-31574 a replayed item of the type is applied by the same handler and completed`(
        @TempDir dir: Path,
    ) = run(dir) { t1 ->
        seed(t1, route(t1, "C-2", 1, "E-9"))
        replay.runOnce() shouldBe ReplayOutcome.APPLIED
        connectionsOf(t1, "E-9") shouldBe setOf("C-2")
        count("work_queue", t1) shouldBe 0 // completed
    }

    @Test
    fun `INV-AC-31574 a replayed item of a type with no route stays queued and throws`(
        @TempDir dir: Path,
    ) = run(dir) { t1 ->
        val type = AccessPointRouteChangedConsumerConfiguration.TYPE
        listOf(
            route(t1, "C-3", 1, "E-8").replace(type, "com.dynokore.gst.transport.AccessPointRouteChanged.v2"),
            route(t1, "C-3", 1, "E-8").replace(type, "com.dynokore.gst.other.Unknown.v1"),
        ).forEach { raw ->
            seed(t1, raw)
            shouldThrow<IllegalStateException> { replay.runOnce() }
            connectionsOf(t1, "E-8") shouldBe emptySet()
            count("work_queue", t1) shouldBe 1
            clearQueue()
        }
    }

    @Test
    fun `INV-AC-31574 the two existing routes still route to their consumers`(
        @TempDir dir: Path,
    ) = run(dir) { t1 ->
        seed(t1, decision(t1))
        replay.runOnce() shouldBe ReplayOutcome.APPLIED
        count("submission_type_decision", t1) shouldBe 1
        seed(t1, version(t1))
        replay.runOnce() shouldBe ReplayOutcome.APPLIED
        count("document_version_fact", t1) shouldBe 1
        replay.runOnce() shouldBe null // both replay items were completed; the build job is not a replay item
    }
}
