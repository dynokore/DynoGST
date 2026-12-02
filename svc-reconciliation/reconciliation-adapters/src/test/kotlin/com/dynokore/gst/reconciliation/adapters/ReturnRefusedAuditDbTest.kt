package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.reconciliation.adapters.events.OutboxGstReturnRecordedPublisher
import com.dynokore.gst.reconciliation.adapters.http.ReturnsController
import com.dynokore.gst.reconciliation.adapters.persistence.JooqReturnRecords
import com.dynokore.gst.reconciliation.adapters.persistence.QueueRunTrigger
import com.dynokore.gst.reconciliation.application.returns.GstReturnRecordedPublisher
import com.dynokore.gst.reconciliation.application.returns.ReturnRecords
import com.dynokore.gst.reconciliation.application.returns.RunTrigger
import com.dynokore.gst.reconciliation.application.returns.StoredReturn
import com.dynokore.gst.reconciliation.application.returns.UploadGstReturn
import com.dynokore.gst.reconciliation.contract.model.GstReturnBox
import com.dynokore.gst.reconciliation.contract.model.UploadGstReturnRequest
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.auditlog.OutboxAuditWriter
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.outboxandqueue.JdbcWorkQueue
import com.dynokore.platform.outboxandqueue.LaneLimits
import com.dynokore.platform.outboxandqueue.LaneRateLimiter
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.outboxandqueue.StagedOutboxRow
import com.dynokore.platform.outboxandqueue.TenantScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * INV-AC-30375 (INV-T-30376, INV-REQ-587) over the real database with the real [OutboxAuditWriter]: a refused or
 * failed `uploadGstReturn` call commits exactly one `uploadGstReturn.refused` entry, after the refused work has ended;
 * a failed write of it fails the call; a success or a replay writes none.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ReturnRefusedAuditDbTest : RunStoreDbFixture() {
    private class Boom : RuntimeException("the message is not the class name")

    private val clock = Clock.fixed(Instant.parse("2026-11-19T10:00:00Z"), ZoneOffset.UTC)
    private val mapper = JsonMapper.builder().build()
    private val catalogue =
        EventCatalogue(
            listOf(
                CatalogueEntry(
                    OutboxGstReturnRecordedPublisher.EVENT_TYPE,
                    "gst.reconciliation.gst-return-recorded.v1",
                    setOf("reconciliation-svc"),
                    contentTopic = false,
                ),
                CatalogueEntry(
                    OutboxAuditWriter.EVENT_TYPE,
                    "gst.platform.audit-entry-recorded.v1",
                    setOf("reconciliation-svc"),
                    contentTopic = false,
                ),
            ),
        )

    private fun jdbcOutbox() =
        JdbcOutboxWriter(session.dsl(), "reconciliation", "reconciliation-svc", "test-instance", catalogue, clock)

    private val outbox =
        object : OutboxWriter {
            override fun append(
                events: List<OutboundEvent>,
                context: EventContext,
            ) = jdbcOutbox().append(events, context)

            override fun appendSequenced(
                type: String,
                context: EventContext,
                dataJson: (docSequence: Long) -> String,
            ) = jdbcOutbox().appendSequenced(type, context, dataJson)

            override fun stage(
                events: List<OutboundEvent>,
                context: EventContext,
            ): List<StagedOutboxRow> = jdbcOutbox().stage(events, context)
        }
    private val realWriter: AuditWriter = OutboxAuditWriter(outbox)

    /** Delegates to the real writer and records every entry with its [EventContext]. */
    private class RecordingWriter(
        private val inner: AuditWriter,
    ) : AuditWriter {
        val seen = mutableListOf<Pair<AuditEntry, EventContext>>()

        override fun record(
            entry: AuditEntry,
            context: EventContext,
        ): Envelope {
            seen += entry to context
            return inner.record(entry, context)
        }
    }

    /** Fails every refused entry without writing it; every other entry goes to the real writer. */
    private val refusedFailingWriter =
        object : AuditWriter {
            override fun record(
                entry: AuditEntry,
                context: EventContext,
            ): Envelope {
                if (entry.action.endsWith(".refused")) throw AuditWriteFailed(IllegalStateException("forced"))
                return realWriter.record(entry, context)
            }
        }

    private var throwOnRecorded = false

    private val records: ReturnRecords =
        object : ReturnRecords {
            override fun recorded(
                tenant: String,
                entityRef: String,
                periodRef: String,
            ): List<StoredReturn> {
                if (throwOnRecorded) throw Boom()
                return JooqReturnRecords(session.dsl()).recorded(tenant, entityRef, periodRef)
            }

            override fun insertIfAbsent(
                tenant: String,
                entityRef: String,
                periodRef: String,
                stored: StoredReturn,
            ) = JooqReturnRecords(session.dsl()).insertIfAbsent(tenant, entityRef, periodRef, stored)
        }

    private fun controller(writer: AuditWriter): ReturnsController {
        val publisher =
            GstReturnRecordedPublisher { tenant, entity, period, stored ->
                OutboxGstReturnRecordedPublisher(outbox).publish(tenant, entity, period, stored)
            }
        val trigger =
            RunTrigger { tenant, entity, period, version ->
                val dsl = session.dsl()
                val scope = TenantScope(session.tenants, session.runner, session.runner, SignedBindings.ACTOR)
                val limiter = LaneRateLimiter(scope, dsl, "reconciliation", LaneLimits())
                QueueRunTrigger(JdbcWorkQueue(scope, dsl, "reconciliation", limiter, clock))
                    .enqueue(tenant, entity, period, version)
            }
        return ReturnsController(
            UploadGstReturn(records, publisher, trigger, clock),
            session.runner,
            session.tenants,
            { _, _, _ -> true },
            machineRequests(machinePrincipal()),
            writer,
        )
    }

    private fun upload(
        tenant: UUID,
        version: Int,
        ack: String? = "ACK-$version",
        writer: AuditWriter = realWriter,
    ) = asTenant(tenant) {
        controller(writer).uploadGstReturn(
            ENTITY,
            PERIOD,
            UploadGstReturnRequest(
                version = version,
                formType = UploadGstReturnRequest.FormType.F5,
                filedAt = OffsetDateTime.parse("2026-04-20T08:00:00Z"),
                boxes = listOf(GstReturnBox("1", BigDecimal("100.00"))),
                filingAcknowledgement = ack,
                preparer = "Preparer P",
            ),
        )
    }

    private fun audits(tenant: UUID): List<JsonNode> =
        ReconciliationDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select data::text, entity_ref from reconciliation.outbox " +
                        "where tenant_id = ? and type = ? order by seq",
                ).use { st ->
                    st.setObject(1, tenant)
                    st.setString(2, OutboxAuditWriter.EVENT_TYPE)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                check(rs.getString(2) == ENTITY) { "entity of the row" }
                                add(mapper.readTree(rs.getString(1)))
                            }
                        }
                    }
                }
        }

    private fun JsonNode.shouldBeRefused(
        version: Int,
        reason: String,
    ) {
        this["actor"].asString() shouldBe USER
        this["action"].asString() shouldBe "uploadGstReturn.refused"
        this["scope"].asString() shouldBe "entity:E1/period:P1/version:$version"
        this["reason"].asString() shouldBe reason
        (this["priorState"] == null || this["priorState"].isNull) shouldBe true
    }

    /** The context of a success entry of the same entity, period and version, on a tenant of its own. */
    private fun successContext(version: Int): EventContext {
        val recording = RecordingWriter(realWriter)
        upload(UUID.randomUUID(), version, writer = recording).statusCode.value() shouldBe 201
        return recording.seen.single().second
    }

    private fun EventContext.shouldMatchSuccess(success: EventContext) {
        entity.value shouldBe ENTITY
        entity shouldBe success.entity
        docUuid shouldBe success.docUuid
        transactionDate shouldBe success.transactionDate
        aggregateKey shouldBe success.aggregateKey
        aggregateVersion shouldBe success.aggregateVersion
    }

    private fun nothingStored(tenant: UUID) {
        count("gst_return", tenant) shouldBe 0L
        audits(tenant).none { it["action"].asString() == "uploadGstReturn" } shouldBe true
    }

    @Test
    fun `INV-AC-30375 (a) an upload without the filing acknowledgement writes one refused entry PER-014`() {
        val t = UUID.randomUUID()
        val recording = RecordingWriter(realWriter)
        upload(t, 1, ack = null, writer = recording).statusCode.value() shouldBe 422
        val rows = audits(t)
        rows.size shouldBe 1
        rows[0].shouldBeRefused(1, "PER-014")
        nothingStored(t)
        recording.seen
            .single()
            .second
            .shouldMatchSuccess(successContext(1))
    }

    @Test
    fun `INV-AC-30375 (b) an upload of a lower version writes one refused entry SRT-008`() {
        val t = UUID.randomUUID()
        upload(t, 2).statusCode.value() shouldBe 201
        val before = audits(t).size
        val recording = RecordingWriter(realWriter)
        upload(t, 1, writer = recording).statusCode.value() shouldBe 409
        val rows = audits(t)
        rows.size shouldBe before + 1
        rows.last().shouldBeRefused(1, "SRT-008")
        rows.count { it["action"].asString() == "uploadGstReturn" } shouldBe 1
        count("gst_return", t) shouldBe 1L
        recording.seen
            .single()
            .second
            .shouldMatchSuccess(successContext(1))
    }

    @Test
    fun `INV-AC-30375 (c) an exception of the transaction block is rethrown and writes one refused entry`() {
        val t = UUID.randomUUID()
        val recording = RecordingWriter(realWriter)
        throwOnRecorded = true
        try {
            shouldThrow<Boom> { upload(t, 1, writer = recording) }
        } finally {
            throwOnRecorded = false
        }
        val rows = audits(t)
        rows.size shouldBe 1
        rows[0].shouldBeRefused(1, "Boom")
        nothingStored(t)
        recording.seen
            .single()
            .second
            .shouldMatchSuccess(successContext(1))
    }

    @Test
    fun `INV-AC-30375 (d) a refused call whose entry cannot be written throws and does not answer`() {
        val t = UUID.randomUUID()
        shouldThrow<AuditWriteFailed> { upload(t, 1, ack = null, writer = refusedFailingWriter) }
        audits(t).size shouldBe 0
        nothingStored(t)
    }

    @Test
    fun `INV-AC-30375 (e) a first upload and its replay write no refused entry`() {
        val t = UUID.randomUUID()
        upload(t, 1).statusCode.value() shouldBe 201
        upload(t, 1).statusCode.value() shouldBe 200
        val rows = audits(t)
        rows.size shouldBe 2
        rows.none { it["action"].asString().endsWith(".refused") } shouldBe true
    }
}
