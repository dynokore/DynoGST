package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.domain.rate.ExchangeRate
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.tenancykernel.TenantContext
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * The one audit entry of a stored manual rate (INV-T-30520, INV-REQ-2588), through audit-log in the transaction of the
 * new revision. The actor is the acting user ID (never a role, INV-Q-10647); the reason is the `Idempotency-Key` of the
 * call; the prior state is the earlier revision, or none for the first one. The command names no registered entity, so
 * the entry is tenant-wide and ordered under its scope.
 */
class ManualRateEntryAudit(
    private val writer: AuditWriter,
    private val tenants: TenantContext,
    private val mapper: ObjectMapper,
) {
    fun entered(
        actor: String,
        idempotencyKey: UUID,
        stored: ExchangeRate,
        previous: ExchangeRate?,
    ) {
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
        val causation = CorrelationContext.currentCausationId()?.value ?: correlation
        val scope = "exchange-rate:${stored.source}/${stored.baseCurrency}/${stored.quoteCurrency}/${stored.date}"
        writer.record(
            AuditEntry(
                actor = actor,
                action = ACTION,
                scope = scope,
                reason = idempotencyKey.toString(),
                priorStateJson = previous?.let(::priorState),
            ),
            EventContext(
                tenant = tenants.current(),
                entity = EntityRef.TENANT_WIDE,
                docUuid = null,
                transactionDate = null,
                aggregateKey = scope,
                aggregateVersion = null,
                correlation = CorrelationId(correlation),
                causation = CausationId(causation),
            ),
        )
    }

    private fun priorState(previous: ExchangeRate): String {
        val state = mapper.createObjectNode()
        state
            .putObject("previous")
            .put("revision", previous.revision)
            .put("rate", previous.rate.toPlainString())
            .put("provenance", previous.provenance.name)
            .put("evidenceRef", previous.evidenceRef)
            .put("importId", previous.importId)
        return mapper.writeValueAsString(state)
    }

    companion object {
        const val ACTION = "enterRate"
    }
}
