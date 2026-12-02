package com.dynokore.gst.payload.adapters.projection

import com.dynokore.gst.payload.ubl.ubl_21.cac.TaxCategoryType
import com.dynokore.gst.payload.ubl.ubl_21.cac.TaxSchemeType
import com.dynokore.gst.payload.ubl.ubl_21.cac.TaxSubtotalType
import com.dynokore.gst.payload.ubl.ubl_21.cac.TaxTotalType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.DocumentCurrencyCodeType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.IDType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.PercentType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.TaxAmountType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.TaxCurrencyCodeType
import com.dynokore.gst.payload.ubl.ubl_21.cbc.TaxableAmountType
import com.dynokore.gst.payload.ubl.ubl_21.creditnote.CreditNoteType
import com.dynokore.gst.payload.ubl.ubl_21.invoice.InvoiceType
import java.math.BigDecimal

/** One stored tax subtotal (INV-AC-30280): decimal texts as stored; [taxRate] is null when the member is absent. */
data class TaxSubtotalInput(
    val taxCode: String,
    val taxableAmount: String,
    val taxAmount: String,
    val taxRate: String?,
)

/**
 * The stored tax breakdown of a document: the document [currency], the stored total tax, the stored subtotals in
 * stored order and, for a foreign-currency document, the stated total tax in SGD. Nothing here is computed.
 */
data class TaxBreakdown(
    val currency: String,
    val totalTax: String,
    val subtotals: List<TaxSubtotalInput>,
    val sgdTotalTax: String?,
)

/** Writes the tax elements of the Invoice and the CreditNote roots; one place for the four builders. */
internal object TaxXml {
    private const val TAX_SCHEME_ID = "GST"
    private const val TAX_CURRENCY = "SGD"

    /** Writes the breakdown into an Invoice; a null breakdown writes nothing. */
    fun writeTo(
        invoice: InvoiceType,
        breakdown: TaxBreakdown?,
    ) {
        if (breakdown == null) return
        invoice.documentCurrencyCode = documentCurrency(breakdown)
        invoice.taxCurrencyCode = taxCurrency(breakdown)
        invoice.taxTotal.addAll(taxTotals(breakdown))
    }

    /** Writes the breakdown into a CreditNote; a null breakdown writes nothing. */
    fun writeTo(
        note: CreditNoteType,
        breakdown: TaxBreakdown?,
    ) {
        if (breakdown == null) return
        note.documentCurrencyCode = documentCurrency(breakdown)
        note.taxCurrencyCode = taxCurrency(breakdown)
        note.taxTotal.addAll(taxTotals(breakdown))
    }

    private fun documentCurrency(breakdown: TaxBreakdown): DocumentCurrencyCodeType =
        DocumentCurrencyCodeType().apply { value = breakdown.currency }

    /** The tax currency code is the fixed `SGD`, written only for a foreign-currency document. */
    private fun taxCurrency(breakdown: TaxBreakdown): TaxCurrencyCodeType? =
        if (foreign(breakdown)) TaxCurrencyCodeType().apply { value = TAX_CURRENCY } else null

    /** The document-currency tax total with its subtotals, then, for a foreign currency, the SGD tax total alone. */
    private fun taxTotals(breakdown: TaxBreakdown): List<TaxTotalType> {
        val main =
            TaxTotalType().apply {
                taxAmount = amount(breakdown.totalTax, breakdown.currency)
                breakdown.subtotals.forEach { taxSubtotal.add(subtotal(it, breakdown.currency)) }
            }
        if (!foreign(breakdown)) return listOf(main)
        val sgd =
            TaxTotalType().apply {
                taxAmount = amount(checkNotNull(breakdown.sgdTotalTax), TAX_CURRENCY)
            }
        return listOf(main, sgd)
    }

    private fun foreign(breakdown: TaxBreakdown) = breakdown.currency != TAX_CURRENCY

    private fun amount(
        text: String,
        currency: String,
    ) = TaxAmountType().apply {
        value = BigDecimal(text)
        currencyID = currency
    }

    private fun subtotal(
        item: TaxSubtotalInput,
        currency: String,
    ) = TaxSubtotalType().apply {
        taxableAmount =
            TaxableAmountType().apply {
                value = BigDecimal(item.taxableAmount)
                currencyID = currency
            }
        taxAmount = amount(item.taxAmount, currency)
        taxCategory = category(item.taxCode, item.taxRate)
    }

    /** A category with its code, its percentage only when stored, and the GST scheme (also used by the lines). */
    fun category(
        code: String,
        rate: String?,
    ) = TaxCategoryType().apply {
        id = IDType().apply { value = code }
        if (rate != null) percent = PercentType().apply { value = BigDecimal(rate) }
        taxScheme = TaxSchemeType().apply { id = IDType().apply { value = TAX_SCHEME_ID } }
    }
}
