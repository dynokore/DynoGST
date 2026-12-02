package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.reconciliation.adapters.events.OutboxGstReturnRecordedPublisher
import com.dynokore.gst.reconciliation.adapters.http.AttestAuthority
import com.dynokore.gst.reconciliation.adapters.http.AttestationRefusal
import com.dynokore.gst.reconciliation.adapters.http.AttestationRefusalCode
import com.dynokore.gst.reconciliation.adapters.http.ExportAuthority
import com.dynokore.gst.reconciliation.adapters.http.PendingRetryAfter
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationController
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.http.ReturnsController
import com.dynokore.gst.reconciliation.adapters.http.RunsController
import com.dynokore.gst.reconciliation.adapters.http.WorkPaperViewAuthority
import com.dynokore.gst.reconciliation.adapters.persistence.JooqReturnRecorded
import com.dynokore.gst.reconciliation.adapters.persistence.JooqReturnRecords
import com.dynokore.gst.reconciliation.adapters.persistence.JooqRunAttestationWriter
import com.dynokore.gst.reconciliation.adapters.persistence.QueueRunTrigger
import com.dynokore.gst.reconciliation.application.returns.GstReturnRecordedPublisher
import com.dynokore.gst.reconciliation.application.returns.ReturnRecords
import com.dynokore.gst.reconciliation.application.returns.RunTrigger
import com.dynokore.gst.reconciliation.application.returns.StoredReturn
import com.dynokore.gst.reconciliation.application.returns.UploadGstReturn
import com.dynokore.gst.reconciliation.application.run.GetReconciliation
import com.dynokore.gst.reconciliation.application.run.GetRun
import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.ListRuns
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.gst.reconciliation.application.run.ReturnRecorded
import com.dynokore.gst.reconciliation.application.run.RunItems
import com.dynokore.gst.reconciliation.application.workpaper.AnnotateVariance
import com.dynokore.gst.reconciliation.application.workpaper.ArtefactRecordedPublisher
import com.dynokore.gst.reconciliation.application.workpaper.AttestWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.GetWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.RunAttestationWriter
import com.dynokore.gst.reconciliation.application.workpaper.RunPreparers
import com.dynokore.gst.reconciliation.application.workpaper.SealWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.SealedRef
import com.dynokore.gst.reconciliation.application.workpaper.SealedWorkPapers
import com.dynokore.gst.reconciliation.application.workpaper.SingleAttestationPolicy
import com.dynokore.gst.reconciliation.application.workpaper.WorkPaperSource
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.export.RelaxedControlsSource
import com.dynokore.gst.reconciliation.application.workpaper.export.WorkPaperRenderer
import com.dynokore.gst.reconciliation.contract.model.AnnotateVarianceRequest
import com.dynokore.gst.reconciliation.contract.model.AttestWorkPaperRequest
import com.dynokore.gst.reconciliation.contract.model.GstReturnBox
import com.dynokore.gst.reconciliation.contract.model.UploadGstReturnRequest
import com.dynokore.gst.reconciliation.domain.boxes.UnmappedLine
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.auditlog.AuditedOperations
import com.dynokore.platform.auditlog.OutboxAuditWriter
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.outboxandqueue.JdbcWorkQueue
import com.dynokore.platform.outboxandqueue.LaneLimits
import com.dynokore.platform.outboxandqueue.LaneRateLimiter
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.outboxandqueue.StagedOutboxRow
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * For the controller fixtures that are about something else than the audit entry: accepts every entry and writes
 * nothing, so their outbox assertions stay about the domain events. The entry is proved by [OperationAuditEntryDbTest].
 */
object DiscardingAuditWriter : AuditWriter {
    override fun record(
        entry: AuditEntry,
        context: EventContext,
    ): Envelope =
        Envelope(
            id = EventId(UUID.randomUUID().toString()),
            source = "/gst/reconciliation-svc",
            type = OutboxAuditWriter.EVENT_TYPE,
            subject = context.aggregateKey,
            time = Instant.EPOCH,
            tenant = context.tenant,
            entity = context.entity,
            docUuid = context.docUuid,
            transactionDate = context.transactionDate,
            docSequence = null,
            instanceId = "test-instance",
            correlation = context.correlation,
            causation = context.causation,
            dataJson = "{}",
        )
}

/**
 * INV-AC-30198 (INV-T-30199) over the real database with the real [OutboxAuditWriter] over the real outbox writer:
 * a success or replay of `uploadGstReturn`, `annotateVariance` or `attestWorkPaper` commits exactly one
 * `AuditEntryRecorded` row with its change, a refusal none, and a failed write commits nothing. The stand-ins are the
 * authority decision, the preparer of a run and a work-paper source that counts the seal attempts.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class OperationAuditEntryDbTest : RunStoreDbFixture() {
    private data class Row(
        val data: JsonNode,
        val entity: String,
        val subject: String,
    ) {
        fun text(name: String): String = data[name].asString()

        /** The prior state, or null when the entry has none. A JSON tree: the store does not keep member order. */
        val priorState: JsonNode? get() = data["priorState"]
    }

    private inner class AnnotationTarget(
        val box: String = "1",
        val writer: AuditWriter = realWriter,
    )

    private val clock = Clock.fixed(Instant.parse("2026-11-19T10:00:00Z"), ZoneOffset.UTC)
    private val mapper = JsonMapper.builder().build()
    private val catalogue =
        EventCatalogue(
            listOf(
                entry(OutboxGstReturnRecordedPublisher.EVENT_TYPE, "gst.reconciliation.gst-return-recorded.v1"),
                entry(OutboxAuditWriter.EVENT_TYPE, "gst.platform.audit-entry-recorded.v1"),
            ),
        )

    private fun entry(
        type: String,
        topic: String,
    ) = CatalogueEntry(type, topic, setOf("reconciliation-svc"), contentTopic = false)

    private fun jdbcOutbox() =
        JdbcOutboxWriter(session.dsl(), "reconciliation", "reconciliation-svc", "test-instance", catalogue, clock)

    /** The real outbox writer, built over the connection of the transaction open on the calling thread. */
    private val outbox =
        object : OutboxWriter {
            override fun append(
                events: List<OutboundEvent>,
                context: EventContext,
            ): List<Envelope> = jdbcOutbox().append(events, context)

            override fun appendSequenced(
                type: String,
                context: EventContext,
                dataJson: (docSequence: Long) -> String,
            ): Envelope = jdbcOutbox().appendSequenced(type, context, dataJson)

            override fun stage(
                events: List<OutboundEvent>,
                context: EventContext,
            ): List<StagedOutboxRow> = jdbcOutbox().stage(events, context)
        }
    private val realWriter: AuditWriter = OutboxAuditWriter(outbox)

    /** Writes the real row and then fails, so the rollback has to take the audit row as well as the change. */
    private val failingWriter =
        object : AuditWriter {
            override fun record(
                entry: AuditEntry,
                context: EventContext,
            ): Envelope {
                realWriter.record(entry, context)
                throw AuditWriteFailed(IllegalStateException("forced audit failure"))
            }
        }

    private val records: ReturnRecords =
        object : ReturnRecords {
            override fun recorded(
                tenant: String,
                entityRef: String,
                periodRef: String,
            ) = JooqReturnRecords(session.dsl()).recorded(tenant, entityRef, periodRef)

            override fun insertIfAbsent(
                tenant: String,
                entityRef: String,
                periodRef: String,
                stored: StoredReturn,
            ) = JooqReturnRecords(session.dsl()).insertIfAbsent(tenant, entityRef, periodRef, stored)
        }

    private fun returns(writer: AuditWriter = realWriter): ReturnsController {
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

    private val annotations = LazyRunAnnotations { session.dsl() }
    private val attestations = LazyRunAttestations { session.dsl() }

    private fun reconciliation(writer: AuditWriter = realWriter) =
        ReconciliationController(
            GetReconciliation(reader, ReturnRecorded { t, e, p -> JooqReturnRecorded(session.dsl()).exists(t, e, p) }),
            session.runner,
            session.tenants,
            PendingRetryAfter(1),
            AnnotateVariance(reader, annotations, attestations, clock),
            GetRun(reader),
            ListIntraTenantPairs(PairingRecordsReader { _, _, _, _, _ -> error("this fixture never lists pairs") }),
            ReconciliationReadAuthority { _, _, _ -> error("this fixture never decides") },
            DefaultListableBeanFactory().getBeanProvider(HttpServletRequest::class.java),
            writer,
        )

    /** For each seal attempt, the attestation rows another connection sees at that moment: 1 means committed. */
    private val sealAttempts = mutableListOf<Any?>()
    private var preparer = "user-preparer"
    private var allowed = true

    private fun runs(writer: AuditWriter = realWriter): RunsController {
        val workPaper = GetWorkPaper(reader, annotations, attestations)
        val principal = EndUserPrincipal(USER, TenantId(UUID.randomUUID()), emptySet(), false)
        val request =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
                val asked = method.name == "getAttribute"
                principal.takeIf { asked && args?.get(0) == EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE }
            } as HttpServletRequest
        val beans = DefaultListableBeanFactory().apply { registerSingleton("request", request) }
        return RunsController(
            ListRuns(reader),
            GetRun(reader),
            workPaper,
            session.runner,
            session.tenants,
            AttestWorkPaper(
                reader,
                workPaper,
                RunPreparers { _, _ -> preparer },
                SingleAttestationPolicy { _, _, _ -> null },
                attestations,
                RunAttestationWriter { t, r, s -> JooqRunAttestationWriter(session.dsl()).insert(t, r, s) },
                clock,
            ),
            countingSeal(),
            AttestAuthority { _, _, _ -> allowed },
            beans.getBeanProvider(HttpServletRequest::class.java),
            unusedExport(workPaper),
            ExportAuthority { _, _, _ -> false },
            unusedAuditedOperations,
            WorkPaperViewAuthority { _, _ -> true },
            writer,
            ReconciliationReadAuthority { _, _, _ -> error("this fixture never decides a read") },
        )
    }

    private fun countingSeal() =
        SealWorkPaper(
            WorkPaperSource { _, run ->
                sealAttempts +=
                    scalar("select count(*) from reconciliation.work_paper_attestation where run_id = '$run'")
                null
            },
            object : SealedWorkPapers {
                override fun latest(
                    tenant: String,
                    runId: String,
                ): SealedRef? = null

                override fun put(
                    tenant: String,
                    entityRef: String,
                    runId: String,
                    sealVersion: Int,
                    bytes: ByteArray,
                ): String = error("this fixture stores no seal")
            },
            ArtefactRecordedPublisher { _, _, _, _, _ -> error("this fixture publishes no seal") },
        )

    private fun unusedExport(workPaper: GetWorkPaper) =
        ExportWorkPaper(
            workPaper,
            annotations,
            RunItems { _, _ -> error("this fixture never exports") },
            RelaxedControlsSource { _, _, _ -> error("this fixture never exports") },
            WorkPaperRenderer { _, _ -> error("this fixture never exports") },
            clock,
        )

    private val unusedAuditedOperations =
        object : AuditedOperations {
            override fun <T> change(
                entry: AuditEntry,
                context: EventContext,
                block: () -> T,
            ): T = error("these operations do not use AuditedOperations")

            override fun <T> read(
                entry: AuditEntry,
                context: EventContext,
                block: () -> T,
            ): T = error("these operations do not use AuditedOperations")
        }

    private fun upload(
        tenant: UUID,
        version: Int,
        form: UploadGstReturnRequest.FormType = UploadGstReturnRequest.FormType.F5,
        ack: String? = "ACK-$version",
        writer: AuditWriter = realWriter,
    ) = asTenant(tenant) {
        returns(writer).uploadGstReturn(
            ENTITY,
            PERIOD,
            UploadGstReturnRequest(
                version = version,
                formType = form,
                filedAt = OffsetDateTime.parse("2026-04-20T08:00:00Z"),
                boxes = listOf(GstReturnBox("1", BigDecimal("100.00"))),
                filingAcknowledgement = ack,
                preparer = "Preparer P",
            ),
        )
    }

    private fun annotate(
        tenant: UUID,
        run: String,
        cls: String?,
        references: List<String>,
        target: AnnotationTarget = AnnotationTarget(),
    ) = asTenant(tenant) {
        reconciliation(target.writer).annotateVariance(
            UUID.fromString(run),
            target.box,
            AnnotateVarianceRequest(references, cls),
        )
    }

    private fun attest(
        tenant: UUID,
        run: String,
        writer: AuditWriter = realWriter,
    ) = asTenant(tenant) { runs(writer).attestWorkPaper(UUID.fromString(run), AttestWorkPaperRequest(false)) }

    /** A recorded run; Box 1 has the given unexplained residual. */
    private fun seedRun(
        tenant: UUID,
        residual: String = "10.00",
    ): String {
        storeReturn(tenant)
        val lines = listOf(line(comparison("1", "100.00", "90.00", "10.00"), residual))
        val completed =
            outcome(lines = lines).copy(unmappedLines = listOf(UnmappedLine(UUID.randomUUID().toString(), 1, 3, "XX")))
        return record(tenant, "2026-11-19T09:00:00Z", completed).runId
    }

    private fun audits(tenant: UUID): List<Row> =
        ReconciliationDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select data::text, entity_ref, subject from reconciliation.outbox " +
                        "where tenant_id = ? and type = ? order by seq",
                ).use { st ->
                    st.setObject(1, tenant)
                    st.setString(2, OutboxAuditWriter.EVENT_TYPE)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(Row(mapper.readTree(rs.getString(1)), rs.getString(2), rs.getString(3)))
                            }
                        }
                    }
                }
        }

    private fun Row.shouldBeEntry(
        action: String,
        scope: String,
        reason: String,
        priorState: String?,
    ) {
        text("actor") shouldBe USER
        text("action") shouldBe action
        text("scope") shouldBe scope
        text("reason") shouldBe reason
        this.priorState shouldBe priorState?.let { mapper.readTree(it) }
        entity shouldBe ENTITY
    }

    private fun Row.shouldBeUpload(
        version: Int,
        priorState: String?,
    ) = shouldBeEntry(
        "uploadGstReturn",
        "entity:E1/period:P1/version:$version",
        "E1/P1/$version",
        priorState,
    )

    @Test
    fun `INV-AC-30198 (a) a first upload and later versions write one entry each with the earlier version`() {
        val t = UUID.randomUUID()
        upload(t, 1).statusCode.value() shouldBe 201
        audits(t).size shouldBe 1
        upload(t, 2, UploadGstReturnRequest.FormType.F7).statusCode.value() shouldBe 201
        audits(t).size shouldBe 2
        upload(t, 3).statusCode.value() shouldBe 201
        val rows = audits(t)
        rows.size shouldBe 3
        rows[0].shouldBeUpload(1, """{"previous":null}""")
        rows[1].shouldBeUpload(2, """{"previous":{"version":1,"formType":"F5"}}""")
        // the highest of the two recorded versions, not the first one
        rows[2].shouldBeUpload(3, """{"previous":{"version":2,"formType":"F7"}}""")
    }

    @Test
    fun `INV-AC-30198 (b) a repeated upload writes one more entry with no prior state and no second return row`() {
        val t = UUID.randomUUID()
        upload(t, 1)
        upload(t, 1).statusCode.value() shouldBe 200
        val rows = audits(t)
        rows.size shouldBe 2
        rows[1].shouldBeUpload(1, null)
        count("gst_return", t) shouldBe 1L
    }

    @Test
    fun `INV-AC-30198 (c) an upload without acknowledgement or of a lower version writes no upload entry`() {
        val t = UUID.randomUUID()

        fun uploads() = audits(t).count { it.text("action") == "uploadGstReturn" }

        fun refused() = audits(t).count { it.text("action") == "uploadGstReturn.refused" }
        upload(t, 2, ack = null).statusCode.value() shouldBe 422
        uploads() shouldBe 0
        refused() shouldBe 1
        upload(t, 2).statusCode.value() shouldBe 201
        upload(t, 1).statusCode.value() shouldBe 409
        uploads() shouldBe 1
        refused() shouldBe 2
    }

    @Test
    fun `INV-AC-30198 (d) an annotation and its change write the earlier record and a repeat writes none`() {
        val t = UUID.randomUUID()
        val run = seedRun(t)
        val upper = UUID.fromString(run).toString().uppercase()
        annotate(t, upper, "TIMING_DIFFERENCE", listOf("DOC-1", "DOC-2")).statusCode.value() shouldBe 200
        audits(t).size shouldBe 1
        annotate(t, run, null, listOf("DOC-3")).statusCode.value() shouldBe 200
        audits(t).size shouldBe 2
        annotate(t, run, "TIMING_DIFFERENCE", listOf("DOC-4")).statusCode.value() shouldBe 200
        annotate(t, run, "TIMING_DIFFERENCE", listOf("DOC-4")).statusCode.value() shouldBe 200
        val rows = audits(t)
        rows.size shouldBe 4
        val priorStates =
            listOf(
                """{"previous":null}""",
                """{"previous":{"varianceClass":"TIMING_DIFFERENCE","references":["DOC-1","DOC-2"]}}""",
                """{"previous":{"varianceClass":null,"references":["DOC-3"]}}""",
                null,
            )
        val id = run.lowercase()
        rows.zip(priorStates).forEach { (row, prior) ->
            row.shouldBeEntry("annotateVariance", "run:$id/box:1", "$id/1", prior)
            row.subject shouldBe id
        }
        count("work_paper_annotation", t) shouldBe 3L
    }

    @Test
    fun `INV-AC-30198 (e) a refused or not found annotation writes no entry`() {
        val t = UUID.randomUUID()
        val run = seedRun(t, residual = "0.00")
        annotate(t, run, "BUYER_REJECTED", listOf("DOC-1")).statusCode.value() shouldBe 422
        annotate(t, run, "TIMING_DIFFERENCE", emptyList()).statusCode.value() shouldBe 400
        annotate(t, run, "TIMING_DIFFERENCE", listOf("DOC-1"), AnnotationTarget(box = "9")).statusCode.value() shouldBe
            404
        annotate(t, UUID.randomUUID().toString(), "TIMING_DIFFERENCE", listOf("DOC-1")).statusCode.value() shouldBe 404
        audits(t).size shouldBe 0
        attest(t, run).statusCode.value() shouldBe 200
        annotate(t, run, "TIMING_DIFFERENCE", listOf("DOC-1")).statusCode.value() shouldBe 409
        audits(t).map { it.text("action") } shouldBe listOf("attestWorkPaper")
    }

    @Test
    fun `INV-AC-30198 (f) an attestation and its repeat write one entry each`() {
        val t = UUID.randomUUID()
        val run = seedRun(t, residual = "0.00")
        val id = run.lowercase()
        attest(t, UUID.fromString(run).toString().uppercase()).statusCode.value() shouldBe 200
        audits(t).size shouldBe 1
        // the seal runs after the commit: another connection sees the attestation when it starts
        sealAttempts shouldBe listOf<Any?>(1L)
        attest(t, run).statusCode.value() shouldBe 200
        val rows = audits(t)
        rows.size shouldBe 2
        rows[0].shouldBeEntry("attestWorkPaper", "run:$id", id, """{"previous":null}""")
        rows[1].shouldBeEntry("attestWorkPaper", "run:$id", id, null)
        count("work_paper_attestation", t) shouldBe 1L
    }

    @Test
    fun `INV-AC-30198 (g) an attestation refused or denied writes no entry`() {
        val t = UUID.randomUUID()
        val run = seedRun(t, residual = "0.00")
        preparer = USER
        shouldThrow<AttestationRefusal> { attest(t, run) }.code shouldBe AttestationRefusalCode.SEPARATION_OF_DUTIES
        preparer = "user-preparer"
        allowed = false
        shouldThrow<AttestationRefusal> { attest(t, run) }.code shouldBe AttestationRefusalCode.ACCESS_DENIED
        audits(t).size shouldBe 0
        count("work_paper_attestation", t) shouldBe 0L
    }

    @Test
    fun `INV-AC-30198 (h) an upload whose audit entry cannot be written commits nothing`() {
        val t = UUID.randomUUID()
        shouldThrow<AuditWriteFailed> { upload(t, 1, writer = failingWriter) }
        listOf("gst_return", "gst_return_box", "work_queue", "outbox").forEach { count(it, t) shouldBe 0L }
    }

    @Test
    fun `INV-AC-30198 (h) an annotation whose audit entry cannot be written commits nothing`() {
        val t = UUID.randomUUID()
        val run = seedRun(t)
        val outboxBefore = count("outbox", t)
        val queueBefore = count("work_queue", t)
        shouldThrow<AuditWriteFailed> {
            annotate(t, run, "TIMING_DIFFERENCE", listOf("DOC-1"), AnnotationTarget(writer = failingWriter))
        }
        count("work_paper_annotation", t) shouldBe 0L
        count("outbox", t) shouldBe outboxBefore
        count("work_queue", t) shouldBe queueBefore
    }

    @Test
    fun `INV-AC-30198 (h) an attestation whose audit entry cannot be written commits and seals nothing`() {
        val t = UUID.randomUUID()
        val run = seedRun(t, residual = "0.00")
        val outboxBefore = count("outbox", t)
        val queueBefore = count("work_queue", t)
        shouldThrow<AuditWriteFailed> { attest(t, run, writer = failingWriter) }
        count("work_paper_attestation", t) shouldBe 0L
        count("work_paper_seal", t) shouldBe 0L
        count("outbox", t) shouldBe outboxBefore
        count("work_queue", t) shouldBe queueBefore
        sealAttempts shouldBe emptyList<Any?>()
    }

    @Test
    fun `INV-AC-30198 (i) a reference with a quotation mark and a backslash is read back unchanged`() {
        val t = UUID.randomUUID()
        val run = seedRun(t)
        val reference = """DOC "7" \ end","references":["forged"""
        annotate(t, run, "TIMING_DIFFERENCE", listOf(reference))
        annotate(t, run, "TIMING_DIFFERENCE", listOf("DOC-2"))
        val earlier = audits(t)[1].data["priorState"]["previous"]["references"]
        earlier.size() shouldBe 1
        earlier[0].asString() shouldBe reference
    }
}
