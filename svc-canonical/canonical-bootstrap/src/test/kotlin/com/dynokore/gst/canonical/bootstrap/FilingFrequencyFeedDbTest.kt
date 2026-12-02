package com.dynokore.gst.canonical.bootstrap

import com.dynokore.gst.canonical.adapters.CanonicalDb
import com.dynokore.gst.canonical.adapters.SignedBindings
import com.dynokore.gst.canonical.adapters.persistence.EntityIdentity
import com.dynokore.gst.canonical.adapters.persistence.JooqEntityIdentities
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.PollResult
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * INV-AC-31081 against a real database: events are delivered through the `JdbcInboxConsumer` that [FilingFrequencyFeed]
 * builds, in the full TPL-18 context. The delivery harness follows `AcknowledgementReplicaIT` (a list-backed
 * `EventLogReader`, a poll of the real consumer, real tables and row-level security).
 */
class FilingFrequencyFeedDbTest {
    private val actor = SignedBindings.ACTOR
    private val envelopes = EnvelopeJson()
    private val now = Instant.parse("2026-12-01T03:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val from = "2026-04-01"
    private val to = "2026-06-30"

    private companion object {
        val nextOffset =
            java.util.concurrent.atomic
                .AtomicLong()
    }

    private class Log : EventLogReader {
        private val records = mutableListOf<LogRecord>()

        fun add(envelopeJson: String) {
            // offsets rise over the whole run: the consumer name is fixed and the database is shared by the tests
            records += LogRecord(nextOffset.incrementAndGet(), envelopeJson)
        }

        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> = records.filter { it.offset > afterOffset }.take(limit)
    }

    private inner class Harness(
        val context: ApplicationContext,
    ) {
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val dsl: DSLContext = context.getBean(DSLContext::class.java)
        val log = Log()
        val feed = FilingFrequencyFeed()
        val consumer: JdbcInboxConsumer =
            feed.filingFrequencyConsumer(
                context.getBean(EventCatalogue::class.java),
                log,
                scope,
                RebuildRequiredSink { },
                clock,
                dsl,
                feed.filingFrequencyHandler(dsl, clock),
            )
        private val run = UUID.randomUUID()
        private var events = 0

        fun send(
            data: String,
            tenant: TenantId,
            eventId: String = "$run-ev-${++events}",
        ) {
            log.add(
                envelopes.write(
                    Envelope(
                        id = EventId(eventId),
                        source = "/gst/tenancy-svc",
                        type = FilingFrequencyFeed.EVENT_TYPE,
                        subject = "ENT-A",
                        time = Instant.parse("2026-11-30T10:00:00Z"),
                        tenant = tenant,
                        entity = EntityRef("ENT-A"),
                        docUuid = null,
                        transactionDate = null,
                        docSequence = null,
                        instanceId = "tenancy-svc-0",
                        correlation = CorrelationId("corr-$eventId"),
                        causation = CausationId("cause-$eventId"),
                        dataJson = data,
                    ),
                ),
            )
        }

        fun identity(
            tenant: TenantId,
            ref: String,
            entityId: UUID,
        ) {
            scope.bind(tenant, actor) {
                runner.inTransaction { JooqEntityIdentities(dsl).apply(EntityIdentity(tenant.value, ref, entityId, 1)) }
            }
        }
    }

    private fun run(
        dir: Path,
        block: Harness.() -> Unit,
    ) {
        CanonicalContext.online(dir).run { Harness(it).block() }
    }

    private fun data(
        entityRef: String = "ENT-A",
        transitional: String? = "false",
        version: String? = "7",
        fromDate: String? = from,
        toDate: String? = to,
    ): String {
        val span = listOfNotNull(fromDate?.let { "\"fromDate\":\"$it\"" }, toDate?.let { "\"toDate\":\"$it\"" })
        return listOfNotNull(
            "\"entityRef\":\"$entityRef\"",
            "\"affectedSpan\":{${span.joinToString(",")}}",
            transitional?.let { "\"transitionalPeriod\":$it" },
            version?.let { "\"periodRecordsVersion\":$it" },
        ).joinToString(",", "{", "}")
    }

    private fun sql(statement: String) {
        CanonicalDb.superuser().use { c -> c.createStatement().use { it.execute(statement) } }
    }

    private fun doc(
        tenant: TenantId,
        entityId: UUID,
        date: String,
        state: String,
        version: Int = 1,
    ): UUID {
        val doc = UUID.randomUUID()
        sql(
            "insert into canonical.document (doc_uuid, tenant_id, entity_id, direction, document_type_code, " +
                "document_number, issuer_party_key, fiscal_year, partition_date, transaction_date, " +
                "current_version, state) values ('$doc', '${tenant.value}', '$entityId', 'SALE', 380, 'N-$doc', " +
                "'issuer', 2026, '$date', '$date', $version, '$state')",
        )
        return doc
    }

    private fun ack(
        tenant: TenantId,
        doc: UUID,
        version: Int,
    ) = sql(
        "insert into canonical.submission_acknowledgement (tenant_id, doc_uuid, version, acknowledgement_id, " +
            "acknowledged_at, recorded_at) values ('${tenant.value}', '$doc', $version, 'A-$doc', now(), now())",
    )

    private fun rows(sql: String): List<List<String?>> = SampleExchangeKit.rows(sql)

    private fun deadLetters(): Int =
        rows("select count(*) from canonical.event_dead_letter where consumer = '${FilingFrequencyFeed.CONSUMER}'")
            .single()
            .single()!!
            .toInt()

    private fun prepared(tenant: TenantId): List<List<String?>> =
        rows(
            "select entity_ref, span_start::text, span_end::text, period_records_version::text, reassignment_status, " +
                "reason_codes::text, affected_count::text, to_char(prepared_at at time zone 'UTC', " +
                "'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'), confirmed_at::text, confirmed_by from " +
                "canonical.prepared_reassignment where tenant_id = '${tenant.value}' order by reassignment_id",
        )

    private fun snapshot(tenant: TenantId): List<List<String?>> =
        rows(
            "select to_jsonb(d)::text from canonical.document d where tenant_id = '${tenant.value}' order by doc_uuid",
        ) +
            rows(
                "select to_jsonb(a)::text from canonical.submission_acknowledgement a " +
                    "where tenant_id = '${tenant.value}' order by doc_uuid, version",
            )

    private fun Harness.scenario(): Pair<TenantId, UUID> {
        val t = TenantId(UUID.randomUUID())
        val e1 = UUID.randomUUID()
        val e2 = UUID.randomUUID()
        identity(t, "ENT-A", e1)
        identity(t, "ENT-B", e2)
        doc(t, e1, "2026-03-31", "INGESTED")
        doc(t, e1, from, "HELD")
        doc(t, e1, to, "READY")
        doc(t, e1, "2026-07-01", "INGESTED")
        val between = doc(t, e1, "2026-05-15", "READY", version = 2)
        ack(t, between, 1)
        doc(t, e2, "2026-05-15", "INGESTED")
        return t to e1
    }

    @Test
    fun `INV-AC-31081 one event holds one prepared row with the count of unacknowledged documents and no other change`(
        @TempDir dir: Path,
    ) = run(dir) {
        val (t, _) = scenario()
        val other = TenantId(UUID.randomUUID())
        val before = snapshot(t)
        val firstId = "once-${UUID.randomUUID()}"
        send(data(transitional = "false"), t, eventId = firstId)
        consumer.pollOnce() shouldBe PollResult(applied = 1, ignored = 0, duplicates = 0, stale = 0, deadLettered = 0)
        // the same event id delivered again is handled once by the inbox
        send(data(transitional = "false"), t, eventId = firstId)
        consumer.pollOnce() shouldBe PollResult(applied = 0, ignored = 0, duplicates = 1, stale = 0, deadLettered = 0)

        prepared(t) shouldBe
            listOf(
                listOf(
                    "ENT-A",
                    from,
                    to,
                    "7",
                    "PREPARED",
                    "{PER-004}",
                    "2",
                    "2026-12-01T03:00:00Z",
                    null,
                    null,
                ),
            )
        snapshot(t) shouldBe before
        rows(
            "select count(*) from canonical.outbox where type like '%PeriodReassigned%' and tenant_id = '${t.value}'",
        ) shouldBe
            listOf(listOf("0"))
        rows("select count(*) from canonical.outbox where tenant_id = '${t.value}'") shouldBe listOf(listOf("0"))
        prepared(other) shouldBe emptyList()
    }

    @Test
    fun `INV-AC-31081 a transitional period adds PER-005 to the reason codes`(
        @TempDir dir: Path,
    ) = run(dir) {
        val (t, _) = scenario()
        send(data(transitional = "true"), t)
        consumer.pollOnce().applied shouldBe 1
        val row = prepared(t).single()
        row[5] shouldBe "{PER-004,PER-005}"
        row[6] shouldBe "2"
    }

    @Test
    fun `INV-AC-31081 an entityRef with no replicated identity gives a row with affected count 0`(
        @TempDir dir: Path,
    ) = run(dir) {
        val (t, _) = scenario()
        send(data(entityRef = "ENT-UNKNOWN"), t)
        consumer.pollOnce().applied shouldBe 1
        val row = prepared(t).single()
        row[0] shouldBe "ENT-UNKNOWN"
        row[6] shouldBe "0"
    }

    @Test
    fun `INV-AC-31081 the span bounds are both included and each state counts`(
        @TempDir dir: Path,
    ) = run(dir) {
        val (t, _) = scenario()
        send(data(fromDate = from, toDate = from), t)
        consumer.pollOnce().applied shouldBe 1
        prepared(t).single()[6] shouldBe "1"
    }

    @Test
    fun `INV-AC-31081 an event that lacks a member raises ContractViolation and adds no row`(
        @TempDir dir: Path,
    ) = run(dir) {
        val (t, _) = scenario()
        val deadBefore = deadLetters()
        val bad =
            listOf(
                data(fromDate = null),
                data(toDate = null),
                data(transitional = null),
                data(version = null),
                data(version = "0"),
                data(fromDate = to, toDate = from),
            )
        bad.forEach { send(it, t) }
        consumer.pollOnce() shouldBe
            PollResult(applied = 0, ignored = 0, duplicates = 0, stale = 0, deadLettered = bad.size)
        prepared(t) shouldBe emptyList()
        deadLetters() - deadBefore shouldBe bad.size
    }

    @Test
    fun `INV-AC-31081 a session bound to another tenant reads no row of tenant T`(
        @TempDir dir: Path,
    ) = run(dir) {
        val (t, _) = scenario()
        val other = TenantId(UUID.randomUUID())
        send(data(), t)
        consumer.pollOnce().applied shouldBe 1

        fun countAs(session: TenantId): Int =
            scope.bind(session, actor) {
                runner.inTransaction {
                    dsl.connectionResult { c ->
                        c.createStatement().use { st ->
                            st.executeQuery("select count(*) from canonical.prepared_reassignment").use {
                                it.next()
                                it.getInt(1)
                            }
                        }
                    }
                }
            }
        countAs(t) shouldBe 1
        countAs(other) shouldBe 0
    }

    @Test
    fun `INV-AC-31081 the runtime role selects, inserts and updates only the confirmation columns, never deletes`(
        @TempDir dir: Path,
    ) = run(dir) {
        fun priv(p: String) =
            rows("select has_table_privilege('canonical_runtime', 'canonical.prepared_reassignment', '$p')")
                .single()
                .single()

        fun col(
            c: String,
            p: String,
        ) = rows(
            "select has_column_privilege('canonical_runtime', 'canonical.prepared_reassignment', '$c', '$p')",
        ).single().single()
        priv("SELECT") shouldBe "t"
        priv("INSERT") shouldBe "t"
        priv("DELETE") shouldBe "f"
        listOf("reassignment_status", "confirmed_at", "confirmed_by").forEach { col(it, "UPDATE") shouldBe "t" }
        listOf("entity_ref", "span_start", "span_end", "affected_count", "reason_codes", "prepared_at").forEach {
            col(it, "UPDATE") shouldBe "f"
        }
    }
}
