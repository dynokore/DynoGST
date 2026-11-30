package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.Projection
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** INV-AC-30260: a line the payload cannot carry completely blocks the build; nothing is defaulted or skipped. */
class LineProjectionTest {
    private val mapper = JsonMapper()
    private val good =
        """{"lineNumber":1,"description":"Widget","quantity":2,"unitPrice":"1.50","lineAmount":"3.00","taxCode":"S"}"""

    private fun document(
        lines: String?,
        currency: String? = "\"SGD\"",
    ): String =
        """
        {"documentTypeCode":{"value":"380"},
         "parties":{"value":{
           "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A"},
           "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A"}}},
         "documentNumber":{"value":"INV-1"},"documentDate":{"value":"2026-03-20"},
         ${if (currency == null) "" else "\"currency\":{\"value\":$currency},"}
         ${if (lines == null) "" else "\"lines\":{\"value\":$lines},"}
         "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A","supplierGstn":"M2-1234567-8"}}}
        """.trimIndent()

    private val projector =
        PintSgPayloadProjector(
            { "PINT_SG" },
            { ActivePackRead("mde-core", "TEST", MdePackOffNetworkPrefix("{}"), "{}") },
        )

    private fun project(document: String) =
        projector.project(BuildInput("E-001", document, null, "SALE", true), "TYPE_2")

    private fun assertBlocked(document: String) {
        val blocked = project(document) as Projection.Blocked
        mapper.readTree(blocked.validationTrace).path("reason").stringValue() shouldBe "LINE_INCOMPLETE"
    }

    private fun without(member: String) =
        good.replace(Regex("\"$member\":(\"[^\"]*\"|[0-9]+),?"), "").replace(",}", "}")

    private fun typed(
        member: String,
        value: String,
    ) = good.replace(Regex("\"$member\":(\"[^\"]*\"|[0-9]+)"), "\"$member\":$value")

    @Test
    fun `INV-AC-30260 a control with complete lines builds`() {
        val built = project(document("[$good]")) as Projection.Built
        String(built.bytes, Charsets.UTF_8) shouldContain "InvoiceLine"
    }

    @Test
    fun `INV-AC-30260 a document without lines builds as before`() {
        val xml = String((project(document(null, null)) as Projection.Built).bytes, Charsets.UTF_8)
        xml.contains("Line") shouldBe false
    }

    @Test
    fun `INV-AC-30260 lines value that is not an array blocks`() {
        assertBlocked(document("{\"a\":1}"))
        assertBlocked(document("\"text\""))
        assertBlocked(document("null"))
    }

    @Test
    fun `INV-AC-30260 an item that is not an object blocks`() = assertBlocked(document("[1]"))

    @Test
    fun `INV-AC-30260 an item lacking a required member blocks`() {
        for (member in listOf("lineNumber", "quantity", "unitPrice", "lineAmount", "description", "taxCode")) {
            assertBlocked(document("[${without(member)}]"))
        }
    }

    @Test
    fun `INV-AC-30260 an item with a member of another JSON type blocks`() {
        assertBlocked(document("[${typed("lineNumber", "\"1\"")}]"))
        assertBlocked(document("[${typed("lineNumber", "1.5")}]"))
        assertBlocked(document("[${typed("quantity", "\"2\"")}]"))
        assertBlocked(document("[${typed("unitPrice", "1.5")}]"))
        assertBlocked(document("[${typed("lineAmount", "3")}]"))
        assertBlocked(document("[${typed("description", "7")}]"))
        assertBlocked(document("[${typed("taxCode", "7")}]"))
        assertBlocked(document("[${typed("taxCode", "null")}]"))
    }

    @Test
    fun `INV-AC-30260 a second incomplete line blocks the whole build`() =
        assertBlocked(document("[$good,${without("taxCode")}]"))

    @Test
    fun `INV-AC-30260 lines without a text currency block`() {
        assertBlocked(document("[$good]", null))
        assertBlocked(document("[$good]", "5"))
    }
}
