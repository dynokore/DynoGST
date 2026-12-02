package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.projection.BuildResult
import com.dynokore.gst.payload.adapters.projection.BuilderKey
import com.dynokore.gst.payload.adapters.projection.BuilderLookup
import com.dynokore.gst.payload.adapters.projection.DocumentBuilder
import com.dynokore.gst.payload.adapters.projection.DocumentBuilderRegistry
import com.dynokore.gst.payload.adapters.projection.EndpointInputs
import com.dynokore.gst.payload.adapters.projection.LineInput
import com.dynokore.gst.payload.adapters.projection.TaxBreakdown
import com.dynokore.gst.payload.adapters.projection.TaxSubtotalInput
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.BuildNotReady
import com.dynokore.gst.payload.application.build.PayloadProjector
import com.dynokore.gst.payload.application.build.Projection
import com.dynokore.gst.payload.application.build.SpecificationFamilySource
import com.dynokore.gst.payload.domain.Direction
import com.dynokore.gst.payload.domain.SpecificationFamily
import com.dynokore.gst.payload.domain.SubmissionType
import com.dynokore.gst.payload.domain.header.DocumentHeaderInput
import com.dynokore.gst.payload.domain.party.IdentityTriple
import com.dynokore.gst.payload.domain.party.PartyIdentifierInput
import com.dynokore.gst.payload.domain.party.PartyInput
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Projects the stored canonical document of an ordinary document to PINT-SG XML through the builders of
 * [DocumentBuilderRegistry.standard]. A document of an aggregate (non-null `aggregateId`) gets the placeholder literal
 * of its aggregate type from the active MDE pack as its invoice note (IBT-022), replacing any note; a pack that gives
 * none, a term other than IBT-022 or an invalid entry blocks the build. A null
 * direction is blocked, never defaulted. [activePack] answers the one read of the active MDE pack of a build (its
 * identifier, version, off-network prefix source and contents), or null while none is active, which is [BuildNotReady].
 */
class PintSgPayloadProjector(
    private val families: SpecificationFamilySource,
    private val activePack: () -> ActivePackRead?,
    private val registry: DocumentBuilderRegistry = DocumentBuilderRegistry.standard(),
    private val mapper: ObjectMapper = ObjectMapper(),
) : PayloadProjector {
    override fun project(
        input: BuildInput,
        submissionType: String,
    ): Projection =
        try {
            build(input, submissionType)
        } catch (e: Blocking) {
            Projection.Blocked(e.trace, e.packVersion)
        }

    private fun build(
        input: BuildInput,
        submissionType: String,
    ): Projection {
        val direction = input.direction ?: throw blocking(DIRECTION_ABSENT)
        val document = mapper.readTree(input.canonicalDocument)
        val typeCode = typeCodeOf(document)
        val family = SpecificationFamily.valueOf(families.familyOf(input.familyRequest()))
        val pack = activePack() ?: throw BuildNotReady("no active MDE pack")
        return namingPack(pack.version) {
            val literal = if (input.aggregateId == null) null else aggregateNote(document, pack.contents)
            val header =
                if (literal == null) DocumentFields.header(document) else DocumentFields.header(document, literal)
            val result =
                builderOf(BuilderKey(family, typeCode)).build(
                    parties(document),
                    header,
                    Direction.valueOf(direction),
                    family,
                    SubmissionType.valueOf(submissionType),
                    EndpointInputs(
                        input.counterpartyOnNetwork,
                        pack.prefix,
                        literal?.takeIf { it == "POS" || it == "STI" },
                    ),
                    LineReader { detail -> blockingOf(LINE_INCOMPLETE, detail) }.read(document),
                    TaxReader { detail -> blockingOf(TAX_BREAKDOWN_INCOMPLETE, detail) }.read(document),
                )
            projection(result, pack)
        }
    }

    /** A block after the one read of the pack names the version that read answered. */
    private fun namingPack(
        version: String,
        block: () -> Projection,
    ): Projection =
        try {
            block()
        } catch (e: Blocking) {
            e.packVersion = version
            throw e
        }

    private fun aggregateNote(
        document: JsonNode,
        contents: String,
    ): String {
        val type =
            DocumentFields.text(document.path("aggregateType").path("value"))
                ?: throw blocking(AGGREGATE_TYPE_ABSENT)
        return AggregateNoteRule(contents) { reason, detail -> blockingOf(reason, detail.toList()) }.noteOf(type)
    }

    private fun typeCodeOf(document: JsonNode): String =
        DocumentFields.text(document.path("documentTypeCode").path("value")) ?: throw blocking(TYPE_CODE_ABSENT)

    private fun builderOf(key: BuilderKey): DocumentBuilder =
        when (val lookup = registry.find(key)) {
            is BuilderLookup.Found -> lookup.builder

            is BuilderLookup.NoBuilder -> throw blocking(
                "NO_BUILDER",
                "key" to "${key.specificationFamily}:${key.documentTypeCode}",
            )
        }

    private fun projection(
        result: BuildResult,
        pack: ActivePackRead,
    ): Projection =
        when (result) {
            is BuildResult.Built -> {
                Projection.Built(
                    result.xml.toByteArray(Charsets.UTF_8),
                    packVersion = pack.version,
                    packContents = pack.contents,
                    packIdentifier = pack.identifier,
                )
            }

            is BuildResult.Refused -> {
                throw blocking("REFUSED", "refusal" to result.reason.name)
            }

            is BuildResult.EndpointRefused -> {
                throw blocking("ENDPOINT_REFUSED", "result" to result.result.toString())
            }

            is BuildResult.CustomizationIdUnpublished -> {
                throw blocking(
                    "CUSTOMIZATION_ID_UNPUBLISHED",
                    "family" to result.family.name,
                    "type" to result.submissionType.name,
                )
            }
        }

    private fun parties(document: JsonNode): PartyIdentifierInput {
        val parties = document.path("parties").path("value")
        return PartyIdentifierInput(
            party(parties.path("buyer")),
            party(parties.path("supplier")),
            DocumentFields.triple(document.path("identityTriple").path("value")),
        )
    }

    private fun party(node: JsonNode): PartyInput =
        PartyInput(
            DocumentFields.text(node.path("identifierScheme")) ?: throw blocking(PARTY_ABSENT),
            DocumentFields.text(node.path("identifierValue")) ?: throw blocking(PARTY_ABSENT),
        )

    private fun blocking(
        reason: String,
        vararg details: Pair<String, String>,
    ): Blocking = blockingOf(reason, details.toList())

    private fun blockingOf(
        reason: String,
        details: List<Pair<String, String>>,
    ): Blocking {
        val trace = mapper.createObjectNode().put("reason", reason)
        details.forEach { (k, v) -> trace.put(k, v) }
        return Blocking(mapper.writeValueAsString(trace))
    }

    /** The projection cannot be built; carries the validation trace. Stackless: it is control flow. */
    private class Blocking(
        val trace: String,
        var packVersion: String? = null,
    ) : RuntimeException(null, null, false, false)

    companion object {
        const val DIRECTION_ABSENT = "DIRECTION_ABSENT"
        const val TYPE_CODE_ABSENT = "DOCUMENT_TYPE_CODE_ABSENT"
        const val AGGREGATE_TYPE_ABSENT = "AGGREGATE_TYPE_ABSENT"
        const val AGGREGATE_LITERAL_ABSENT = "AGGREGATE_LITERAL_ABSENT"
        const val AGGREGATE_LITERAL_INVALID = "AGGREGATE_LITERAL_INVALID"
        const val AGGREGATE_LITERAL_TERM_UNSUPPORTED = "AGGREGATE_LITERAL_TERM_UNSUPPORTED"
        const val LINE_INCOMPLETE = "LINE_INCOMPLETE"
        const val TAX_BREAKDOWN_INCOMPLETE = "TAX_BREAKDOWN_INCOMPLETE"
        const val PARTY_ABSENT = "PARTY_IDENTIFIER_ABSENT"
    }
}

/** Reads the plain members of a stored canonical document; an absent or non-text member is null. */
private object DocumentFields {
    private const val TRIPLE_SIZE = 3

    fun triple(node: JsonNode): IdentityTriple? {
        val ids =
            listOfNotNull(text(node.path("senderId")), text(node.path("supplierId")), text(node.path("supplierGstn")))
        return if (ids.size == TRIPLE_SIZE) IdentityTriple(ids[0], ids[1], ids[2]) else null
    }

    fun header(
        document: JsonNode,
        note: String? = text(document.path("invoiceNote").path("value")),
    ): DocumentHeaderInput =
        DocumentHeaderInput(
            documentNumber = text(document.path("documentNumber").path("value")),
            documentDate = date(text(document.path("documentDate").path("value"))),
            invoiceNote = note,
        )

    fun date(text: String?): LocalDate? =
        try {
            text?.let(LocalDate::parse)
        } catch (e: DateTimeParseException) {
            throw IllegalStateException("documentDate is not an ISO date: $text", e)
        }

    fun text(node: JsonNode): String? = if (node.isString) node.asString() else null
}

/** The note an aggregate of [type] gets from the pack [contents]; [fail] makes the blocking exception of a reason. */
private class AggregateNoteRule(
    private val contents: String,
    private val fail: (String, Array<Pair<String, String>>) -> Throwable,
) {
    fun noteOf(type: String): String {
        val entry = literalOf(type)
        if (entry.businessTermId != NOTE_TERM) {
            throw fail(
                PintSgPayloadProjector.AGGREGATE_LITERAL_TERM_UNSUPPORTED,
                arrayOf("businessTermId" to entry.businessTermId),
            )
        }
        if (entry.literal != type) {
            throw fail(PintSgPayloadProjector.AGGREGATE_LITERAL_INVALID, arrayOf("aggregateType" to type))
        }
        return entry.literal
    }

    private fun literalOf(type: String): AggregateLiteral =
        try {
            MdePackAggregateLiterals(contents).literalFor(type)
        } catch (e: AggregateLiteralParseException) {
            throw fail(PintSgPayloadProjector.AGGREGATE_LITERAL_INVALID, arrayOf("detail" to e.message.orEmpty()))
        } ?: throw fail(PintSgPayloadProjector.AGGREGATE_LITERAL_ABSENT, arrayOf("aggregateType" to type))

    private companion object {
        const val NOTE_TERM = "IBT-022"
    }
}

/**
 * Reads the stored lines in document order. No `lines.value` member: none. A value that is no array, an item that is
 * no object or lacks a required member or has it with another JSON type, or a line without a text document currency
 * is reported through [fail]: no default and no skipped line.
 */
private class LineReader(
    private val fail: (List<Pair<String, String>>) -> Throwable,
) {
    fun read(document: JsonNode): List<LineInput> {
        val node = document.path("lines").path("value")
        if (node.isMissingNode || (node.isArray && node.isEmpty)) return emptyList()
        if (!node.isArray) throw fail(listOf("member" to "lines.value"))
        val currency =
            DocumentFields.text(document.path("currency").path("value"))
                ?: throw fail(listOf("member" to "currency.value"))
        return node.mapIndexed { index, item -> line(index, item, currency) }
    }

    /** The stored percentage text of a line; an absent member is null, another JSON type is a failure. */
    private fun optionalRate(
        index: Int,
        item: JsonNode,
    ): String? {
        val rate = item.path("taxRate")
        if (rate.isMissingNode) return null
        return DocumentFields.text(rate) ?: throw fail(listOf("index" to index.toString(), "member" to "taxRate"))
    }

    private fun line(
        index: Int,
        item: JsonNode,
        currency: String,
    ): LineInput {
        fun incomplete(member: String) = fail(listOf("index" to index.toString(), "member" to member))

        fun text(member: String) = DocumentFields.text(item.path(member)) ?: throw incomplete(member)

        fun decimal(member: String) =
            text(member).also { runCatching { BigDecimal(it) }.getOrNull() ?: throw incomplete(member) }

        val number = item.path("lineNumber")
        val quantity = item.path("quantity")

        if (!number.isIntegralNumber || !number.canConvertToInt()) throw incomplete("lineNumber")
        if (!quantity.isNumber) throw incomplete("quantity")
        return LineInput(
            lineNumber = number.intValue(),
            description = text("description"),
            quantity = quantity.decimalValue(),
            unitCode = DocumentFields.text(item.path("unitCode")),
            unitPrice = decimal("unitPrice"),
            lineAmount = decimal("lineAmount"),
            taxCode = text("taxCode"),
            currency = currency,
            taxRate = optionalRate(index, item),
        )
    }
}

/**
 * Reads the stored tax breakdown. No `taxSubtotals.value` member: none (null). With it, anything but a non-empty array
 * of items with text `taxCode`, `taxableAmount` and `taxAmount` (and a text `taxRate` when present), a text
 * `totals.value.totalTax` and `currency.value`, a text `totals.value.sgdTotalTax` for a currency other than `SGD`, and
 * a stored `taxCurrencyCode.value` that, when the member is present, is the text `SGD`, is reported through [fail]:
 * no default and no skipped item. The SGD figure is the stored one, never computed.
 */
private class TaxReader(
    private val fail: (List<Pair<String, String>>) -> Throwable,
) {
    fun read(document: JsonNode): TaxBreakdown? {
        val node = document.path("taxSubtotals").path("value")
        if (node.isMissingNode) return null
        if (!node.isArray || node.isEmpty) throw fail(listOf("member" to "taxSubtotals.value"))
        val totals = document.path("totals").path("value")
        val currency = required(document.path("currency").path("value"), "currency.value")
        checkStoredTaxCurrency(document.path("taxCurrencyCode"))
        val totalTax = required(totals.path("totalTax"), "totals.value.totalTax")
        val sgd =
            if (currency == TAX_CURRENCY) null else required(totals.path("sgdTotalTax"), "totals.value.sgdTotalTax")
        return TaxBreakdown(currency, totalTax, node.mapIndexed(::item), sgd)
    }

    private fun required(
        node: JsonNode,
        member: String,
    ): String = DocumentFields.text(node) ?: throw fail(listOf("member" to member))

    /** An absent member blocks nothing; a present one must hold the text `SGD`. */
    private fun checkStoredTaxCurrency(member: JsonNode) {
        if (member.isMissingNode) return
        if (DocumentFields.text(member.path("value")) != TAX_CURRENCY) {
            throw fail(listOf("member" to "taxCurrencyCode.value"))
        }
    }

    private fun item(
        index: Int,
        item: JsonNode,
    ): TaxSubtotalInput {
        fun text(member: String) =
            DocumentFields.text(item.path(member))
                ?: throw fail(listOf("index" to index.toString(), "member" to member))

        val rate = item.path("taxRate")
        if (!rate.isMissingNode && !rate.isString) {
            throw fail(listOf("index" to index.toString(), "member" to "taxRate"))
        }
        return TaxSubtotalInput(text("taxCode"), text("taxableAmount"), text("taxAmount"), DocumentFields.text(rate))
    }

    private companion object {
        const val TAX_CURRENCY = "SGD"
    }
}
