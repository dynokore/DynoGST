package com.dynokore.gst.canonical.adapters.events

import com.dynokore.gst.canonical.application.aggregate.AGGREGATE_ITEM_NAME
import com.dynokore.gst.canonical.application.aggregate.AGGREGATE_UNIT
import com.dynokore.gst.canonical.application.aggregate.AggregateAmounts
import com.dynokore.gst.canonical.application.aggregate.AggregateDocumentJson
import com.dynokore.gst.canonical.application.aggregate.MergedLine
import com.dynokore.gst.canonical.application.aggregate.SupplierIdentity
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * [AggregateDocumentJson] over Jackson: the `canonicalDocument` of an aggregate (INV-REQ-437). Every amount comes
 * from the arguments; nothing is computed here. INV-REQ-412: for POS and STI the supplier has the single member
 * `gstn` and the buyer carries the literal in name, identifierValue, address.line1 and address.postalCode; for PCP
 * the supplier carries the literal in its five members and the buyer is empty. The aggregate type is looked up in
 * a three-entry table and anything else throws IllegalArgumentException. The identity triple is always the real
 * one of the [SupplierIdentity] (no service is called).
 */
class JacksonAggregateDocumentJson : AggregateDocumentJson {
    private val mapper = JsonMapper.builder().build()

    override fun build(
        lines: List<MergedLine>,
        amounts: AggregateAmounts,
        isCreditNote: Boolean,
        aggregateType: String,
        supplier: SupplierIdentity,
    ): String {
        val literal =
            requireNotNull(LITERALS[aggregateType]) { "aggregateType is not POS, STI or PCP: '$aggregateType'" }
        val root = mapper.createObjectNode()
        wrap(root, "documentTypeCode", NONE).put(VALUE, if (isCreditNote) CREDIT_NOTE else INVOICE)
        wrap(root, "currency", NONE).put(VALUE, CURRENCY)
        wrap(root, "taxCurrencyCode", NONE).put(VALUE, CURRENCY)
        wrap(root, "aggregateType", NONE).put(VALUE, aggregateType)
        val parties = wrap(root, "parties", IDENTIFYING).putObject(VALUE)
        parties(parties, literal, supplier)
        wrap(root, "identityTriple", IDENTIFYING).putObject(VALUE).apply {
            put("senderId", supplier.senderId)
            put("supplierId", supplier.supplierId)
            put("supplierGstn", supplier.supplierGstn)
        }
        val rateByCode = lines.associate { it.categoryCode to it.rate }
        lines(wrap(root, "lines", NONE).putArray(VALUE), lines, amounts)
        val subtotals = wrap(root, "taxSubtotals", NONE).putArray(VALUE)
        amounts.subtotals.forEach {
            subtotals.addObject().apply {
                put("taxCode", it.categoryCode)
                rateByCode[it.categoryCode]?.let { rate -> put("taxRate", text(rate)) }
                put("taxableAmount", text(it.taxableAmount))
                put("taxAmount", text(it.taxAmount))
            }
        }
        wrap(root, "totals", NONE).putObject(VALUE).apply {
            put("totalExcludingTax", text(amounts.totalExcludingTax))
            put("totalTax", text(amounts.totalTax))
            put("totalIncludingTax", text(amounts.totalIncludingTax))
            put("amountDue", text(amounts.totalIncludingTax))
        }
        return mapper.writeValueAsString(root)
    }

    private fun parties(
        parties: ObjectNode,
        literal: String,
        supplier: SupplierIdentity,
    ) {
        val supplierNode = parties.putObject("supplier")
        val buyerNode = parties.putObject("buyer")
        if (literal == PCP) {
            supplierNode.put("name", literal)
            supplierNode.put("identifierValue", literal)
            supplierNode.put("gstn", literal)
            address(supplierNode, literal)
        } else {
            supplierNode.put("gstn", supplier.supplierGstn)
            buyerNode.put("name", literal)
            buyerNode.put("identifierValue", literal)
            address(buyerNode, literal)
        }
    }

    private fun address(
        party: ObjectNode,
        literal: String,
    ) {
        party.putObject("address").apply {
            put("line1", literal)
            put("postalCode", literal)
        }
    }

    private fun lines(
        target: ArrayNode,
        lines: List<MergedLine>,
        amounts: AggregateAmounts,
    ) {
        val subtotalByCode = amounts.subtotals.associateBy { it.categoryCode }
        lines.forEachIndexed { index, line ->
            val subtotal =
                checkNotNull(subtotalByCode[line.categoryCode]) { "no tax subtotal for ${line.categoryCode}" }
            target.addObject().apply {
                put("lineNumber", index + 1)
                put("description", AGGREGATE_ITEM_NAME)
                put("quantity", 1)
                put("unitCode", AGGREGATE_UNIT)
                put("unitPrice", text(subtotal.taxableAmount))
                put("taxCode", line.categoryCode)
                line.rate?.let { put("taxRate", text(it)) }
                put("lineAmount", text(subtotal.taxableAmount))
                put("taxAmount", text(subtotal.taxAmount))
            }
        }
    }

    private fun wrap(
        root: ObjectNode,
        member: String,
        classification: String,
    ): ObjectNode = root.putObject(member).also { it.put(CLASSIFICATION, classification) }

    private fun text(amount: BigDecimal) = amount.toPlainString()

    private companion object {
        const val PCP = "PCP"

        /** INV-REQ-412: the literal of each aggregate type; an absent key never defaults. */
        val LITERALS = mapOf("POS" to "POS", "STI" to "STI", "PCP" to "PCP")
        const val VALUE = "value"
        const val CLASSIFICATION = "classification"
        const val NONE = "NONE"
        const val IDENTIFYING = "IDENTIFYING"
        const val CURRENCY = "SGD"
        const val INVOICE = "380"
        const val CREDIT_NOTE = "381"
    }
}
