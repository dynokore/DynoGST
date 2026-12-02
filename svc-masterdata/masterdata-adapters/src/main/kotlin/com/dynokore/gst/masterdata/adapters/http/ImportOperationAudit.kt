package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.domain.counterparty.CounterpartyVersion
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
 * The correlation and causation ids of a call. They are read on the request thread ([current]) before the load starts,
 * because the load runs on the long-command executor, where the request's correlation may be absent.
 */
data class ImportAuditTrace(
    val correlation: String,
    val causation: String,
) {
    companion object {
        fun current(): ImportAuditTrace {
            val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
            return ImportAuditTrace(correlation, CorrelationContext.currentCausationId()?.value ?: correlation)
        }
    }
}

/** The recording step of `importRates`: one audit entry, written in the transaction of the load (INV-REQ-2588). */
fun interface RateImportAudit {
    /** [stored] are the rate records this load stored (empty when it stored none). */
    @Suppress("LongParameterList") // the values of one entry
    fun imported(
        actor: String,
        entity: String,
        importId: String,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
        stored: List<ExchangeRate>,
    )
}

/**
 * The audit entries of `importRates` and `importCounterparties` (INV-T-30524, INV-REQ-2588), through audit-log, so that
 * the outbox row commits with the change it records (NIST SP 800-53 AU-2, AU-3, AU-12). The actor is the acting user ID
 * (never a role, INV-Q-10647); the action is the operation name; the scope is the trimmed `entityRef` of the request;
 * the reason is the `Idempotency-Key` in lower-case canonical form. The prior state only names the superseded
 * rate revisions or counterparty versions by key and number; no name, address, identifier or rate value is copied.
 */
class ImportOperationAudit(
    private val writer: AuditWriter,
    private val tenants: TenantContext,
    private val mapper: ObjectMapper,
) : RateImportAudit {
    override fun imported(
        actor: String,
        entity: String,
        importId: String,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
        stored: List<ExchangeRate>,
    ) = write(RATES, actor, entity, importId, idempotencyKey, trace, ratePriorState(stored))

    /** The entry of a counterparty load; the aggregate key is the [importId] of the started record, never a version's. */
    @Suppress("LongParameterList") // the values of one entry
    fun counterpartiesImported(
        actor: String,
        entity: String,
        importId: String,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
        appended: List<CounterpartyVersion>,
    ) = write(COUNTERPARTIES, actor, entity, importId, idempotencyKey, trace, counterpartyPriorState(appended))

    /** The entry of a repeat of `importCounterparties`: no prior state, since the repeat changes nothing. */
    fun counterpartiesRepeated(
        actor: String,
        entity: String,
        importId: String,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
    ) = write(COUNTERPARTIES, actor, entity, importId, idempotencyKey, trace, null)

    @Suppress("LongParameterList") // the values of one entry
    private fun write(
        action: String,
        actor: String,
        entity: String,
        importId: String,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
        priorState: String?,
    ) {
        writer.record(
            AuditEntry(
                actor = actor,
                action = action,
                scope = entity,
                reason = idempotencyKey.toString().lowercase(java.util.Locale.ROOT),
                priorStateJson = priorState,
            ),
            EventContext(
                tenant = tenants.current(),
                entity = EntityRef(entity),
                docUuid = null,
                transactionDate = null,
                aggregateKey = importId,
                aggregateVersion = null,
                correlation = CorrelationId(trace.correlation),
                causation = CausationId(trace.causation),
            ),
        )
    }

    private fun counterpartyPriorState(appended: List<CounterpartyVersion>): String? {
        val superseded = appended.filter { it.version > 1 }
        if (superseded.isEmpty()) return null
        val state = mapper.createObjectNode()
        val previous = state.putArray("previous")
        superseded.forEach {
            previous.addObject().put("counterparty", it.partyRef.value).put("version", it.version - 1)
        }
        return mapper.writeValueAsString(state)
    }

    private fun ratePriorState(stored: List<ExchangeRate>): String? {
        val lowest =
            stored
                .groupBy { Triple(it.baseCurrency, it.quoteCurrency, it.date) }
                .map { (key, revisions) -> key to revisions.minOf { it.revision } }
                .filter { it.second > 1 }
                .sortedWith(compareBy({ it.first.first }, { it.first.second }, { it.first.third }))
        if (lowest.isEmpty()) return null
        val state = mapper.createObjectNode()
        state.put("source", stored.first().source)
        val previous = state.putArray("previous")
        lowest.forEach { (key, revision) ->
            previous.addObject().put("currency", key.first).put("date", key.third.toString()).put(
                "revision",
                revision - 1,
            )
        }
        return mapper.writeValueAsString(state)
    }

    companion object {
        const val RATES = "importRates"
        const val COUNTERPARTIES = "importCounterparties"
    }
}
