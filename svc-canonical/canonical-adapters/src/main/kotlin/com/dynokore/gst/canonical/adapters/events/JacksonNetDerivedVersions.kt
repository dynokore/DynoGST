package com.dynokore.gst.canonical.adapters.events

import com.dynokore.gst.canonical.application.netting.NetDerivedVersions
import com.dynokore.gst.canonical.domain.document.NewVersion
import com.dynokore.gst.canonical.domain.netting.Derived
import com.dynokore.gst.canonical.domain.netting.NetLine
import com.dynokore.gst.canonical.domain.netting.NetTotals
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Builds the derived version of a net derivation (INV-REQ-558 behavior 6): the canonical document text of the base
 * version with exactly `lines`, `taxSubtotals` and `totals` replaced by the derived values, every other member as it
 * was in the base, in its place and with its own classification. A derived line that has the line number of a base
 * line keeps that base line unchanged; the adjustment lines are new. Money is a decimal string of scale 2 (API-12).
 * [baseOf] returns the stored base version (its canonical text and metadata) and fails for an unknown one.
 *
 * Tax rates (contract member `taxRate`) are written only where the stored inputs determine them. The stored text of
 * each netted credit note is read through [baseOf] by its Doc UUID and version; a failure of [baseOf] propagates and
 * nothing is swallowed. An adjustment line carries the string `taxRate` of the credit note line it negates (paired
 * in the order of `NetDerivation`: notes in the order of `Derived.creditNotes`, lines by `lineNumber`) only when that
 * stored line has the same `taxCode`. A derived subtotal carries the `taxRate` string of the original's subtotal of
 * its tax code only when every line and tax subtotal of that code, in the original and in every netted credit note,
 * has a string `taxRate` and all are equal as decimal numbers; otherwise the member is absent.
 */
class JacksonNetDerivedVersions(
    private val baseOf: (docUuid: UUID, version: Int) -> NewVersion,
) : NetDerivedVersions {
    private val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()

    override fun build(
        docUuid: UUID,
        baseVersion: Int,
        derived: Derived,
    ): NewVersion {
        val base = baseOf(docUuid, baseVersion)
        val root = mapper.readTree(base.canonical) as ObjectNode
        val baseLines = member(root, LINES).get(VALUE).associateBy { it.get("lineNumber").asInt() }
        val notes = derived.creditNotes.map { baseOf(it.docUuid, it.version).canonical.let(mapper::readTree) }
        val sources =
            derived.creditNotes.indices.flatMap { n ->
                derived.creditNotes[n]
                    .lines
                    .sortedBy { it.lineNumber }
                    .map { notes[n] to it.lineNumber }
            }
        var next = 0
        val lines = mapper.createArrayNode()
        derived.lines.forEach { line ->
            lines.add(
                baseLines[line.lineNumber] ?: adjustment(line).also { node ->
                    sources.getOrNull(next++)?.let { (note, number) -> storedRate(note, number, line.taxCode) }?.let {
                        node.put(TAX_RATE, it)
                    }
                },
            )
        }
        member(root, LINES).set(VALUE, lines)
        val subtotals = mapper.createArrayNode()
        derived.subtotals.forEach {
            val node =
                mapper
                    .createObjectNode()
                    .put("taxCode", it.taxCode)
                    .put("taxableAmount", money(it.taxableAmount))
                    .put("taxAmount", money(it.taxAmount))
            subtotalRate(root, notes, it.taxCode)?.let { rate -> node.put(TAX_RATE, rate) }
            subtotals.add(node)
        }
        member(root, SUBTOTALS).set(VALUE, subtotals)
        totals(member(root, TOTALS).get(VALUE) as ObjectNode, derived.totals)
        return base.copy(canonical = mapper.writeValueAsString(root))
    }

    private fun member(
        root: ObjectNode,
        name: String,
    ): ObjectNode = checkNotNull(root.get(name) as? ObjectNode) { "the base canonical document has no $name member" }

    private fun items(
        document: JsonNode,
        name: String,
    ): List<JsonNode> =
        document
            .get(name)
            ?.get(VALUE)
            ?.toList()
            .orEmpty()

    private fun rateOf(item: JsonNode): String? = item.get(TAX_RATE)?.takeIf { it.isString }?.asString()

    private fun storedRate(
        note: JsonNode,
        lineNumber: Int,
        taxCode: String,
    ): String? =
        items(note, LINES)
            .firstOrNull { it.get("lineNumber")?.asInt() == lineNumber }
            ?.takeIf { it.get("taxCode")?.takeIf { code -> code.isString }?.asString() == taxCode }
            ?.let(::rateOf)

    private fun subtotalRate(
        original: JsonNode,
        notes: List<JsonNode>,
        taxCode: String,
    ): String? {
        fun contributing(document: JsonNode) =
            (items(document, LINES) + items(document, SUBTOTALS)).filter {
                it.get("taxCode")?.takeIf { code -> code.isString }?.asString() == taxCode
            }
        val own = items(original, SUBTOTALS).firstOrNull { it.get("taxCode")?.asString() == taxCode }?.let(::rateOf)
        val rates = (listOf(original) + notes).flatMap(::contributing).map(::rateOf)
        val numbers = rates.map { it?.toBigDecimalOrNull() }.filterNotNull()
        val agree = numbers.size == rates.size && numbers.all { it.compareTo(numbers.first()) == 0 }
        return own.takeIf { rates.isNotEmpty() && agree }
    }

    private fun adjustment(line: NetLine): ObjectNode =
        mapper
            .createObjectNode()
            .put("lineNumber", line.lineNumber)
            .put("description", ADJUSTMENT_DESCRIPTION)
            .also { it.set(QUANTITY, mapper.getNodeFactory().numberNode(line.quantity)) }
            .put("unitPrice", money(line.unitPrice))
            .put("lineAmount", money(line.lineAmount))
            .put("taxCode", line.taxCode)
            .put("taxAmount", money(line.taxAmount))

    private fun totals(
        target: ObjectNode,
        totals: NetTotals,
    ) {
        target.put("totalExcludingTax", money(totals.excludingTax))
        target.put("totalTax", money(totals.tax))
        target.put("totalIncludingTax", money(totals.includingTax))
        target.put("amountDue", money(totals.includingTax))
        target.remove("paidAmount")
        target.remove("roundingAmount")
        totals.sgdExcludingTax?.let { target.put("sgdTotalExcludingTax", money(it)) }
        totals.sgdTax?.let { target.put("sgdTotalTax", money(it)) }
        totals.sgdIncludingTax?.let { target.put("sgdTotalIncludingTax", money(it)) }
    }

    private fun money(amount: BigDecimal): String = amount.setScale(SCALE, RoundingMode.UNNECESSARY).toPlainString()

    private companion object {
        const val LINES = "lines"
        const val SUBTOTALS = "taxSubtotals"
        const val TOTALS = "totals"
        const val VALUE = "value"
        const val TAX_RATE = "taxRate"
        const val QUANTITY = "quantity"
        const val SCALE = 2
        const val ADJUSTMENT_DESCRIPTION = "Credit note adjustment"
    }
}

/**
 * Remembers the version [delegate] built last on this thread, so the caller that stages the event of the same
 * version can read its canonical document text without building it twice. Reading before any build fails closed.
 */
class CapturingNetDerivedVersions(
    private val delegate: NetDerivedVersions,
) : NetDerivedVersions {
    private val last = ThreadLocal<NewVersion>()

    override fun build(
        docUuid: UUID,
        baseVersion: Int,
        derived: Derived,
    ): NewVersion = delegate.build(docUuid, baseVersion, derived).also { last.set(it) }

    /** The canonical document text of the version built last on this thread, and forgets it. */
    fun takeCanonical(): String {
        val built = checkNotNull(last.get()) { "no derived version was built on this thread" }
        last.remove()
        return built.canonical
    }
}
