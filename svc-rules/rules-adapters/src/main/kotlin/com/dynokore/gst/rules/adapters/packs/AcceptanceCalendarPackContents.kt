package com.dynokore.gst.rules.adapters.packs

import com.dynokore.gst.rules.domain.resolution.PackTypes
import com.dynokore.platform.integrationcanon.AcceptanceCalendar
import com.dynokore.platform.integrationcanon.AcceptanceEntry
import com.dynokore.platform.integrationcanon.ReleaseOrder
import com.dynokore.platform.integrationcanon.SpecVersion
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate

/**
 * Decodes an `acceptance-calendar` pack and refuses what the payload-svc calendar loader refuses (INV-REQ-590,
 * INV-AC-30706): the document, each calendar and each entry name only the members of the form; a family is exactly
 * `PINT_SG` or `SG_PEPPOL_BIS` and is named once; a date is written yyyy-mm-dd and is a calendar date; `acceptedTo` is
 * a date when present (JSON null is refused). The library objects are then built so that the library applies its own
 * rules on codes, order, duplicates and entries. Every refusal names the failing item; nothing is defaulted.
 */
object AcceptanceCalendarPackContents {
    private val FAMILIES = setOf("PINT_SG", "SG_PEPPOL_BIS")
    private val FULL_DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

    private val mapper =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

    /** The calendar of each family, keyed by the family name. */
    fun decode(contents: ByteArray): Map<String, AcceptanceCalendar> {
        val document =
            try {
                mapper.readTree(contents)
            } catch (e: JacksonException) {
                fail("$", "is not one well-formed JSON value: ${e.originalMessage}", e)
            }
        requireMembers(document, "$", setOf("calendars"))
        val byFamily = linkedMapOf<String, AcceptanceCalendar>()
        elements(document, "calendars", "$.calendars").forEachIndexed { index, node ->
            val path = "$.calendars[$index]"
            requireMembers(node, path, setOf("family", "releaseOrder", "entries"))
            val family = family(node, "$path.family")
            if (byFamily.put(family, calendar(node, path)) != null) {
                fail("$path.family", "the family $family is named twice")
            }
        }
        return byFamily
    }

    private fun fail(
        path: String,
        reason: String,
        cause: Throwable? = null,
    ): Nothing = throw PackContentsFailure(PackTypes.ACCEPTANCE_CALENDAR.value, path, reason, cause)

    private fun requireMembers(
        node: JsonNode,
        path: String,
        known: Set<String>,
    ) {
        if (!node.isObject) fail(path, "must be an object")
        val unknown = node.propertyNames().filterNot { it in known }
        if (unknown.isNotEmpty()) fail(path, "has unknown member(s) ${unknown.joinToString()}")
    }

    private fun elements(
        node: JsonNode,
        member: String,
        path: String,
    ): List<JsonNode> {
        val array = node.get(member)
        if (array == null || !array.isArray || array.isEmpty) fail(path, "is required, a non-empty array")
        return array.toList()
    }

    private fun string(
        node: JsonNode?,
        path: String,
    ): String {
        if (node == null || !node.isString) fail(path, "is required, a string")
        return node.stringValue()
    }

    private fun family(
        node: JsonNode,
        path: String,
    ): String {
        val name = string(node.get("family"), path)
        if (name !in FAMILIES) fail(path, "'$name' is not one of ${FAMILIES.sorted()}")
        return name
    }

    private fun calendar(
        node: JsonNode,
        path: String,
    ): AcceptanceCalendar {
        val orderPath = "$path.releaseOrder"
        val versions =
            elements(node, "releaseOrder", orderPath).mapIndexed { index, code -> version(code, "$orderPath[$index]") }
        val order = checked(orderPath) { ReleaseOrder.of(versions) }
        val entriesPath = "$path.entries"
        val entries =
            elements(node, "entries", entriesPath).mapIndexed { index, entry -> entry(entry, "$entriesPath[$index]") }
        return checked(entriesPath) { AcceptanceCalendar.of(order, entries) }
    }

    private fun entry(
        node: JsonNode,
        path: String,
    ): AcceptanceEntry {
        requireMembers(node, path, setOf("version", "acceptedFrom", "acceptedTo"))
        val version = version(node.get("version"), "$path.version")
        val from = date(node.get("acceptedFrom"), "$path.acceptedFrom")
        // an absent member is open-ended; a present one, JSON null included, must be a date
        val to = node.get("acceptedTo")?.let { date(it, "$path.acceptedTo") }
        return checked("$path.acceptedTo") { AcceptanceEntry(version, from, to) }
    }

    private fun version(
        node: JsonNode?,
        path: String,
    ): SpecVersion {
        val code = string(node, path)
        return checked(path) { SpecVersion(code) }
    }

    private fun date(
        node: JsonNode?,
        path: String,
    ): LocalDate {
        val value = string(node, path)
        if (!FULL_DATE.matches(value)) fail(path, "'$value' is not a date yyyy-mm-dd")
        return runCatching { LocalDate.parse(value) }
            .getOrElse { fail(path, "'$value' is not a calendar date", it) }
    }

    /** Runs a constructor of the library; its refusal is the reason. */
    private fun <T> checked(
        path: String,
        build: () -> T,
    ): T =
        try {
            build()
        } catch (e: IllegalArgumentException) {
            fail(path, "${e.message}", e)
        }
}
