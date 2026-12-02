package com.dynokore.gst.canonical.adapters.events

import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.tenancykernel.TenantId
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/** One `FilingFrequencyChanged` event as canonical-svc needs it (INV-REQ-706). */
data class FilingFrequencyChange(
    val tenantId: UUID,
    val entityRef: String,
    val spanStart: LocalDate,
    val spanEnd: LocalDate,
    val transitionalPeriod: Boolean,
    val periodRecordsVersion: Long,
)

/**
 * Reads a `FilingFrequencyChanged` event. The tenant comes only from the envelope `tenantid`, never from the data;
 * only `entityRef`, `affectedSpan.fromDate`, `affectedSpan.toDate`, `transitionalPeriod` and `periodRecordsVersion`
 * are read. Fails closed with [ContractViolation]: no tenant (the platform tenant stands for a missing `tenantid`), a
 * payload that is not a JSON object, a missing or blank `entityRef`, a missing `affectedSpan`, `fromDate` or `toDate`,
 * a date that does not parse, `toDate` before `fromDate`, a `transitionalPeriod` that is missing or not a JSON boolean,
 * a `periodRecordsVersion` that is missing, not an integer or below 1.
 */
class FilingFrequencyChangedReader {
    private val json = JsonMapper.builder().build()

    fun read(
        dataJson: String,
        tenant: TenantId,
    ): FilingFrequencyChange {
        if (tenant.isPlatform) throw ContractViolation("the envelope carries no tenantid")
        val data = parse(dataJson)
        val span =
            data.get(AFFECTED_SPAN)?.takeIf { it.isObject } ?: throw ContractViolation("$AFFECTED_SPAN is missing")
        val from = date(span, FROM_DATE)
        val to = date(span, TO_DATE)
        return FilingFrequencyChange(
            tenant.value,
            text(data, ENTITY_REF),
            from,
            requireNotBefore(to, from),
            transitional(data),
            version(data),
        )
    }

    private fun requireNotBefore(
        to: LocalDate,
        from: LocalDate,
    ): LocalDate = to.also { if (it.isBefore(from)) throw ContractViolation("$TO_DATE $it is before $FROM_DATE $from") }

    private fun transitional(data: JsonNode): Boolean =
        data.get(TRANSITIONAL)?.takeIf { it.isBoolean }?.asBoolean()
            ?: throw ContractViolation("$TRANSITIONAL is missing or not a boolean")

    private fun version(data: JsonNode): Long =
        data
            .get(VERSION)
            ?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
            ?.asLong()
            ?.takeIf { it >= 1 }
            ?: throw ContractViolation("$VERSION is missing, not an integer or below 1")

    private fun date(
        node: JsonNode,
        member: String,
    ): LocalDate =
        try {
            LocalDate.parse(text(node, member))
        } catch (e: DateTimeParseException) {
            throw ContractViolation("$member is not a date", e)
        }

    private fun text(
        node: JsonNode,
        member: String,
    ): String =
        node.get(member)?.takeIf { it.isString && it.asString().isNotBlank() }?.asString()
            ?: throw ContractViolation("$member is missing or not a non-blank text")

    private fun parse(text: String): JsonNode =
        try {
            json.readTree(text).also { if (!it.isObject) throw ContractViolation("the payload is not a JSON object") }
        } catch (e: JacksonException) {
            throw ContractViolation("the payload is not JSON", e)
        }

    private companion object {
        const val ENTITY_REF = "entityRef"
        const val AFFECTED_SPAN = "affectedSpan"
        const val FROM_DATE = "fromDate"
        const val TO_DATE = "toDate"
        const val TRANSITIONAL = "transitionalPeriod"
        const val VERSION = "periodRecordsVersion"
    }
}
