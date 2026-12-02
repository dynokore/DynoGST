package com.dynokore.gst.reconciliation.adapters.events

import com.dynokore.gst.reconciliation.adapters.persistence.JooqEntityPeriods
import com.dynokore.gst.reconciliation.adapters.persistence.PeriodSpan
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.HandleOutcome
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * The consumer of `gst.tenancy.period-records-changed.v1` (INV-T-27456, INV-AC-27451, INV-REQ-1206): stores the
 * complete set of period records of the entity when its `version` is strictly higher than the stored one (APPLIED),
 * else changes nothing (IGNORED). It runs in the inbox consumer's transaction, opens none and writes no outbox row.
 * Anything the schema of the payload forbids is a [ContractViolation] (dead letter, nothing stored); unknown members
 * are ignored.
 */
class PeriodRecordsChangedHandler(
    private val periods: JooqEntityPeriods,
) : EventHandler {
    override fun handle(event: Envelope): HandleOutcome {
        val data = PayloadReading.parse(event.dataJson)
        val entityRef = PayloadReading.text(data, "entityRef")
        if (entityRef.length > MAX_ENTITY_REF) throw ContractViolation("entityRef is longer than $MAX_ENTITY_REF")
        val version = PayloadReading.positiveLong(data, "version")
        val spans = spans(data)
        return if (periods.replace(event.tenant.toString(), entityRef, version, spans)) {
            HandleOutcome.APPLIED
        } else {
            HandleOutcome.IGNORED
        }
    }

    private fun spans(data: JsonNode): List<PeriodSpan> {
        val array = data.need("periods")
        if (!array.isArray || array.size() !in 1..MAX_PERIODS) {
            throw ContractViolation("periods is not an array of 1 to $MAX_PERIODS items")
        }
        val spans = array.toList().map(::span)
        if (spans.map { it.periodRef }.toSet().size != spans.size) throw ContractViolation("a periodRef is repeated")
        return spans
    }

    private fun span(item: JsonNode): PeriodSpan {
        if (!item.isObject) throw ContractViolation("a period is not an object")
        val start = date(item, "periodStart")
        val end = date(item, "periodEnd")
        if (end.isBefore(start)) throw ContractViolation("periodEnd is before periodStart")
        return PeriodSpan(PayloadReading.text(item, "periodRef"), start, end)
    }

    private fun date(
        item: JsonNode,
        name: String,
    ): LocalDate =
        try {
            LocalDate.parse(PayloadReading.text(item, name))
        } catch (e: DateTimeParseException) {
            throw ContractViolation("$name is not an ISO date", e)
        }

    private companion object {
        const val MAX_ENTITY_REF = 64
        const val MAX_PERIODS = 600
    }
}
