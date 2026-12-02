package com.dynokore.gst.evidence.application.lookup

import com.dynokore.gst.evidence.application.auditedread.AuditedReads
import com.dynokore.gst.evidence.application.chain.AcknowledgementLocatorStore
import com.dynokore.gst.evidence.application.integrity.IntegrityStatusQuery
import com.dynokore.gst.evidence.application.integrity.IntegrityStatusQueryHandler
import com.dynokore.gst.evidence.domain.auditedread.AuditedCall
import com.dynokore.gst.evidence.domain.integrity.IntegrityState
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant
import java.util.UUID

/** The permission key of `getAcknowledgementChain`; a decision names a permission, never a role (INV-Q-10027). */
const val ENQUIRY_LOOKUP_BY_ACKNOWLEDGEMENT = "enquiry-lookup.by-acknowledgement"

/**
 * The kinds of chain item. The declaration order is the tie-break of [ChainCursor] after the append instant, so
 * a new kind is appended and the order of the earlier kinds is unchanged (INV-REQ-942). SOURCE_DOCUMENT_REFERENCE
 * occurs on the chain of imported evidence only (INV-REQ-954).
 */
enum class ChainItemKind { PAYLOAD, ACKNOWLEDGEMENT, DECISION_TRACE, SOURCE_DOCUMENT_REFERENCE }

/** What the chain of imported evidence lacks; the declaration order is the order of the answer (INV-Q-6887). */
enum class ImportedGap { DECISION_TRACE, PACK_VERSION }

/**
 * One item of the chain. [sequence] is the 1-based rank in the append order of the whole version (never the raw
 * per-table `seq`); [key] is the order key the rank comes from and the page cursor carries. [packVersions] is
 * filled on the DECISION_TRACE item only (the distinct pairs of its decisions, first-seen order) and is empty on
 * the other kinds, which carry none (`EvidenceChainItem.packVersions`).
 */
data class ChainItem(
    val kind: ChainItemKind,
    val recordedAt: Instant,
    val reference: String,
    val sequence: Long,
    val key: ChainCursor,
    val packVersions: List<PackVersionRef> = emptyList(),
)

/** The answer of [ChainRecordReader]: the items of the version, or a stored link whose record is missing. */
sealed interface ChainRecords {
    /**
     * Every item of the version, ordered by [ChainItem.key], with [ChainItem.sequence] the rank in that order;
     * [entityRef] and [periodRef] are the one pair of the version's records.
     */
    data class Complete(
        val items: List<ChainItem>,
        val entityRef: String,
        val periodRef: String,
        /** The recorded MAPPING, SCOPE and SCHEMATRON versions of the version; null when no source row states one. */
        val mappingTableVersion: String?,
        val scopeRulesVersion: String?,
        val schematronVersion: String?,
    ) : ChainRecords

    /** A link has no `applied_record` row, the chain lacks the record it names, or a stored trace is unreadable. */
    data object Incomplete : ChainRecords
}

/** Reads the PAYLOAD, ACKNOWLEDGEMENT and DECISION_TRACE items of one version in a tenant transaction (INV-REQ-726). */
fun interface ChainRecordReader {
    fun read(
        tenant: TenantId,
        ackId: String,
        docUuid: UUID,
        version: Int,
    ): ChainRecords
}

/**
 * The order key of an item: append instant, then kind (the declaration order of [ChainItemKind]), then raw `seq`.
 * A page starts strictly after the key in the cursor; the cursor never holds a rank.
 */
data class ChainCursor(
    val appliedAt: Instant,
    val kind: ChainItemKind,
    val seq: Long,
) : Comparable<ChainCursor> {
    override fun compareTo(other: ChainCursor): Int =
        compareValuesBy(this, other, ChainCursor::appliedAt, ChainCursor::kind, ChainCursor::seq)
}

sealed interface ChainLookupResult {
    data class Found(
        val ackId: String,
        val docUuid: UUID,
        val version: Int,
        val items: List<ChainItem>,
        val nextCursor: ChainCursor?,
        val integrityStatus: IntegrityState,
        /** True only on the chain of evidence imported from a prior solution (INV-REQ-954). */
        val imported: Boolean = false,
        val importedGaps: List<ImportedGap> = emptyList(),
        /** The three recorded versions of the reproduction (INV-REQ-1345); null on the imported chain only. */
        val reproduction: Reproduction? = null,
    ) : ChainLookupResult

    /** The three versions a submission was processed with, each at most 40 code points and taken from a record. */
    data class Reproduction(
        val mappingTableVersion: String,
        val scopeRulesVersion: String,
        val schematronVersion: String,
    )

    /** A recorded version is absent or longer than the contract bound; the chain is refused, never guessed. */
    data object ReproductionUnavailable : ChainLookupResult

    /** An unknown id and the id of another tenant answer the same. */
    data object NotFound : ChainLookupResult

    /** The permission is not held, or the decision is unavailable (fail closed). */
    data object Forbidden : ChainLookupResult

    /** A stored link has no record behind it; never an empty success. */
    data object Incomplete : ChainLookupResult
}

/**
 * Lookup by Acknowledgement ID (INV-REQ-691, INV-AC-20574). Order: decide the permission, then find the locator (one
 * indexed read), then read the records, the last two inside the audited read whose entry carries the acting user id.
 * Only when no locator exists is [priorEvidence] read, inside the same audited read, so an imported record never
 * shadows a chain of the System (INV-REQ-954).
 */
class AcknowledgementChainLookup(
    private val replica: AuthorityReplica,
    private val locators: AcknowledgementLocatorStore,
    private val records: ChainRecordReader,
    private val integrity: IntegrityStatusQueryHandler,
    private val audited: AuditedReads,
    private val priorEvidence: PriorEvidenceChainReader,
) {
    @Suppress("LongParameterList") // the request of the operation: caller, id, page, audit context
    fun lookup(
        tenant: TenantId,
        principal: Principal,
        ackId: String,
        limit: Int,
        cursor: ChainCursor?,
        context: EventContext,
    ): ChainLookupResult {
        require(limit in 1..MAX_LIMIT) { "limit must be between 1 and $MAX_LIMIT" }
        val decision = replica.decideTenant(tenant, principal, ENQUIRY_LOOKUP_BY_ACKNOWLEDGEMENT)
        if (!decision.allowed) return ChainLookupResult.Forbidden
        return audited.perform(AuditedCall.AcknowledgementChain(ackId), principal.id, context) {
            val locator = locators.find(tenant, ackId)
            if (locator == null) {
                importedChain(tenant, ackId, limit, cursor)
            } else {
                when (val read = records.read(tenant, locator.ackId, locator.docUuid, locator.version)) {
                    ChainRecords.Incomplete -> {
                        ChainLookupResult.Incomplete
                    }

                    is ChainRecords.Complete -> {
                        val reproduction = reproduction(read)
                        if (reproduction == null) {
                            ChainLookupResult.ReproductionUnavailable
                        } else {
                            val state = integrityState(tenant, read.entityRef, read.periodRef)
                            page(locator.ackId, locator.docUuid, locator.version, read.items, limit, cursor, state)
                                .copy(reproduction = reproduction)
                        }
                    }
                }
            }
        }
    }

    /**
     * The chain of the one imported record that holds [ackId]: two items, both recorded at the import instant, the
     * only instant the System itself knows.
     */
    private fun importedChain(
        tenant: TenantId,
        ackId: String,
        limit: Int,
        cursor: ChainCursor?,
    ): ChainLookupResult {
        val record = priorEvidence.read(tenant, ackId) ?: return ChainLookupResult.NotFound
        val items =
            listOf(
                ChainItemKind.ACKNOWLEDGEMENT to record.acknowledgementRef,
                ChainItemKind.SOURCE_DOCUMENT_REFERENCE to record.documentNumber,
            ).mapIndexed { index, (kind, reference) ->
                val key = ChainCursor(record.importedAt, kind, 0)
                ChainItem(kind, record.importedAt, reference, index + 1L, key)
            }
        val docUuid = record.priorDocUuid ?: NIL_DOC_UUID
        val state = integrityState(tenant, record.entityRef, record.periodRef)
        return page(ackId, docUuid, IMPORTED_VERSION, items, limit, cursor, state)
            .copy(imported = true, importedGaps = ImportedGap.entries)
    }

    /** The three recorded values, or null when one is absent or over [MAX_VERSION_LENGTH] code points. */
    private fun reproduction(read: ChainRecords.Complete): ChainLookupResult.Reproduction? {
        val values = listOf(read.mappingTableVersion, read.scopeRulesVersion, read.schematronVersion)
        val stated =
            values.filterNotNull().filter {
                it.isNotEmpty() &&
                    it.codePointCount(0, it.length) <= MAX_VERSION_LENGTH
            }
        return if (stated.size == values.size) {
            ChainLookupResult.Reproduction(stated[0], stated[1], stated[2])
        } else {
            null
        }
    }

    private fun integrityState(
        tenant: TenantId,
        entityRef: String,
        periodRef: String,
    ): IntegrityState = integrity.handle(tenant, IntegrityStatusQuery(entityRef, periodRef)).result

    @Suppress("LongParameterList") // one page of one version
    private fun page(
        ackId: String,
        docUuid: UUID,
        version: Int,
        items: List<ChainItem>,
        limit: Int,
        cursor: ChainCursor?,
        integrityStatus: IntegrityState,
    ): ChainLookupResult.Found {
        val ordered = items.sortedBy { it.key }
        val rest = if (cursor == null) ordered else ordered.filter { it.key > cursor }
        val page = rest.take(limit)
        val next = if (rest.size > limit) page.last().key else null
        return ChainLookupResult.Found(ackId, docUuid, version, page, next, integrityStatus)
    }

    companion object {
        /** The contract's `limit` maximum (`getAcknowledgementChain`). */
        const val MAX_LIMIT = 500

        /** The contract bound of each reproduction version (`ChainReproduction`). */
        private const val MAX_VERSION_LENGTH = 40

        private const val IMPORTED_VERSION = 1

        /** The `docUuid` of an imported record whose prior solution gave none. */
        private val NIL_DOC_UUID = UUID(0L, 0L)
    }
}
