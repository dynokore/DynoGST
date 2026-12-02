package com.dynokore.gst.submission.adapters

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.submission.adapters.http.ReadinessController
import com.dynokore.gst.submission.adapters.persistence.JooqFilingDueDates
import com.dynokore.gst.submission.adapters.persistence.JooqFilingFactStore
import com.dynokore.gst.submission.application.filing.AmbiguousDueDateException
import com.dynokore.gst.submission.application.filing.ConfirmFiling
import com.dynokore.gst.submission.application.filing.ConfirmFilingActions
import com.dynokore.gst.submission.application.filing.FilerOptionsAt
import com.dynokore.gst.submission.application.filing.FilingDueDates
import com.dynokore.gst.submission.application.filing.GateModesAt
import com.dynokore.gst.submission.application.gate.LatestChecks
import com.dynokore.gst.submission.application.readiness.GetLatestReadinessCheck
import com.dynokore.gst.submission.application.readiness.ReleasedOverrideChecks
import com.dynokore.gst.submission.contract.model.ConfirmFilingRequest
import com.dynokore.gst.submission.domain.filer.FilerOption
import com.dynokore.gst.submission.domain.gate.CheckVerdict
import com.dynokore.gst.submission.domain.gate.GateMode
import com.dynokore.gst.submission.domain.gate.LatestCheck
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.auditlog.OutboxAuditWriter
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.PeriodErrorCode
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.identity.MachineTokenFilter
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.MachineEntityCoverage
import com.dynokore.platform.serviceruntime.replica.MachinePrincipalFixtures
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import jakarta.servlet.http.HttpServletRequest
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * The audit entry of `confirmFiling` by a machine principal over the real database and the real `OutboxAuditWriter`
 * (INV-AC-30372, INV-REQ-587): one `confirmFiling` row in the transaction of the filing fact, one
 * `confirmFiling.refused` row after refused or failed work, none for a person.
 */
class ConfirmFilingAuditDbTest {
    private val clock = Clock.fixed(Instant.parse("2026-04-10T00:00:00Z"), ZoneOffset.UTC)
    private val deadline = Deadline.after(Duration.ofSeconds(30), clock)
    private val tenantId: UUID = UUID.randomUUID()
    private val tenant = TenantId(tenantId)
    private val mapper = JsonMapper.builder().build()
    private val connection: Connection =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).also { it.autoCommit = false }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = tenant

            override fun currentActor(): String? = null

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    /** One tenant transaction per outermost call; a nested call joins it, as the production runner does. */
    private var depth = 0
    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                if (depth > 0) return block()
                depth++
                try {
                    SignedBindings.bind(connection, tenantId)
                    return block().also { connection.commit() }
                } catch (failure: Throwable) {
                    connection.rollback()
                    throw failure
                } finally {
                    depth--
                }
            }
        }

    /** The real writer behind a decorator that records every context and optionally fails every write. */
    private class Recording(
        private val real: AuditWriter,
    ) : AuditWriter {
        val contexts = mutableListOf<EventContext>()
        var failing = false

        override fun record(
            entry: AuditEntry,
            context: EventContext,
        ): Envelope {
            contexts += context
            check(!failing) { "the audit store is down" }
            return real.record(entry, context)
        }
    }

    private val outbox =
        JdbcOutboxWriter(
            dsl,
            "submission",
            "submission-svc",
            "test-instance",
            EventCatalogue(
                listOf(
                    CatalogueEntry(
                        "com.dynokore.gst.platform.AuditEntryRecorded.v1",
                        "gst.platform.audit-entry-recorded.v1",
                        setOf(CatalogueEntry.EVERY_SERVICE),
                        contentTopic = false,
                        recordTopic = true,
                        retainedWhileResolvable = false,
                    ),
                ),
            ),
            Clock.systemUTC(),
        )
    private val writer = Recording(OutboxAuditWriter(outbox))

    private val roleMap =
        OperationRoleMap { key ->
            OperationRoles.rolesFor(DeploymentForm.SAAS, key).mapValues { CellAllowance.valueOf(it.value.name) }
        }
    private val replica =
        AuthorityReplica(clock, roleMap).also {
            it.onSnapshotComplete(0)
            it.accept(
                AuthorityChanged(
                    tenant,
                    "u1",
                    3,
                    AuthorityRecord.RoleGrantRecord(
                        "g-u1",
                        RoleGrantState.ACTIVE,
                        RoleGrant(
                            roleMap
                                .rolesFor(ConfirmFilingActions.PERSON)
                                .keys
                                .sorted()
                                .first(),
                            GrantScope.ENTITY,
                            "E",
                            clock.instant().minusSeconds(60),
                        ),
                    ),
                ),
            )
        }
    private val realDueDates = JooqFilingDueDates(dsl, tenants)
    private val dueDates =
        FilingDueDates { entity, period ->
            if (period == "P3") throw AmbiguousDueDateException("two dates") else realDueDates.dueDateOf(entity, period)
        }
    private val latest =
        object : LatestChecks {
            override fun latest(
                entityRef: String,
                periodRef: String,
            ) = LatestCheck("chk-1", if (periodRef == "P4") CheckVerdict.NOT_READY else CheckVerdict.READY)

            override fun knownCheckIds(
                entityRef: String,
                periodRef: String,
            ): Set<String> = emptySet()
        }
    private val useCase =
        ConfirmFiling(
            replica,
            dueDates,
            GateModesAt { _, _ -> GateMode.BLOCKING },
            latest,
            ReleasedOverrideChecks { _, _ -> emptySet() },
            JooqFilingFactStore(dsl, tenants, clock),
            FilerOptionsAt { _, _, _ -> FilerOption.DERIVED },
        )

    init {
        listOf("P", "P3", "P4").forEach { period ->
            owner(
                "insert into submission.period_due_date (tenant_id, entity_ref, period_ref, filing_due_date, " +
                    "due_date_version) values ('$tenantId', 'E', '$period', date '2026-04-30', 1)",
            )
        }
    }

    @AfterEach
    fun cleanUp() {
        connection.close()
        listOf("filing_fact", "period_due_date", "outbox", "outbox_sequence").forEach {
            owner("delete from submission.$it where tenant_id = '$tenantId'")
        }
    }

    private fun owner(sql: String) = SubmissionDb.superuser().use { c -> c.createStatement().use { it.execute(sql) } }

    private fun ownerRows(sql: String): List<List<String?>> =
        SubmissionDb.superuser().use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    generateSequence { if (rs.next()) (1..rs.metaData.columnCount).map { rs.getString(it) } else null }
                        .toList()
                }
            }
        }

    private fun facts(): Int =
        ownerRows("select count(*) from submission.filing_fact where tenant_id = '$tenantId'")
            .single()
            .single()
            .let { checkNotNull(it) }
            .toInt()

    /** The audit rows of the tenant in write order: the payload members, the row columns and the causation. */
    private fun auditRows(): List<Map<String, String?>> =
        ownerRows(
            "select data::text, topic, type, entity_ref, subject, doc_uuid::text, transaction_date::text, " +
                "causation_id, correlation_id from submission.outbox where tenant_id = '$tenantId' order by seq",
        ).map { row ->
            val payload = mapper.readTree(row[0])
            mapOf(
                "actor" to payload["actor"]?.asString(),
                "action" to payload["action"]?.asString(),
                "scope" to payload["scope"]?.asString(),
                "reason" to payload["reason"]?.asString(),
                "priorState" to payload["priorState"]?.toString(),
                "topic" to row[1],
                "type" to row[2],
                "entity" to row[3],
                "subject" to row[4],
                "doc" to row[5],
                "date" to row[6],
                "causation" to row[7],
                "correlation" to row[8],
            )
        }

    private fun machine(
        id: String,
        coverage: String = "E",
    ) = MachinePrincipalFixtures.machine(id, tenant, MachineEntityCoverage.Entity(coverage), "filing-workflow")

    private fun controller(
        machine: Principal? = null,
        user: EndUserPrincipal? = null,
    ): ReadinessController {
        val request =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
                check(method.name == "getAttribute") { "unexpected request call ${method.name}" }
                when (args[0]) {
                    EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE -> user
                    MachineTokenFilter.PRINCIPAL_ATTRIBUTE -> machine
                    else -> null
                }
            } as HttpServletRequest
        return ReadinessController(
            GetLatestReadinessCheck(unusedOf(), unusedOf()),
            object : ObjectProvider<HttpServletRequest> {
                override fun getObject(): HttpServletRequest = request
            },
            DrainFixture().preview(),
            DrainFixture().drain(),
            useCase,
            runner,
            ZoneId.of("Asia/Singapore"),
            unusedFilingGateOverrides(),
            writer,
        )
    }

    private fun confirm(
        c: ReadinessController,
        period: String = "P",
        ack: String = "A1",
    ) = CurrentDeadline.callWith(deadline) {
        c.confirmFiling(
            "E",
            period,
            ConfirmFilingRequest(OffsetDateTime.parse("2026-04-28T20:00:00Z"), ack, null, false),
        )
    }

    /** Every member of the entry of item 3 of the task, compared one by one; the reason is the literal expected. */
    private fun assertRow(
        row: Map<String, String?>,
        actor: String,
        action: String,
        reason: String,
        period: String = "P",
    ) {
        row["actor"] shouldBe actor
        row["action"] shouldBe action
        row["scope"] shouldBe "entity:E/period:$period"
        row["reason"] shouldBe reason
        row["priorState"] shouldBe null
        row["topic"] shouldBe "gst.platform.audit-entry-recorded.v1"
        row["type"] shouldBe "com.dynokore.gst.platform.AuditEntryRecorded.v1"
        row["entity"] shouldBe "E"
        row["subject"] shouldBe "E/$period"
        row["doc"] shouldBe null
        row["date"] shouldBe null
        row["causation"] shouldBe "confirmFiling:E/$period"
        checkNotNull(row["correlation"]).isNotBlank() shouldBe true
    }

    private fun assertContexts(period: String = "P") {
        writer.contexts.forEach { context ->
            context.tenant shouldBe tenant
            context.entity shouldBe EntityRef("E")
            context.docUuid shouldBe null
            context.transactionDate shouldBe null
            context.aggregateKey shouldBe "E/$period"
            context.aggregateVersion shouldBe null
            context.causation shouldBe CausationId("confirmFiling:E/$period")
            context.correlation.value.isNotBlank() shouldBe true
        }
    }

    @Test
    fun `INV-AC-30372 a first call and a repeat each write one confirmFiling row and the fact is stored once`() {
        val c = controller(machine("mp-1"))
        confirm(c).statusCode.value() shouldBe 200
        confirm(c).statusCode.value() shouldBe 200
        val rows = auditRows()
        rows.size shouldBe 2
        rows.forEach { assertRow(it, "mp-1", "confirmFiling", "E/P") }
        writer.contexts.size shouldBe 2
        assertContexts()
        facts() shouldBe 1
    }

    private fun assertRefused(
        c: ReadinessController,
        period: String,
        ack: String,
        reason: String,
        actor: String,
    ) {
        assertThrows<RuntimeException> { confirm(c, period, ack) }
        val rows = auditRows()
        rows.size shouldBe 1
        assertRow(rows.single(), actor, "confirmFiling.refused", reason, period)
        writer.contexts.size shouldBe 1
        assertContexts(period)
        facts() shouldBe 0
    }

    @Test
    fun `INV-AC-30372 b a blank acknowledgement reference writes one refused row with SRT-001`() {
        assertRefused(controller(machine("mp-2")), "P", " ", "SRT-001", "mp-2")
        ClosedErrorCode.CONTRACT_VIOLATION.code shouldBe "SRT-001"
    }

    // The case "Forbidden with mayPerform" is deliberately absent (ruling INV-CS-31779, option 1):
    // the replica pinned in this repository grants a machine principal by kind, so that result
    // cannot occur for a machine through the real use case.
    // No production class is opened and no port is added to reach it.
    @Test
    fun `INV-AC-30372 b a denied permission without mayPerform writes one refused row with SRT-004`() {
        assertRefused(controller(machine("mp-3", "E2")), "P", "A1", "SRT-004", "mp-3")
        ClosedErrorCode.ACCESS_DENIED.code shouldBe "SRT-004"
    }

    @Test
    fun `INV-AC-30372 b no due date writes one refused row with SRT-005`() {
        assertRefused(controller(machine("mp-4")), "P2", "A1", "SRT-005", "mp-4")
        ClosedErrorCode.NOT_FOUND.code shouldBe "SRT-005"
    }

    @Test
    fun `INV-AC-30372 b the filing gate writes one refused row with PER-001`() {
        assertRefused(controller(machine("mp-5")), "P4", "A1", "PER-001", "mp-5")
        PeriodErrorCode.PERIOD_NOT_READY.code shouldBe "PER-001"
    }

    @Test
    fun `INV-AC-30372 c an exception of the use case writes one refused row with the class name and no fact`() {
        val failure = assertThrows<AmbiguousDueDateException> { confirm(controller(machine("mp-6")), "P3") }
        failure.message shouldBe "two dates"
        val rows = auditRows()
        rows.size shouldBe 1
        assertRow(rows.single(), "mp-6", "confirmFiling.refused", "AmbiguousDueDateException", "P3")
        writer.contexts.size shouldBe 1
        assertContexts("P3")
        facts() shouldBe 0
    }

    @Test
    fun `INV-AC-30372 d a writer that fails on a call that would succeed stores no fact and no success`() {
        writer.failing = true
        val failure = assertThrows<IllegalStateException> { confirm(controller(machine("mp-7"))) }
        failure.message shouldBe "the audit store is down"
        facts() shouldBe 0
        auditRows().size shouldBe 0
    }

    @Test
    fun `INV-AC-30372 e a person writes no row and the filing fact is stored`() {
        val person = EndUserPrincipal("u1", tenant, setOf(EntityRef("E")), true)
        confirm(controller(user = person)).statusCode.value() shouldBe 200
        auditRows().size shouldBe 0
        writer.contexts.size shouldBe 0
        facts() shouldBe 1
    }
}
