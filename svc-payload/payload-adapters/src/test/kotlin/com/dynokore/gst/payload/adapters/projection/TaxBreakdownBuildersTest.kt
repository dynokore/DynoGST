package com.dynokore.gst.payload.adapters.projection

import com.dynokore.gst.payload.domain.Direction
import com.dynokore.gst.payload.domain.SpecificationFamily
import com.dynokore.gst.payload.domain.SubmissionType
import com.dynokore.gst.payload.domain.header.DocumentHeaderInput
import com.dynokore.gst.payload.domain.party.IdentityTriple
import com.dynokore.gst.payload.domain.party.PartyIdentifierInput
import com.dynokore.gst.payload.domain.party.PartyInput
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.w3c.dom.Document
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate

/** INV-AC-30280: the four builders write the stored tax breakdown, and for a foreign currency the SGD total tax. */
class TaxBreakdownBuildersTest {
    private val fixture: JsonNode =
        JsonMapper().readTree(
            javaClass.getResourceAsStream("/mde/mde-pack-tax-fixture.json") ?: error("tax fixture is missing"),
        )
    private val registry = DocumentBuilderRegistry.standard()
    private val input =
        PartyIdentifierInput(
            PartyInput("SG_UEN", "201888888A"),
            PartyInput("0195", "SSC-CENTRE-9"),
            IdentityTriple("0195:201912345A", "201912345A", "M2-1234567-8"),
        )
    private val keys =
        listOf("380", "381").flatMap { code ->
            listOf(
                SpecificationFamily.PINT_SG to "PINT-SG-1.0",
                SpecificationFamily.SG_PEPPOL_BIS to "SG-PEPPOL-BIS-1.0",
            ).map { (family, version) -> Triple(BuilderKey(family, code), version, family) }
        }
    private val subtotals =
        listOf(
            TaxSubtotalInput("S", "100.00", "9.00", "9.00"),
            TaxSubtotalInput("SR", "250.500", "17.535", "7.000"),
        )
    private val foreign = TaxBreakdown("USD", "26.535", subtotals, "35.80")
    private val local = TaxBreakdown("SGD", "26.535", subtotals, null)
    private val foreignOnly = setOf("IBT-912", "IBT-915", "IBT-916")

    private fun lines(currency: String) =
        listOf(
            LineInput(1, "Widget", BigDecimal("1"), "C62", "100.00", "100.00", "S", currency, "9.00"),
            LineInput(2, "Gadget", BigDecimal("1"), "C62", "250.500", "250.500", "SR", currency, "7.000"),
        )

    private fun build(
        key: BuilderKey,
        tax: TaxBreakdown,
        given: List<LineInput> = lines(tax.currency),
    ): String =
        (
            (registry.find(key) as BuilderLookup.Found).builder.build(
                input,
                DocumentHeaderInput("INV-2026-0042", LocalDate.of(2026, 11, 3)),
                Direction.SALE,
                key.specificationFamily,
                SubmissionType.TYPE_2,
                EndpointInputs(true, MdePackOffNetworkPrefix("{}")),
                given,
                tax,
            ) as BuildResult.Built
        ).xml

    private fun values(
        document: Document,
        code: String,
        path: String,
    ): List<String> {
        val nodes = TableConformanceGate.select(document, path, code)
        return (0 until nodes.length).map { nodes.item(it).textContent }
    }

    @Test
    fun `INV-AC-30280 a foreign-currency document passes the gate and every tax node equals its input`() {
        for ((key, version, _) in keys) {
            val code = key.documentTypeCode
            val xml = build(key, foreign)
            TableConformanceGate.check(xml, code, TableConformanceGate.applyingRows(fixture, code, version)) shouldBe
                emptyList()
            val doc = TableConformanceGate.parse(xml)
            val main = "/Invoice/cac:TaxTotal[cac:TaxSubtotal]"
            val sub = "$main/cac:TaxSubtotal"
            values(doc, code, "/Invoice/cbc:DocumentCurrencyCode") shouldBe listOf("USD")
            values(doc, code, "/Invoice/cbc:TaxCurrencyCode") shouldBe listOf("SGD")
            values(doc, code, "$main/cbc:TaxAmount") shouldBe listOf("26.535")
            values(doc, code, "$main/cbc:TaxAmount/@currencyID") shouldBe listOf("USD")
            values(doc, code, "$sub/cbc:TaxableAmount") shouldBe subtotals.map { it.taxableAmount }
            values(doc, code, "$sub/cbc:TaxAmount") shouldBe subtotals.map { it.taxAmount }
            values(doc, code, "$sub/cbc:TaxableAmount/@currencyID") shouldBe listOf("USD", "USD")
            values(doc, code, "$sub/cbc:TaxAmount/@currencyID") shouldBe listOf("USD", "USD")
            values(doc, code, "$sub/cac:TaxCategory/cbc:ID") shouldBe subtotals.map { it.taxCode }
            values(doc, code, "$sub/cac:TaxCategory/cbc:Percent") shouldBe subtotals.map { it.taxRate }
            values(doc, code, "$sub/cac:TaxCategory/cac:TaxScheme/cbc:ID") shouldBe listOf("GST", "GST")
            values(doc, code, "/Invoice/cac:TaxTotal[not(cac:TaxSubtotal)]/cbc:TaxAmount") shouldBe listOf("35.80")
            values(doc, code, "/Invoice/cac:TaxTotal[not(cac:TaxSubtotal)]/cbc:TaxAmount/@currencyID") shouldBe
                listOf("SGD")
            values(doc, code, "/Invoice/cac:TaxTotal").size shouldBe 2
        }
    }

    @Test
    fun `INV-AC-30280 an SGD document has one tax total and no tax currency code`() {
        for ((key, version, _) in keys) {
            val code = key.documentTypeCode
            val rows = TableConformanceGate.applyingRows(fixture, code, version)
            val without = rows.filter { it.businessTermId !in foreignOnly }
            val xml = build(key, local)
            TableConformanceGate.check(xml, code, without) shouldBe emptyList()
            val doc = TableConformanceGate.parse(xml)
            values(doc, code, "/Invoice/cac:TaxTotal").size shouldBe 1
            values(doc, code, "/Invoice/cbc:TaxCurrencyCode") shouldBe emptyList()
            values(doc, code, "/Invoice/cbc:DocumentCurrencyCode") shouldBe listOf("SGD")
        }
    }

    @Test
    fun `INV-AC-30280 a percentage is written only where one is stored`() {
        val mixed =
            TaxBreakdown(
                "SGD",
                "26.535",
                listOf(subtotals[0].copy(taxRate = null), subtotals[1]),
                null,
            )
        val mixedLines = lines("SGD").let { listOf(it[0].copy(taxRate = null), it[1]) }
        for ((key, _, _) in keys) {
            val code = key.documentTypeCode
            val doc = TableConformanceGate.parse(build(key, mixed, mixedLines))
            val sub = "/Invoice/cac:TaxTotal/cac:TaxSubtotal"
            values(doc, code, "$sub[cac:TaxCategory/cbc:ID='S']/cac:TaxCategory/cbc:Percent") shouldBe emptyList()
            values(doc, code, "$sub[cac:TaxCategory/cbc:ID='SR']/cac:TaxCategory/cbc:Percent") shouldBe
                listOf("7.000")
            val cat = if (code == "380") "/Invoice/cac:InvoiceLine" else "/CreditNote/cac:CreditNoteLine"
            val tail = "/cac:Item/cac:ClassifiedTaxCategory/cbc:Percent"
            values(doc, code, "$cat[cbc:ID='1']$tail") shouldBe emptyList()
            values(doc, code, "$cat[cbc:ID='2']$tail") shouldBe listOf("7.000")
        }
    }
}
