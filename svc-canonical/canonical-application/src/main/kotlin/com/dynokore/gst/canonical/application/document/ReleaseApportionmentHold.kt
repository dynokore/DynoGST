package com.dynokore.gst.canonical.application.document

import com.dynokore.platform.tenancykernel.TransactionRunner
import java.util.UUID

/**
 * Releases the documents of one entity held only with PER-012 (no apportionment election) once an election that covers
 * the transaction date of the document is in force (INV-REQ-987, INV-REQ-1284). The election is asked through the port
 * and the attribute the hold asks with, on the stored transaction date, so a document is released exactly when the
 * hold would no longer hold it. A document that carries any other reason as well stays held (a release of one code of
 * several is not defined). Replay-safe: a released document is no longer HELD, so a second run stages nothing. No
 * exception is caught: a failure rolls the whole transaction back.
 */
class ReleaseApportionmentHold(
    private val store: DocumentReleaseStore,
    private val presence: ProfileElectionPresence,
    private val publisher: ReleasedEventPublisher,
    private val transaction: TransactionRunner,
) {
    /**
     * @return one entry per candidate document, in store order: RELEASED, or NOT_HELD when the document is not (any
     *   longer) held with exactly PER-012 or no election covers its transaction date (it is then left untouched).
     */
    fun release(
        tenantId: UUID,
        entityRef: String,
    ): Map<UUID, ReleaseResult> =
        transaction.inTransaction {
            val results = LinkedHashMap<UUID, ReleaseResult>()
            for (docUuid in store.heldWithReasons(entityRef, REASONS)) {
                results[docUuid] = releaseOne(tenantId, entityRef, docUuid)
            }
            results
        }

    private fun releaseOne(
        tenantId: UUID,
        entityRef: String,
        docUuid: UUID,
    ): ReleaseResult {
        val doc = store.lockForRelease(docUuid)
        return when {
            doc == null -> {
                ReleaseResult.NOT_FOUND
            }

            doc.state != DocumentStates.HELD || doc.holdReasons != REASONS || doc.entityRef != entityRef -> {
                ReleaseResult.NOT_HELD
            }

            !presence.isElected(tenantId, entityRef, APPORTIONMENT_MODE, doc.transactionDate) -> {
                ReleaseResult.NOT_HELD
            }

            else -> {
                store.markReleased(docUuid)
                publisher.stage(ReleasedEvent(docUuid, REASONS, doc.entityRef))
                ReleaseResult.RELEASED
            }
        }
    }

    private companion object {
        val REASONS = listOf("PER-012")
        const val APPORTIONMENT_MODE = "apportionmentMode"
    }
}
