package com.dynokore.gst.canonical.adapters.events

import com.dynokore.gst.canonical.application.document.PeriodReassignedEvent
import com.dynokore.gst.canonical.application.document.PeriodReassignedPublisher
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import java.util.Locale

/**
 * Stages PeriodReassigned through the transactional outbox in the caller's transaction (INV-REQ-582 behaviour 2). The
 * payload `docsequence` is the number `appendSequenced` reserves for the same row; this class reads no counter.
 */
class OutboxPeriodReassignedPublisher(
    private val outbox: OutboxWriter,
    private val tenants: TenantContext,
    private val correlation: () -> CorrelationId,
    private val causation: () -> CausationId,
) : PeriodReassignedPublisher {
    override fun stage(event: PeriodReassignedEvent) {
        outbox.appendSequenced(
            TYPE,
            EventContext(
                tenant = tenants.current(),
                entity = EntityRef(event.entityRef),
                docUuid = DocUuid(event.docUuid),
                transactionDate = event.transactionDate,
                aggregateKey = event.docUuid.toString(),
                aggregateVersion = null,
                correlation = correlation(),
                causation = causation(),
            ),
        ) { docSequence -> payload(event, docSequence) }
    }

    private fun payload(
        event: PeriodReassignedEvent,
        docSequence: Long,
    ): String =
        buildString {
            append("{\"docUuid\":").append(json(event.docUuid.toString()))
            append(",\"docsequence\":").append(docSequence)
            append(",\"oldPrescribedPeriodRef\":").append(json(event.oldPrescribedPeriodRef))
            append(",\"newPrescribedPeriodRef\":").append(json(event.newPrescribedPeriodRef))
            append(",\"cause\":").append(json(event.cause))
            append('}')
        }

    private fun json(text: String): String =
        buildString {
            append('"')
            text.forEach { c ->
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c < ' ' -> append(String.format(Locale.ROOT, "\\u%04x", c.code))
                    else -> append(c)
                }
            }
            append('"')
        }

    private companion object {
        const val TYPE = "com.dynokore.gst.canonical.PeriodReassigned.v1"
    }
}
