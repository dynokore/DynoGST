package com.dynokore.gst.submission.adapters.events

import com.dynokore.gst.submission.application.readiness.UnreviewedActivation
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationData
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationDataReader
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.tenancykernel.TenantId
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * [UnreviewedActivationDataReader] over Jackson, to the bounds of the contract's
 * `unreviewed-activation-recorded-payload.schema.json`: `tenantId` a canonical UUID, `packType` of 1 to 40 and
 * `packVersion` of 1 to 16 characters, `effectiveFrom` an ISO date and `reviewed` the boolean false. Unknown members
 * are ignored (the schema is additive). A failure is a [ContractViolation] whose message names the member, never its
 * value.
 */
class JacksonUnreviewedActivationDataReader : UnreviewedActivationDataReader {
    private val mapper = ObjectMapper()

    override fun read(dataJson: String): UnreviewedActivationData {
        val data = parse(dataJson)
        val reviewed = data.get("reviewed")
        if (reviewed == null || !reviewed.isBoolean || reviewed.asBoolean()) {
            throw ContractViolation("$EVENT data member reviewed is not the boolean false")
        }
        return UnreviewedActivationData(
            tenant = TenantId(tenant(data)),
            activation =
                UnreviewedActivation(
                    packType = data.text("packType", MAX_PACK_TYPE),
                    packVersion = data.text("packVersion", MAX_PACK_VERSION),
                    effectiveFrom = date(data),
                ),
        )
    }

    private fun parse(dataJson: String): JsonNode {
        val data =
            try {
                mapper.readTree(dataJson)
            } catch (e: JacksonException) {
                throw ContractViolation("$EVENT data is not JSON", e)
            }
        if (data == null || !data.isObject) throw ContractViolation("$EVENT data is not a JSON object")
        return data
    }

    private fun tenant(data: JsonNode): UUID {
        val text = data.text("tenantId", UUID_LENGTH)
        if (!CANONICAL_UUID.matches(text)) throw ContractViolation("$EVENT data member tenantId is not a UUID")
        return UUID.fromString(text)
    }

    private fun date(data: JsonNode): LocalDate {
        val text = data.text("effectiveFrom", DATE_LENGTH)
        return try {
            LocalDate.parse(text)
        } catch (e: DateTimeParseException) {
            throw ContractViolation("$EVENT data member effectiveFrom is not a date", e)
        }
    }

    /** The string member [name] of 1 to [max] code points (JSON Schema counts code points). */
    private fun JsonNode.text(
        name: String,
        max: Int,
    ): String {
        val node = get(name)
        val text = if (node != null && node.isString) node.asString() else ""
        if (text.isEmpty() || text.codePointCount(0, text.length) > max) {
            throw ContractViolation("$EVENT data member $name is missing or not a string of 1 to $max characters")
        }
        return text
    }

    private companion object {
        const val EVENT = "UnreviewedActivationRecorded"
        const val MAX_PACK_TYPE = 40
        const val MAX_PACK_VERSION = 16
        const val UUID_LENGTH = 36
        const val DATE_LENGTH = 10
        val CANONICAL_UUID = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }
}
