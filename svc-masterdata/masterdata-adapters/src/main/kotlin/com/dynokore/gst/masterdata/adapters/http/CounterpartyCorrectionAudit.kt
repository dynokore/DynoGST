package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.application.counterparty.CorrectionCommand
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.tenancykernel.TenantContext
import tools.jackson.databind.node.JsonNodeFactory
import java.util.UUID

/**
 * One audit entry per applied privacy correction (INV-T-27119, INV-REQ-886), through audit-log in the transaction of
 * the appended version. The actor is the acting user ID (never a role, INV-Q-10647); the reason names the case id and
 * the field name, followed by the reason text of the actor, unchanged (INV-REQ-2588). The prior state only identifies
 * the superseded version by counterparty reference and number. The service adds neither the old nor the new value to
 * either (NIST SP 800-53 AU-3(3)).
 */
class CounterpartyCorrectionAudit(
    private val writer: AuditWriter,
    private val tenants: TenantContext,
) {
    /** [appendedVersion] is the number of the version this correction appended; versions have no gaps. */
    fun corrected(
        command: CorrectionCommand,
        actorReason: String,
        appendedVersion: Long,
    ) {
        val counterpartyRef = command.party.value
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
        val causation = CorrelationContext.currentCausationId()?.value ?: correlation
        writer.record(
            AuditEntry(
                actor = command.actor,
                action = ACTION,
                scope = command.entity,
                reason = "privacy case ${command.caseId}: field ${command.field.name} corrected: $actorReason",
                priorStateJson = priorState(counterpartyRef, appendedVersion - 1),
            ),
            EventContext(
                tenant = tenants.current(),
                entity = EntityRef(command.entity),
                docUuid = null,
                transactionDate = null,
                aggregateKey = counterpartyRef,
                aggregateVersion = null,
                correlation = CorrelationId(correlation),
                causation = CausationId(causation),
            ),
        )
    }

    private fun priorState(
        counterpartyRef: String,
        version: Long,
    ): String {
        val state = JsonNodeFactory.instance.objectNode()
        state.putObject("previous").put("counterpartyRef", counterpartyRef).put("version", version)
        return state.toString()
    }

    companion object {
        const val ACTION = "counterparty.corrected"
    }
}
