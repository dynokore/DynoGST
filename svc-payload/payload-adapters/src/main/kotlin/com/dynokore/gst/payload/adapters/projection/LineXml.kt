package com.dynokore.gst.payload.adapters.projection

import com.dynokore.gst.payload.ubl.ubl_21.cac.CreditNoteLineType
import com.dynokore.gst.payload.ubl.ubl_21.cac.InvoiceLineType
import com.dynokore.gst.payload.ubl.ubl_21.cac.ItemType
import com.dynokore.gst.payload.ubl.ubl_21.cac.PriceType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.CreditedQuantityType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.DescriptionType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.IDType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.InvoicedQuantityType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.LineExtensionAmountType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.PriceAmountType
import java.math.BigDecimal

/**
 * One stored document line (INV-AC-30260). [quantity], [unitPrice] and [lineAmount] are the stored decimal texts,
 * written as they are; [taxCode] is the category code stored with the line, never mapped; [currency] is the document
 * currency; [taxRate] is the stored percentage text, null when absent.
 */
data class LineInput(
    val lineNumber: Int,
    val description: String,
    val quantity: BigDecimal,
    val unitCode: String?,
    val unitPrice: String,
    val lineAmount: String,
    val taxCode: String,
    val currency: String,
    val taxRate: String? = null,
)

/** Writes the line elements of the Invoice and the CreditNote roots; one place for the four builders. */
internal object LineXml {
    fun invoiceLines(lines: List<LineInput>): List<InvoiceLineType> =
        lines.map { line ->
            InvoiceLineType().apply {
                id = idOf(line.lineNumber.toString())
                invoicedQuantity =
                    InvoicedQuantityType().apply {
                        value = line.quantity
                        unitCode = line.unitCode
                    }
                lineExtensionAmount =
                    LineExtensionAmountType().apply {
                        value = BigDecimal(line.lineAmount)
                        currencyID = line.currency
                    }
                item = item(line)
                price = price(line)
            }
        }

    fun creditNoteLines(lines: List<LineInput>): List<CreditNoteLineType> =
        lines.map { line ->
            CreditNoteLineType().apply {
                id = idOf(line.lineNumber.toString())
                creditedQuantity =
                    CreditedQuantityType().apply {
                        value = line.quantity
                        unitCode = line.unitCode
                    }
                lineExtensionAmount =
                    LineExtensionAmountType().apply {
                        value = BigDecimal(line.lineAmount)
                        currencyID = line.currency
                    }
                item = item(line)
                price = price(line)
            }
        }

    private fun idOf(text: String) = IDType().apply { value = text }

    private fun price(line: LineInput) =
        PriceType().apply {
            priceAmount =
                PriceAmountType().apply {
                    value = BigDecimal(line.unitPrice)
                    currencyID = line.currency
                }
        }

    private fun item(line: LineInput) =
        ItemType().apply {
            description.add(DescriptionType().apply { value = line.description })
            classifiedTaxCategory.add(TaxXml.category(line.taxCode, line.taxRate))
        }
}
