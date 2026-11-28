package com.dynokore.gst.evidence.adapters.events

import com.dynokore.gst.evidence.application.chain.LocatorRecorder
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionStore
import com.dynokore.gst.evidence.domain.chain.DocumentLocator
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.HandleOutcome
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * The consumer of `gst.canonical.canonical-version-created.v1` (INV-Q-7213 A (1)): stores the locator of the version
 * and drains the records that arrived before it. It runs inside the inbox consumer's transaction, so the locator, the
 * appended records, the inbox row and the offset commit together (INV-REQ-1222). Only when the locator is stored, the
 * mapping table version and the scope rules version that the event states by pack type are recorded in the same
 * transaction (INV-AC-29346).
 *
 * An event with no `entityref` is a poison record (every document belongs to an entity, INV-REQ-644): the inbox
 * consumer refuses such an envelope before the handler runs and dead-letters it at once. A payload that lacks a
 * required field is refused here with [ContractViolation], which goes to the dead letter the same way.
 */
class CanonicalVersionCreatedHandler(
    private val recorder: LocatorRecorder,
    private val versions: ReproductionVersionStore,
    private val clock: Clock,
) : EventHandler {
    private val json = JsonMapper.builder().build()

    override fun handle(event: Envelope): HandleOutcome {
        val data = parse(event.dataJson)
        val locator =
            DocumentLocator(
                docUuid = uuid(data, "docUuid"),
                version = data.required("version").asInt(),
                entityRef = event.entity.value,
                periodRef = text(data, "prescribedPeriodRef"),
                transactionDate = date(data),
                traceReference = text(data, "traceReference"),
                documentNumber =
                    data
                        .path(
                            "canonicalDocument",
                        ).path("documentNumber")
                        .path("value")
                        .takeIf { it.isString }
                        ?.asString(),
                sourceDocumentRef = sourceDocumentRef(data),
            )
        val stored =
            recorder.record(
                event.tenant,
                event.id.value,
                locator,
                counterpartyUen(data),
                categoryCodes(data),
            )
        if (!stored) return HandleOutcome.IGNORED
        recordVersions(event, locator, data)
        return HandleOutcome.APPLIED
    }

    private fun recordVersions(
        event: Envelope,
        locator: DocumentLocator,
        data: JsonNode,
    ) {
        val recordedAt = clock.instant()
        for (kind in STATED_KINDS) {
            val packVersion = packVersion(data, kind) ?: continue
            versions.insert(
                event.tenant,
                event.id.value,
                locator.docUuid,
                locator.version,
                kind,
                packVersion,
                "",
                recordedAt,
            )
        }
    }

    /**
     * The one version that the `appliedPackVersions` items of the pack type [kind] state; the type is `packType`,
     * compared by equality, never `packIdentifier`. Null when there is no such item, when the items do not hold exactly
     * one distinct `version` (an item without one counts as another), or when that value is not a string, is blank,
     * exceeds [MAX_PACK_VERSION] characters or cannot be stored unchanged. A value is never cut.
     */
    private fun packVersion(
        data: JsonNode,
        kind: ReproductionVersionKind,
    ): String? =
        data
            .path("appliedPackVersions")
            .filter { it.path("packType").isString && it.path("packType").asString() == kind.name }
            .map { it.path("version") }
            .distinct()
            .singleOrNull()
            ?.takeIf { it.isString }
            ?.asString()
            ?.takeIf { it.isNotBlank() && it.length <= MAX_PACK_VERSION && isStorable(it) }

    /**
     * The `canonicalDocument.sourceDocumentRef.value` (INV-REQ-646): absent or JSON null is null; a present value that
     * is not a string, is blank or exceeds [MAX_REF] characters is a contract violation (dead letter, nothing stored).
     */
    private fun sourceDocumentRef(data: JsonNode): String? {
        val node = data.path("canonicalDocument").path("sourceDocumentRef").path("value")
        if (node.isMissingNode || node.isNull) return null
        if (!node.isString) throw ContractViolation("sourceDocumentRef is not a string")
        val ref = node.asString()
        if (ref.isBlank() || ref.length > MAX_REF) {
            throw ContractViolation("sourceDocumentRef is blank or longer than $MAX_REF characters")
        }
        return ref
    }

    /** The distinct non-blank string `taxCode` values of the lines, as written, in first-seen order. */
    private fun categoryCodes(data: JsonNode): Set<String> =
        data
            .path("canonicalDocument")
            .path("lines")
            .path("value")
            .filter { it.path("taxCode").isString }
            .map { it.path("taxCode").asString() }
            .filter { it.isNotBlank() }
            .toCollection(LinkedHashSet())

    /** The other party by direction (buyer for SALE, supplier for PURCHASE), only when its scheme is SG_UEN. */
    private fun counterpartyUen(data: JsonNode): String? {
        val party =
            when (data.path("routingFacts").path("direction").asString("")) {
                "SALE" -> "buyer"
                "PURCHASE" -> "supplier"
                else -> null
            }
        val node =
            party?.let {
                data
                    .path("canonicalDocument")
                    .path("parties")
                    .path("value")
                    .path(it)
            }
        return node
            ?.takeIf { it.path("identifierScheme").asString("") == "SG_UEN" }
            ?.path("identifierValue")
            ?.takeIf { it.isString }
            ?.asString()
    }

    private fun parse(text: String): JsonNode =
        try {
            json.readTree(text)
        } catch (e: tools.jackson.core.JacksonException) {
            throw ContractViolation("the payload is not JSON", e)
        }

    private fun JsonNode.required(name: String): JsonNode =
        get(name)?.takeUnless { it.isNull } ?: throw ContractViolation("the payload has no $name")

    private fun text(
        data: JsonNode,
        name: String,
    ): String = data.required(name).asString().also { if (it.isBlank()) throw ContractViolation("$name is blank") }

    private fun uuid(
        data: JsonNode,
        name: String,
    ): UUID =
        runCatching {
            UUID.fromString(text(data, name))
        }.getOrElse { throw ContractViolation("$name is not a UUID", it) }

    private fun date(data: JsonNode): LocalDate =
        runCatching { LocalDate.parse(text(data, "transactionDate")) }
            .getOrElse { throw ContractViolation("transactionDate is not a date", it) }

    private companion object {
        const val MAX_REF = 512
        const val MAX_PACK_VERSION = 64

        /** The kinds this event states; the Schematron version comes from another event. */
        val STATED_KINDS = listOf(ReproductionVersionKind.MAPPING, ReproductionVersionKind.SCOPE)
    }
}

/** PostgreSQL text holds no NUL, and an unpaired surrogate has no UTF-8 form (it would be stored as `?`). */
private fun isStorable(value: String): Boolean = '\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)
