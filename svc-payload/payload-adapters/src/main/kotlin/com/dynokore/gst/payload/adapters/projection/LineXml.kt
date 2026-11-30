package com.dynokore.gst.payload.adapters.projection

import com.dynokore.gst.payload.ubl.ubl_21.cac.CreditNoteLineType
import com.dynokore.gst.payload.ubl.ubl_21.cac.InvoiceLineType
import com.dynokore.gst.payload.ubl.ubl_21.cac.ItemType
import com.dynokore.gst.payload.ubl.ubl_21.cac.PriceType
import com.dynokore.gst.payload.ubl.ubl_21.cac.TaxCategoryType
import com.dynokore.gst.payload.ubl.ubl_21.cac.TaxSchemeType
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
 * currency.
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
)

/** Writes the line elements of the Invoice and the CreditNote roots; one place for the four builders. */
internal object LineXml {
    /** UN/CEFACT code list 5153 value for goods and services tax; UBL requires the TaxScheme element. */
    private const val TAX_SCHEME_ID = "GST"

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
            classifiedTaxCategory.add(
                TaxCategoryType().apply {
                    id = idOf(line.taxCode)
                    taxScheme = TaxSchemeType().apply { id = idOf(TAX_SCHEME_ID) }
                },
            )
        }
}
