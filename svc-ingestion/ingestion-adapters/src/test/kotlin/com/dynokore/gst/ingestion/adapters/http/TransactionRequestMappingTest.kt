package com.dynokore.gst.ingestion.adapters.http

import com.dynokore.gst.ingestion.contract.model.TransactionRequest
import com.dynokore.gst.ingestion.contract.model.TransactionRequestBackfill
import com.dynokore.gst.ingestion.contract.model.TransactionRequestBackfillAffectedPeriod
import com.dynokore.gst.ingestion.contract.model.TransactionRequestCounterparty
import com.dynokore.gst.ingestion.contract.model.TransactionRequestCounterpartySupplier
import com.dynokore.gst.ingestion.contract.model.TransactionRequestCounterpartySupplierApprovedSchemesInner
import com.dynokore.gst.ingestion.contract.model.TransactionRequestDeclaredTotals
import com.dynokore.gst.ingestion.contract.model.TransactionRequestLinesInner
import com.dynokore.gst.ingestion.contract.model.TransactionRequestNetworkIssuance
import com.dynokore.gst.ingestion.contract.model.TransactionRequestNetworkReceipt
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The mapping of the generated public request to the canonical `recordDocument` body (INV-AC-27060). Both sides are
 * parsed to a JSON tree and compared as trees; the expected tree is derived from the request in the test.
 */
class TransactionRequestMappingTest {
    private val mapper = JsonMapper.builder().build()
    private val tenant = UUID.fromString("11111111-2222-3333-4444-555555555555")

    private fun party(name: String) =
        TransactionRequestCounterpartySupplier(
            identifierScheme = "UEN",
            identifierValue = "2020$name",
            partyRef = "PR-$name",
            name = name,
            gstn = "M2-1234567-$name",
            providedBy = TransactionRequestCounterpartySupplier.ProvidedBy.COUNTERPARTY,
            evidenceRef = "EV-$name",
            approvedSchemes =
                listOf(
                    TransactionRequestCounterpartySupplierApprovedSchemesInner(
                        scheme = "GIRO",
                        effectiveFrom = LocalDate.parse("2026-01-01"),
                        effectiveTo = LocalDate.parse("2026-12-31"),
                        evidenceRef = "SCH-$name",
                    ),
                ),
            arcsGstChargeAgreed = true,
        )

    private fun fullLine() =
        TransactionRequestLinesInner(
            lineNumber = 1,
            lineAmount = BigDecimal("10.50"),
            description = "Widget",
            quantity = BigDecimal("2"),
            unitPrice = BigDecimal("5.25"),
            taxCode = "T".repeat(32),
            unitCode = "EA",
            glAccount = "4000",
            businessUnitRef = "BU-7",
            taxAmount = BigDecimal("0.95"),
            inputTaxClaimed = BigDecimal("0.50"),
            apportionmentBasis = "50% business use",
            mixedUse = TransactionRequestLinesInner.MixedUse.CLAIMABLE_PORTION,
        )

    private fun fullReceipt() =
        TransactionRequestNetworkReceipt(
            peppolMessageId = "MSG-1",
            receivedAt = OffsetDateTime.parse("2026-10-01T09:00:00+08:00"),
            supplierEndpointId = "0195:SGUEN1",
            supplierDocumentNumber = "SUP-1",
            buyerDisposition = TransactionRequestNetworkReceipt.BuyerDisposition.ACCEPTED,
            supplierDocUuid = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
        )

    private fun fullTotals() =
        TransactionRequestDeclaredTotals(
            totalExcludingTax = BigDecimal("10.50"),
            totalTax = BigDecimal("0.95"),
            totalIncludingTax = BigDecimal("11.45"),
            exchangeRate = BigDecimal("1.3"),
            exchangeRateSource = "MAS",
        )

    private fun fullBackfill() =
        TransactionRequestBackfill(
            situation = TransactionRequestBackfill.Situation.SILENT_FAILURE_CORRECTION,
            affectedPeriod =
                TransactionRequestBackfillAffectedPeriod(
                    start = LocalDate.parse("2026-07-01"),
                    end = LocalDate.parse("2026-09-30"),
                ),
        )

    private fun full(): TransactionRequest =
        TransactionRequest(
            entityRef = "ENT-1",
            sourceSystem = "erp-acme",
            sourceKey = "INV-1",
            sourceRevision = 3,
            documentFunction = TransactionRequest.DocumentFunction.INVOICE,
            transactionDate = LocalDate.parse("2026-10-01"),
            currency = "SGD",
            lines = listOf(fullLine()),
            documentNumber = "DOC-1",
            postingTimestamp = "2026-10-01T08:00:00+08:00",
            direction = TransactionRequest.Direction.SALE,
            networkReceipt = fullReceipt(),
            networkIssuance = TransactionRequestNetworkIssuance(apMessageId = "AP-1", customizationId = "CUST-1"),
            counterparty = TransactionRequestCounterparty(supplier = party("S"), buyer = party("B")),
            declaredTotals = fullTotals(),
            precedingDocumentNumber = "PREV-1",
            precedingDocumentDate = LocalDate.parse("2026-09-01"),
            precedingBlankJustification = "none",
            evidenceRef = "EV-DOC",
            documentKind = "TAX_INVOICE",
            replacesReceiptNumber = "RCPT-9",
            notes = "a note",
            attachmentRefs = listOf("att-1", "att-2"),
            nettedCreditNoteKeys = setOf("CN-1"),
            gstNotAdjusted = false,
            sourceDocumentRef = "SRC-1",
            buyerInvoiceRefs = setOf("BI-1"),
            backfill = fullBackfill(),
        )

    private fun minimal(): TransactionRequest =
        full().copy(
            networkReceipt = null,
            networkIssuance = null,
            counterparty = null,
            declaredTotals = null,
            documentNumber = null,
            notes = null,
            documentKind = null,
            replacesReceiptNumber = null,
            attachmentRefs = null,
            backfill = null,
        )

    private fun body(request: TransactionRequest): ObjectNode =
        mapper.readTree(TransactionRequestMapping.toRecordBody(request, tenant)) as ObjectNode

    private fun requestTree(request: TransactionRequest): ObjectNode =
        mapper.readTree(mapper.writeValueAsString(request)) as ObjectNode

    private fun members(node: JsonNode): Set<String> = node.propertyNames().toSet()

    @Test
    fun `INV-AC-27060 counterparty is carried as parties`() {
        val request = full()
        val out = body(request)
        out.get("parties") shouldBe requestTree(request).get("counterparty")
        out.has("counterparty") shouldBe false
    }

    @Test
    fun `INV-AC-27060 notes is carried as invoiceNote and absent notes gives no invoiceNote`() {
        val request = full()
        body(request).get("invoiceNote").asString() shouldBe "a note"
        body(request).has("notes") shouldBe false
        body(request.copy(notes = null)).has("invoiceNote") shouldBe false
    }

    @Test
    fun `INV-AC-27060 the tenant id is added`() {
        body(full()).get("tenantId").asString() shouldBe tenant.toString()
        val other = UUID.fromString("99999999-2222-3333-4444-555555555555")
        mapper.readTree(TransactionRequestMapping.toRecordBody(full(), other)).get("tenantId").asString() shouldBe
            other.toString()
    }

    @Test
    fun `INV-AC-27060 backfill is consumed and never reaches the body`() {
        val request = full()
        requestTree(request).has("backfill") shouldBe true
        body(request).has("backfill") shouldBe false
    }

    @Test
    fun `INV-AC-27060 every other member is forwarded equal`() {
        val request = full()
        val expected = requestTree(request)
        listOf("backfill", "counterparty", "notes").forEach { expected.remove(it) }
        val out = body(request)
        out.remove("parties")
        out.remove("invoiceNote")
        out.remove("tenantId")
        out shouldBe expected
        out.get("documentKind").asString() shouldBe "TAX_INVOICE"
        out.get("replacesReceiptNumber").asString() shouldBe "RCPT-9"
        members(out).contains("attachmentRefs") shouldBe true
        out
            .get("lines")
            .get(0)
            .get("taxCode")
            .asString()
            .length shouldBe 32
        out.get("lines").get(0).has("inputTaxClaimed") shouldBe true
        out.get("lines").get(0).has("glAccount") shouldBe true
    }

    @Test
    fun `INV-AC-27060 a member absent in the request is absent in the body`() {
        val out = body(minimal())
        listOf(
            "documentNumber",
            "documentKind",
            "replacesReceiptNumber",
            "attachmentRefs",
            "parties",
            "invoiceNote",
        ).forEach {
            out.has(it) shouldBe false
        }
        out.properties().none { it.value.isNull } shouldBe true
    }

    private val bodyMembers =
        setOf(
            "entityRef",
            "sourceSystem",
            "sourceKey",
            "sourceRevision",
            "documentFunction",
            "transactionDate",
            "currency",
            "lines",
            "documentNumber",
            "postingTimestamp",
            "direction",
            "networkReceipt",
            "networkIssuance",
            "parties",
            "declaredTotals",
            "precedingDocumentNumber",
            "precedingDocumentDate",
            "precedingBlankJustification",
            "evidenceRef",
            "documentKind",
            "replacesReceiptNumber",
            "invoiceNote",
            "attachmentRefs",
            "nettedCreditNoteKeys",
            "gstNotAdjusted",
            "sourceDocumentRef",
            "buyerInvoiceRefs",
            "tenantId",
        )
    private val partyMembers =
        setOf(
            "identifierScheme",
            "identifierValue",
            "partyRef",
            "name",
            "gstn",
            "providedBy",
            "evidenceRef",
            "approvedSchemes",
            "arcsGstChargeAgreed",
        )
    private val lineMembers =
        setOf(
            "lineNumber",
            "lineAmount",
            "description",
            "quantity",
            "unitPrice",
            "taxCode",
            "unitCode",
            "glAccount",
            "businessUnitRef",
            "taxAmount",
            "inputTaxClaimed",
            "apportionmentBasis",
            "mixedUse",
        )

    @Test
    fun `INV-AC-27060 the body has exactly the expected member names for a full request`() {
        val out = body(full())
        members(out) shouldBe bodyMembers
        val party = out.get("parties").get("supplier")
        members(party) shouldBe partyMembers
        members(party.get("approvedSchemes").get(0)) shouldBe
            setOf("scheme", "effectiveFrom", "effectiveTo", "evidenceRef")
        members(out.get("lines").get(0)) shouldBe lineMembers
    }

    @Test
    fun `INV-AC-27060 a party with only partyRef is carried unchanged`() {
        val only = TransactionRequestCounterpartySupplier(partyRef = "PR-ONLY")
        val request = full().copy(counterparty = TransactionRequestCounterparty(supplier = only, buyer = only))
        val parties = body(request).get("parties")
        members(parties.get("supplier")) shouldBe setOf("partyRef")
        members(parties.get("buyer")) shouldBe setOf("partyRef")
        parties shouldBe requestTree(request).get("counterparty")
    }
}
