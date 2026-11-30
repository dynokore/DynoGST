package com.dynokore.gst.canonical.application.document

import java.time.LocalDate
import java.util.UUID

/** The `cause` of a PeriodReassigned raised by a new document version; the schema leaves the member a free string. */
const val PERIOD_REASSIGNED_BY_DOCUMENT_VERSION = "DOCUMENT_VERSION"

/** The stored period columns of one `canonical.document` row, each null when the row does not hold it. */
data class DocumentRowPeriod(
    val prescribedPeriodRef: String?,
    val prescribedPeriodId: UUID?,
)

/** The period a new version of a document carries. [transactionDate] is the transaction date of that version. */
data class DocumentPeriodAssignment(
    val docUuid: UUID,
    val entityRef: String,
    val prescribedPeriodRef: String,
    val prescribedPeriodId: UUID?,
    val transactionDate: LocalDate,
)

/** The facts of one PeriodReassigned event; the adapter builds the payload and the `docsequence`. */
data class PeriodReassignedEvent(
    val docUuid: UUID,
    val entityRef: String,
    val oldPrescribedPeriodRef: String,
    val newPrescribedPeriodRef: String,
    val cause: String,
    val transactionDate: LocalDate,
)

/** Port of the period columns of the `canonical.document` table. Called inside the caller's transaction. */
interface DocumentPeriodRows {
    /** Reads the period columns under a row lock; null when the bound tenant sees no such document. */
    fun lockPeriod(docUuid: UUID): DocumentRowPeriod?

    /** Stores both period columns of that one document; a null [prescribedPeriodId] clears the id. */
    fun movePeriod(
        docUuid: UUID,
        prescribedPeriodRef: String,
        prescribedPeriodId: UUID?,
    )
}

/** Port that stages the PeriodReassigned event in the caller's transaction (transactional outbox). */
interface PeriodReassignedPublisher {
    fun stage(event: PeriodReassignedEvent)
}

/**
 * Records the period of a new document version on the document row (INV-REQ-582 behaviour 2). It opens no
 * transaction: the row lock, the update and the staged event belong to the caller's. PeriodReassigned is staged only
 * when a stored period reference is replaced by a different one. The comparison uses the reference, never the id.
 */
class DocumentPeriodReassignment(
    private val rows: DocumentPeriodRows,
    private val events: PeriodReassignedPublisher,
) {
    fun record(assignment: DocumentPeriodAssignment) {
        require(assignment.prescribedPeriodRef.isNotBlank()) { "prescribedPeriodRef must not be blank" }
        val docUuid = assignment.docUuid
        val stored = checkNotNull(rows.lockPeriod(docUuid)) { "document $docUuid is not visible" }
        val oldRef = stored.prescribedPeriodRef
        // a stored id without a reference: the earlier period is unknown, so nothing is written
        check(oldRef != null || stored.prescribedPeriodId == null) {
            "document $docUuid has a prescribed_period_id and no prescribed_period_ref"
        }
        if (oldRef == assignment.prescribedPeriodRef) {
            val givenId = assignment.prescribedPeriodId
            if (givenId != null && givenId != stored.prescribedPeriodId) {
                rows.movePeriod(docUuid, assignment.prescribedPeriodRef, givenId)
            }
            return
        }
        rows.movePeriod(docUuid, assignment.prescribedPeriodRef, assignment.prescribedPeriodId)
        // a first assignment is not a reassignment
        if (oldRef != null) events.stage(eventOf(assignment, oldRef))
    }

    private fun eventOf(
        assignment: DocumentPeriodAssignment,
        oldRef: String,
    ) = PeriodReassignedEvent(
        docUuid = assignment.docUuid,
        entityRef = assignment.entityRef,
        oldPrescribedPeriodRef = oldRef,
        newPrescribedPeriodRef = assignment.prescribedPeriodRef,
        cause = PERIOD_REASSIGNED_BY_DOCUMENT_VERSION,
        transactionDate = assignment.transactionDate,
    )
}
