package com.dynokore.gst.rules.adapters.packs

import com.dynokore.gst.rules.domain.resolution.PackTypes
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import org.junit.jupiter.api.Test

/** An acceptance-calendar pack is refused at import for what the calendar loader refuses (INV-AC-30706). */
class AcceptanceCalendarPackContentsTest {
    private val type = "acceptance-calendar"

    private fun refusal(
        body: String,
        packType: String = type,
    ) = PackContentsChecks().refusal(packType, body.toByteArray())

    private fun entry(
        version: String = "\"R1\"",
        from: String? = "\"2030-01-01\"",
        to: String? = "\"2030-12-31\"",
        extra: String? = null,
    ) = listOfNotNull(
        version.let { "\"version\":$it" },
        from?.let { "\"acceptedFrom\":$it" },
        to?.let { "\"acceptedTo\":$it" },
        extra,
    ).joinToString(",", "{", "}")

    private fun calendar(
        family: String? = "\"PINT_SG\"",
        order: String? = "[\"R1\",\"R2\"]",
        entries: String? = "[${entry()},${entry("\"R2\"", to = null)}]",
        extra: String? = null,
    ) = listOfNotNull(
        family?.let { "\"family\":$it" },
        order?.let { "\"releaseOrder\":$it" },
        entries?.let { "\"entries\":$it" },
        extra,
    ).joinToString(",", "{", "}")

    private fun doc(vararg calendars: String) = "{\"calendars\":[${calendars.joinToString(",")}]}"

    private val valid = doc(calendar(), calendar("\"SG_PEPPOL_BIS\""))

    private fun refused(
        body: String,
        item: String,
    ) {
        val text = refusal(body).shouldNotBeNull().shouldNotBeBlank()
        text shouldContain item
    }

    @Test
    fun `INV-AC-30706 valid documents have no refusal`() {
        refusal(valid).shouldBeNull()
        refusal(doc(calendar(entries = "[${entry(to = null)}]"))).shouldBeNull()
        AcceptanceCalendarPackContents.decode(valid.toByteArray()).keys.toList() shouldContainExactly
            listOf("PINT_SG", "SG_PEPPOL_BIS")
    }

    @Test
    fun `INV-AC-30706 a document that is not one JSON object is refused`() {
        refused("not json", "$")
        refused("$valid {}", "$")
        refused("[]", "$")
        refused("", "$")
        // each repeats a member whose last value alone would be valid, so only the duplicate itself is refused
        refused("{\"calendars\":[${calendar()}],\"calendars\":[${calendar()}]}", "calendars")
        refused(doc(calendar(extra = "\"family\":\"PINT_SG\"")), "family")
        refused(doc(calendar(entries = "[${entry(extra = "\"version\":\"R1\"")}]")), "version")
    }

    @Test
    fun `INV-AC-30706 calendars absent, not an array or empty are refused`() {
        refused("{}", "$.calendars")
        refused("{\"calendars\":{}}", "$.calendars")
        refused("{\"calendars\":[]}", "$.calendars")
    }

    @Test
    fun `INV-AC-30706 an unknown member of the document, a calendar or an entry is refused`() {
        refused("{\"calendars\":[${calendar()}],\"zzz\":1}", "zzz")
        refused(doc(calendar(extra = "\"zzz\":1")), "$.calendars[0]")
        refused(doc(calendar(entries = "[${entry(extra = "\"zzz\":1")}]")), "$.calendars[0].entries[0]")
        refused(doc(calendar(entries = "[\"x\"]")), "$.calendars[0].entries[0]")
    }

    @Test
    fun `INV-AC-30706 a family that is absent, not text, unknown or repeated is refused`() {
        refused(doc(calendar(family = null)), "$.calendars[0].family")
        refused(doc(calendar(family = "1")), "$.calendars[0].family")
        refused(doc(calendar(family = "\"pint_sg\"")), "$.calendars[0].family")
        refused(doc(calendar(family = "\"PINT_SG \"")), "$.calendars[0].family")
        refused(doc(calendar(), calendar()), "$.calendars[1].family")
    }

    @Test
    fun `INV-AC-30706 a faulty releaseOrder is refused`() {
        refused(doc(calendar(order = null)), "$.calendars[0].releaseOrder")
        refused(doc(calendar(order = "[]")), "$.calendars[0].releaseOrder")
        refused(doc(calendar(order = "[\"R1\",\"R1\",\"R2\"]")), "$.calendars[0].releaseOrder")
        refused(doc(calendar(order = "[\"R1\",\" \",\"R2\"]")), "$.calendars[0].releaseOrder[1]")
        refused(doc(calendar(order = "[\"R1\",5,\"R2\"]")), "$.calendars[0].releaseOrder[1]")
        refused(doc(calendar(order = "[\"R1\",\"${"x".repeat(65)}\",\"R2\"]")), "$.calendars[0].releaseOrder[1]")
    }

    @Test
    fun `INV-AC-30706 entries absent or empty, an unlisted version or a repeated version is refused`() {
        refused(doc(calendar(entries = null)), "$.calendars[0].entries")
        refused(doc(calendar(entries = "[]")), "$.calendars[0].entries")
        refused(doc(calendar(entries = "[${entry("\"R9\"")}]")), "R9")
        refused(doc(calendar(entries = "[${entry()},${entry()}]")), "R1")
    }

    @Test
    fun `INV-AC-30706 a faulty date is refused`() {
        refused(doc(calendar(entries = "[${entry(from = null)}]")), "acceptedFrom")
        refused(doc(calendar(entries = "[${entry(from = "\"2030-1-01\"")}]")), "acceptedFrom")
        refused(doc(calendar(entries = "[${entry(from = "\"+12030-01-01\"")}]")), "acceptedFrom")
        refused(doc(calendar(entries = "[${entry(from = "\"2030-02-30\"")}]")), "acceptedFrom")
        refused(doc(calendar(entries = "[${entry(to = "\"2030-13-01\"")}]")), "acceptedTo")
        refused(doc(calendar(entries = "[${entry(to = "null")}]")), "acceptedTo")
        refused(doc(calendar(entries = "[${entry(to = "\"2029-12-31\"")}]")), "acceptedTo")
    }

    @Test
    fun `INV-AC-30706 look-alike pack types get no refusal and the constant is exact`() {
        PackTypes.ACCEPTANCE_CALENDAR.value shouldBe "acceptance-calendar"
        val bad = "not json"
        listOf("ACCEPTANCE_CALENDAR", "acceptance-calendar ", "acceptance_calendar", "Acceptance-Calendar").forEach {
            refusal(bad, it).shouldBeNull()
        }
    }
}
