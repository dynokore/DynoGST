package com.dynokore.gst.payload.adapters.audit

import com.dynokore.gst.payload.application.apcheck.ApCheckAudit
import com.dynokore.gst.payload.domain.ApCheckRecord
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.tenancykernel.TenantContext
import java.util.UUID

/**
 * Writes the audit entry of an AP-check record through audit-log (INV-REQ-1311 behavior 4): `AuditWriter.record`
 * stages one `AuditEntryRecorded` row in the outbox of the transaction the record store uses, so the entry commits
 * with the record or vanishes with it. [AuditEntry.actor] is the acting user ID, never a role (INV-Q-10647).
 * `AuditWriteFailed` propagates: the transaction rolls back.
 */
class OutboxApCheckAudit(
    private val writer: AuditWriter,
    private val tenants: TenantContext,
) : ApCheckAudit {
    override fun recorded(
        entityRef: String,
        record: ApCheckRecord,
    ) {
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
        val causation = CorrelationContext.currentCausationId()?.value ?: correlation
        writer.record(
            AuditEntry(
                actor = record.actorUserId,
                action = ACTION_RECORDED,
                scope = "$entityRef:${record.connectionRef}",
                reason = null,
                priorStateJson = null,
            ),
            EventContext(
                tenant = tenants.current(),
                entity = EntityRef(entityRef),
                docUuid = null,
                transactionDate = null,
                aggregateKey = "$entityRef:${record.connectionRef}",
                aggregateVersion = 1L,
                correlation = CorrelationId(correlation),
                causation = CausationId(causation),
            ),
        )
    }

    companion object {
        const val ACTION_RECORDED = "ap-check-recorded"
    }
}
