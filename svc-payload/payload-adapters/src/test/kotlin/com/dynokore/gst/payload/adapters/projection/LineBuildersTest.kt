package com.dynokore.gst.payload.adapters.projection

import com.dynokore.gst.payload.adapters.build.ActivePackRead
import com.dynokore.gst.payload.adapters.build.PintSgPayloadProjector
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.Projection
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
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.LocalDate

/** INV-AC-30260: the four builders write every stored line with its stored category code. */
class LineBuildersTest {
    private val mapper = JsonMapper()
    private val fixture: JsonNode =
        mapper.readTree(
            javaClass.getResourceAsStream("/mde/mde-pack-line-fixture.json") ?: error("line fixture is missing"),
        )
    private val registry = DocumentBuilderRegistry.standard()
    private val input =
        PartyIdentifierInput(
            PartyInput("SG_UEN", "201888888A"),
            PartyInput("0195", "SSC-CENTRE-9"),
            IdentityTriple("0195:201912345A", "201912345A", "M2-1234567-8"),
        )
    private val lines =
        listOf(
            LineInput(1, "Widget", BigDecimal("10.5"), "C62", "12.340000", "129.57", "S", "SGD"),
            LineInput(2, "Freight", BigDecimal("1"), null, "50.00", "50.00", "ZR", "SGD"),
            LineInput(3, "Gadget", BigDecimal("2"), "H87", "3.1", "6.20", "S", "SGD"),
        )
    private val keys =
        listOf("380", "381").flatMap { code ->
            listOf(
                SpecificationFamily.PINT_SG to "PINT-SG-1.0",
                SpecificationFamily.SG_PEPPOL_BIS to "SG-PEPPOL-BIS-1.0",
            ).map { (family, version) -> Triple(BuilderKey(family, code), version, family) }
        }

    private fun build(
        key: BuilderKey,
        given: List<LineInput> = lines,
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
                null,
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

    private fun linePath(code: String) =
        if (code ==
            "380"
        ) {
            "/Invoice/cac:InvoiceLine"
        } else {
            "/CreditNote/cac:CreditNoteLine"
        }

    private fun quantity(code: String) = if (code == "380") "cbc:InvoicedQuantity" else "cbc:CreditedQuantity"

    @Test
    fun `INV-AC-30260 each builder writes the lines in order and passes the gate`() {
        for ((key, version, _) in keys) {
            val code = key.documentTypeCode
            val xml = build(key)
            val rows = TableConformanceGate.applyingRows(fixture, code, version)
            TableConformanceGate.check(xml, code, rows) shouldBe emptyList()
            val doc = TableConformanceGate.parse(xml)
            val base = linePath(code)
            values(doc, code, "$base/cbc:ID") shouldBe lines.map { it.lineNumber.toString() }
            values(doc, code, "$base/${quantity(code)}") shouldBe lines.map { it.quantity.toPlainString() }
            values(doc, code, "$base/${quantity(code)}/@unitCode") shouldBe listOf("C62", "H87")
            values(doc, code, "$base/cbc:LineExtensionAmount") shouldBe lines.map { it.lineAmount }
            values(doc, code, "$base/cbc:LineExtensionAmount/@currencyID") shouldBe lines.map { "SGD" }
            values(doc, code, "$base/cac:Price/cbc:PriceAmount") shouldBe lines.map { it.unitPrice }
            values(doc, code, "$base/cac:Price/cbc:PriceAmount/@currencyID") shouldBe lines.map { "SGD" }
            values(doc, code, "$base/cac:Item/cbc:Description") shouldBe lines.map { it.description }
            values(doc, code, "$base/cac:Item/cac:ClassifiedTaxCategory/cbc:ID") shouldBe lines.map { it.taxCode }
            values(doc, code, "$base/cac:Item/cac:ClassifiedTaxCategory/cac:TaxScheme/cbc:ID") shouldBe
                lines.map { "GST" }
        }
    }

    @Test
    fun `INV-AC-30260 the credit note builders write no invoice line names`() {
        for ((key, _, _) in keys.filter { it.first.documentTypeCode == "381" }) {
            val doc = TableConformanceGate.parse(build(key))
            values(doc, "381", "/CreditNote/cac:CreditNoteLine/cbc:ID") shouldBe listOf("1", "2", "3")
            doc.getElementsByTagNameNS("*", "InvoiceLine").length shouldBe 0
            doc.getElementsByTagNameNS("*", "InvoicedQuantity").length shouldBe 0
        }
    }

    private fun rowsWithout(
        code: String,
        mutate: (ArrayNode) -> Any?,
    ): List<GateRow> {
        val copy = fixture.deepCopy()
        mutate(copy.path("rows") as ArrayNode)
        return TableConformanceGate.applyingRows(copy, code, "PINT-SG-1.0")
    }

    private fun entryOf(
        rows: ArrayNode,
        id: String,
    ): ObjectNode =
        rows
            .first { it.path("businessTermId").stringValue() == id }
            .path("specifications")
            .first { it.path("specificationVersion").stringValue() == "PINT-SG-1.0" } as ObjectNode

    @Test
    fun `INV-AC-30260 a row without its credit note path fails (a) for 381 and passes for 380`() {
        val drop = { rows: ArrayNode -> entryOf(rows, "IBT-901").remove("creditNoteSyntaxPath") }
        val key381 = BuilderKey(SpecificationFamily.PINT_SG, "381")
        val key380 = BuilderKey(SpecificationFamily.PINT_SG, "380")
        val failures = TableConformanceGate.check(build(key381), "381", rowsWithout("381", drop))
        failures.any { it.startsWith("(a) row IBT-901") } shouldBe true
        TableConformanceGate.check(build(key380), "380", rowsWithout("380", drop)) shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30260 the credit note path on a row of one type code fails (c)`() {
        val only380 = { rows: ArrayNode ->
            (rows.first { it.path("businessTermId").stringValue() == "IBT-901" } as ObjectNode)
                .putArray("documentTypeCodes")
                .add("380")
        }
        val failures =
            TableConformanceGate.check(
                build(BuilderKey(SpecificationFamily.PINT_SG, "380")),
                "380",
                rowsWithout("380", only380),
            )
        failures.any { it.startsWith("(c) row IBT-901 creditNoteSyntaxPath") } shouldBe true
    }

    @Test
    fun `INV-AC-30260 the credit note path with another first step fails (c)`() {
        val wrong = { rows: ArrayNode ->
            entryOf(rows, "IBT-901").put("creditNoteSyntaxPath", "/Invoice/cac:InvoiceLine/cbc:ID")
        }
        val failures =
            TableConformanceGate.check(
                build(BuilderKey(SpecificationFamily.PINT_SG, "381")),
                "381",
                rowsWithout("381", wrong),
            )
        failures.any { it.startsWith("(c) row IBT-901 creditNoteSyntaxPath") } shouldBe true
    }

    private fun document(
        typeCode: String,
        member: String = "value",
    ): String =
        """
        {"documentTypeCode":{"value":"$typeCode"},
         "parties":{"value":{
           "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A"},
           "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A"}}},
         "documentNumber":{"value":"INV-2026-000123"},"documentDate":{"value":"2026-03-20"},
         "currency":{"value":"SGD"},
         "lines":{"$member":[
           {"lineNumber":1,"description":"Widget","quantity":10.5,"unitPrice":"12.340000","lineAmount":"129.57",
            "taxCode":"S","taxAmount":"0.00","unitCode":"C62"},
           {"lineNumber":2,"description":"Freight","quantity":1,"unitPrice":"50.00","lineAmount":"50.00",
            "taxCode":"ZR","taxAmount":"0.00"}]},
         "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A","supplierGstn":"M2-1234567-8"}}}
        """.trimIndent()

    private val projector =
        PintSgPayloadProjector(
            { "PINT_SG" },
            { ActivePackRead("mde-core", "TEST", MdePackOffNetworkPrefix("{}"), "{}") },
        )

    @Test
    fun `INV-AC-30260 the projector writes every stored line with its stored tax code`() {
        for (code in listOf("380", "381")) {
            val built = projector.project(BuildInput("E-001", document(code), null, "SALE", true), "TYPE_2")
            val xml = String((built as Projection.Built).bytes, Charsets.UTF_8)
            val doc = TableConformanceGate.parse(xml)
            val base = linePath(code)
            values(doc, code, "$base/cbc:ID") shouldBe listOf("1", "2")
            values(doc, code, "$base/${quantity(code)}") shouldBe listOf("10.5", "1")
            values(doc, code, "$base/cac:Item/cac:ClassifiedTaxCategory/cbc:ID") shouldBe listOf("S", "ZR")
        }
    }

    @Test
    fun `INV-AC-30260 a look-alike lines member is not read`() {
        val built = projector.project(BuildInput("E-001", document("380", "values"), null, "SALE", true), "TYPE_2")
        val xml = String((built as Projection.Built).bytes, Charsets.UTF_8)
        values(TableConformanceGate.parse(xml), "380", "/Invoice/cac:InvoiceLine") shouldBe emptyList()
    }
}
