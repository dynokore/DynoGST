package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.adapters.projection.TableConformanceGate
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.Projection
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** INV-AC-30280: an incomplete stored tax breakdown blocks the build with no XML; nothing is defaulted. */
class TaxBreakdownProjectionTest {
    private val mapper = JsonMapper()
    private val projector =
        PintSgPayloadProjector(
            { "PINT_SG" },
            { ActivePackRead("mde-core", "TEST", MdePackOffNetworkPrefix("{}"), "{}") },
        )

    /** A foreign-currency document with two subtotals and no `taxCurrencyCode` member (the ordinary writer's shape). */
    private fun document(mutate: (ObjectNode) -> Unit = {}): String {
        val doc =
            mapper.readTree(
                """
                {"documentTypeCode":{"value":"380"},
                 "parties":{"value":{
                   "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A"},
                   "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A"}}},
                 "documentNumber":{"value":"INV-1"},"documentDate":{"value":"2026-03-20"},
                 "currency":{"value":"USD"},
                 "totals":{"value":{"totalTax":"26.535","sgdTotalTax":"35.80"}},
                 "taxSubtotals":{"value":[
                   {"taxCode":"S","taxableAmount":"100.00","taxAmount":"9.00","taxRate":"9.00"},
                   {"taxCode":"SR","taxableAmount":"250.500","taxAmount":"17.535","taxRate":"7.000"}]},
                 "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A",
                   "supplierGstn":"M2-1234567-8"}}}
                """.trimIndent(),
            ) as ObjectNode
        mutate(doc)
        return mapper.writeValueAsString(doc)
    }

    private fun project(document: String) =
        projector.project(BuildInput("E-001", document, null, "SALE", true), "TYPE_2")

    private fun item(
        doc: ObjectNode,
        index: Int = 0,
    ) = doc.path("taxSubtotals").path("value").get(index) as ObjectNode

    private fun reasonOf(document: String): String? =
        (project(document) as? Projection.Blocked)?.let {
            mapper.readTree(it.validationTrace).path("reason").stringValue()
        }

    private fun blocked(
        reason: String = "TAX_BREAKDOWN_INCOMPLETE",
        mutate: (ObjectNode) -> Unit,
    ) {
        reasonOf(document(mutate)) shouldBe reason
    }

    private fun xml(document: String): String = String((project(document) as Projection.Built).bytes, Charsets.UTF_8)

    @Test
    fun `INV-AC-30280 without the subtotals member no tax total and no currency code is written`() {
        val text = xml(document { it.remove("taxSubtotals") })
        for (name in listOf("TaxTotal", "DocumentCurrencyCode", "TaxCurrencyCode")) {
            TableConformanceGate.parse(text).getElementsByTagNameNS("*", name).length shouldBe 0
        }
    }

    @Test
    fun `INV-AC-30280 the subtotals value that is no array blocks`() =
        blocked {
            it.putObject("taxSubtotals").put("value", "x")
        }

    @Test
    fun `INV-AC-30280 a null subtotals value blocks`() = blocked { it.putObject("taxSubtotals").putNull("value") }

    @Test
    fun `INV-AC-30280 an empty subtotals array blocks`() = blocked { it.putObject("taxSubtotals").putArray("value") }

    @Test
    fun `INV-AC-30280 a subtotal without taxCode taxableAmount or taxAmount blocks`() {
        for (member in listOf("taxCode", "taxableAmount", "taxAmount")) blocked { item(it, 1).remove(member) }
    }

    @Test
    fun `INV-AC-30280 a blank string is not used for a missing taxAmount`() = blocked { item(it).remove("taxAmount") }

    @Test
    fun `INV-AC-30280 a subtotal member with a non-text value blocks`() {
        for (member in listOf("taxCode", "taxableAmount", "taxAmount", "taxRate")) {
            blocked { item(it).put(member, 9) }
            blocked { item(it).putNull(member) }
        }
    }

    @Test
    fun `INV-AC-30280 an absent or non-text totalTax blocks`() {
        blocked { (it.path("totals").path("value") as ObjectNode).remove("totalTax") }
        blocked { (it.path("totals").path("value") as ObjectNode).put("totalTax", 26.5) }
        blocked { it.remove("totals") }
    }

    @Test
    fun `INV-AC-30280 an absent or non-text currency blocks`() {
        blocked { it.remove("currency") }
        blocked { it.putObject("currency").put("value", 1) }
    }

    @Test
    fun `INV-AC-30280 a foreign currency without a text sgdTotalTax blocks`() {
        blocked { (it.path("totals").path("value") as ObjectNode).remove("sgdTotalTax") }
        blocked { (it.path("totals").path("value") as ObjectNode).put("sgdTotalTax", 35.8) }
    }

    @Test
    fun `INV-AC-30280 a stored taxCurrencyCode that is not the text SGD blocks`() {
        blocked { it.putObject("taxCurrencyCode").put("value", "USD") }
        blocked { it.putObject("taxCurrencyCode").put("value", "sgd") }
        blocked { it.putObject("taxCurrencyCode") }
        blocked { it.putObject("taxCurrencyCode").put("value", 1) }
    }

    @Test
    fun `INV-AC-30280 a line taxRate with a non-text value blocks as LINE_INCOMPLETE`() {
        val line =
            """{"lineNumber":1,"description":"W","quantity":2,"unitPrice":"1.50","lineAmount":"3.00","taxCode":"S","taxRate":9}"""
        blocked("LINE_INCOMPLETE") { it.putObject("lines").set("value", mapper.readTree("[$line]")) }
    }

    private fun assertBuilt(document: String): String {
        val text = xml(document)
        val doc = TableConformanceGate.parse(text)

        fun at(path: String) =
            TableConformanceGate.select(doc, path, "380").let { n -> (0 until n.length).map { n.item(it).textContent } }
        at("/Invoice/cbc:TaxCurrencyCode") shouldBe listOf("SGD")
        at("/Invoice/cac:TaxTotal").size shouldBe 2
        at("/Invoice/cac:TaxTotal[1]/cbc:TaxAmount") shouldBe listOf("26.535")
        at("/Invoice/cac:TaxTotal[1]/cac:TaxSubtotal/cbc:TaxableAmount") shouldBe listOf("100.00", "250.500")
        at("/Invoice/cac:TaxTotal[1]/cac:TaxSubtotal/cac:TaxCategory/cbc:ID") shouldBe listOf("S", "SR")
        at("/Invoice/cac:TaxTotal[2]/cbc:TaxAmount") shouldBe listOf("35.80")
        at("/Invoice/cac:TaxTotal[2]/cac:TaxSubtotal").size shouldBe 0
        return text
    }

    @Test
    fun `INV-AC-30280 a foreign document without the taxCurrencyCode member builds with two tax totals`() {
        assertBuilt(document())
    }

    @Test
    fun `INV-AC-30280 a stored taxCurrencyCode SGD yields the same XML`() {
        val plain = assertBuilt(document())
        val stored = assertBuilt(document { it.putObject("taxCurrencyCode").put("value", "SGD") })
        stored shouldBe plain
    }
}
