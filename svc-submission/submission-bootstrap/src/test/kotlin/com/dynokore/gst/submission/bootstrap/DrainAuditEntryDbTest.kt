package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Outbox
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.records.OutboxRecord
import com.dynokore.gst.submission.application.drain.DrainAuthority
import com.dynokore.gst.submission.application.drain.DrainConfig
import com.dynokore.gst.submission.application.drain.DrainPeriod
import com.dynokore.gst.submission.application.drain.DrainRequest
import com.dynokore.gst.submission.application.drain.DrainSelection
import com.dynokore.gst.submission.application.drain.NextDespatch
import com.dynokore.gst.submission.application.drain.ResidualSource
import com.dynokore.gst.submission.application.readiness.RunReadiness
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.DrainOrderAssigner
import com.dynokore.platform.serviceruntime.replica.AuthorityDecision
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.MachineEntityCoverage
import com.dynokore.platform.serviceruntime.replica.MachinePrincipalFixtures
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The start entry of a drain by a machine principal over the real database and the context's own `AuditWriter` bean
 * (INV-AC-30370, INV-REQ-587).
 */
class DrainAuditEntryDbTest {
    @Test
    fun `INV-AC-30370 f an allowed drain by a machine leaves the committed outbox row with the fields of the entry`(
        @TempDir dir: Path,
    ) {
        SubmissionContext.online(dir).run { context ->
            context.startupFailure.let { it shouldBe null }
            val tenant = TenantId(UUID.randomUUID())
            val entity = "E-${UUID.randomUUID()}"
            drainAsMachine(context, tenant, entity)
            val start = startRow(context, tenant, entity)
            start.topic shouldBe "gst.platform.audit-entry-recorded.v1"
            start.subject shouldBe "$entity/2026-Q1"
            start.docUuid shouldBe null
            start.transactionDate shouldBe null
            start.causationId shouldBe "drainPeriod:$entity/2026-Q1"
            checkNotNull(start.correlationId).isNotBlank() shouldBe true
            val payload = JsonMapper.builder().build().readTree(checkNotNull(start.data).data())
            payload["actor"].asString() shouldBe "machine-30370"
            payload["action"].asString() shouldBe "drainPeriod"
            payload["scope"].asString() shouldBe "entity:$entity/period:2026-Q1"
            payload["reason"].asString() shouldBe "$entity/2026-Q1"
            payload.has("priorState") shouldBe false
        }
    }

    private fun drainAsMachine(
        context: ApplicationContext,
        tenant: TenantId,
        entity: String,
    ) {
        val tenants = context.getBean(TenantContext::class.java)
        val principal =
            MachinePrincipalFixtures.machine(
                "machine-30370",
                tenant,
                MachineEntityCoverage.Entity(entity),
                "drain-runner",
            )
        val drain =
            DrainPeriod(
                DrainAuthority { _, _ -> AuthorityDecision(true, DecisionSource.LOCAL, DecisionReason.GRANTED) },
                context.getBean(DrainSelection::class.java),
                context.getBean(DrainOrderAssigner::class.java),
                NextDespatch { null },
                context.getBean(ResidualSource::class.java),
                context.getBean(RunReadiness::class.java),
                tenants,
                context.getBean(TransactionRunner::class.java),
                DrainConfig(1),
                Clock.systemUTC(),
                context.getBean(AuditWriter::class.java),
            )
        tenants.bind(tenant, "svc:submission-svc") {
            drain.run(
                DrainRequest(tenant, principal, entity, "2026-Q1"),
                Deadline.after(Duration.ofSeconds(30), Clock.systemUTC()),
            )
        }
    }

    private fun startRow(
        context: ApplicationContext,
        tenant: TenantId,
        entity: String,
    ): OutboxRecord =
        context.getBean(TenantContext::class.java).bind(tenant, "svc:submission-svc") {
            context.getBean(TransactionRunner::class.java).inTransaction {
                context
                    .getBean(DSLContext::class.java)
                    .selectFrom(Outbox.OUTBOX)
                    .where(Outbox.OUTBOX.TYPE.eq("com.dynokore.gst.platform.AuditEntryRecorded.v1"))
                    .and(Outbox.OUTBOX.ENTITY_REF.eq(entity))
                    .orderBy(Outbox.OUTBOX.SEQ)
                    .fetch()
                    .first()
            }
        }
}
