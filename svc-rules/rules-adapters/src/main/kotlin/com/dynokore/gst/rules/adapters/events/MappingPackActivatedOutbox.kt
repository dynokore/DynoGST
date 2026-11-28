package com.dynokore.gst.rules.adapters.events

import com.dynokore.gst.rules.application.MappingActivation
import com.dynokore.gst.rules.application.MappingPackDraft
import com.dynokore.gst.rules.application.MappingPackEvents
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * `MappingPackActivated` (INV-T-26742 contract; INV-REQ-980, INV-AC-26738) through the service outbox in the caller's
 * open transaction: the writer appends one row under the emission guard, so a rolled-back activation leaves no row and
 * a failed append rolls the activation back. The event carries the tenant and entity of the pack. `activatedBy` is the
 * acting user ID, never a role (INV-Q-10647). An open-ended activation has no `effectiveTo` member. Nothing is logged.
 */
class MappingPackActivatedOutbox(
    private val writer: OutboxWriter,
    private val mapper: JsonMapper = JsonMapper.builder().build(),
) : MappingPackEvents {
    override fun activated(
        pack: MappingPackDraft,
        activation: MappingActivation,
    ) {
        val payload =
            linkedMapOf(
                "entityRef" to pack.entityRef,
                "packId" to pack.packId,
                "packVersion" to pack.label,
                "effectiveFrom" to activation.effectiveFrom.toString(),
            )
        activation.effectiveTo?.let { payload["effectiveTo"] = it.toString() }
        payload["activatedBy"] = activation.activatedBy
        payload["activatedAt"] = activation.at.toString()
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
        val causation = CorrelationContext.currentCausationId()?.value ?: correlation
        writer.append(
            listOf(OutboundEvent(RulesEventCatalogue.MAPPING_PACK_ACTIVATED, mapper.writeValueAsString(payload))),
            EventContext(
                tenant = pack.tenant,
                entity = EntityRef(pack.entityRef),
                docUuid = null,
                transactionDate = null,
                aggregateKey = pack.packId,
                aggregateVersion = null,
                correlation = CorrelationId(correlation),
                causation = CausationId(causation),
            ),
        )
    }
}
