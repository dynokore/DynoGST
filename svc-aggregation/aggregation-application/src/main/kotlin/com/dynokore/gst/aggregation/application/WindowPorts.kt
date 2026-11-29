package com.dynokore.gst.aggregation.application

import com.dynokore.gst.aggregation.domain.AggregateType
import com.dynokore.gst.aggregation.domain.AggregationWindow
import com.dynokore.gst.aggregation.domain.Cadence
import com.dynokore.gst.aggregation.domain.PeriodSpan
import com.dynokore.gst.aggregation.domain.WindowPart
import com.dynokore.gst.aggregation.domain.WindowState
import java.time.LocalDate
import java.util.UUID

/** The cadence in force for an entity and category on a business date (INV-REQ-413 item 1, INV-REQ-1316). */
fun interface CadenceSource {
    fun cadence(
        entityRef: String,
        aggregateType: AggregateType,
        businessDate: LocalDate,
    ): Cadence
}

sealed interface PeriodSpans {
    /** The prescribed periods that cover the asked dates (they may leave a gap; the split then fails closed). */
    data class Known(
        val spans: List<PeriodSpan>,
    ) : PeriodSpans

    /** No prescribed period is known for the entity: the window is held, never split on a guess. */
    data object Unknown : PeriodSpans
}

/** The prescribed periods of an entity between two dates, both included. */
fun interface PeriodBoundarySource {
    fun spans(
        entityRef: String,
        from: LocalDate,
        to: LocalDate,
    ): PeriodSpans
}

/** Where an aggregate or a transaction was placed, and the state of that window at placement. */
data class Placement(
    val window: AggregationWindow,
    val state: WindowState,
)

/** An open window of one entity, business unit and category. */
data class OpenWindow(
    val entityRef: String,
    val businessUnitRef: String,
    val aggregateType: AggregateType,
    val window: AggregationWindow,
)

/** Whether a closed part names an aggregate. */
fun interface ClosedPartAggregates {
    /** True when a closed part of the tenant names [aggregateId], as its sales or as its credit-note aggregate. */
    fun isClosedWith(aggregateId: UUID): Boolean
}

interface WindowRepository : ClosedPartAggregates {
    /** Places an aggregate or transaction dated [date] in the window of [cadence] holding it; opens it when absent. */
    fun place(
        entityRef: String,
        businessUnitRef: String,
        aggregateType: AggregateType,
        date: LocalDate,
        cadence: Cadence,
    ): Placement

    /**
     * The open windows whose start is on or before [date]; a window stays listed until its closed parts cover all
     * its days.
     */
    fun openWindowsStartingOnOrBefore(date: LocalDate): List<OpenWindow>

    /** Whether [part] of [window] is already closed; a window stays listed as open until all its parts are. */
    fun isPartClosed(
        window: OpenWindow,
        part: WindowPart,
    ): Boolean

    /** Closes [part] of [window] with the aggregate made from it. Closing a closed part again changes nothing. */
    fun closePart(
        window: OpenWindow,
        part: WindowPart,
        aggregateId: UUID,
    )

    /**
     * Records [part] of [window] as LATE: a transaction dated inside it reached aggregation after it had closed.
     * Returns true only when this call inserted the row; a second call returns false and writes nothing. A part that
     * is not closed is refused with an [IllegalStateException].
     */
    fun recordLate(
        window: OpenWindow,
        part: WindowPart,
    ): Boolean

    /**
     * Whether [part] of [window] holds refunds or returns (transactions of a credit note) that no aggregate holds yet;
     * they form their own aggregate and are never netted with the sales (INV-REQ-438).
     */
    fun hasCreditNotes(
        window: OpenWindow,
        part: WindowPart,
    ): Boolean = false

    /**
     * Hands the credit-note transactions of [part] to the credit-note aggregate [aggregateId], stores its one line
     * per internal tax code and records it on the part row the sales aggregate closed.
     */
    fun closeCreditNotes(
        window: OpenWindow,
        part: WindowPart,
        aggregateId: UUID,
    ) {}

    /**
     * The closed parts that hold transactions dated inside the part with no aggregate (they arrived after the part
     * closed) and can be aggregated now, one entry per part and kind (sales or credit note), each with its
     * [LateTarget] (INV-REQ-439). A part is on the credit-note side while its sales aggregate holds no line, and for
     * good once late sales filled it (the part row stores that). Sales of a part whose sales aggregate holds no line
     * are listed only while that aggregate is not transmitted, not handed on and not superseded; once it holds a line,
     * only once it has `transmitted_at` set. Refunds of a part on the credit-note side are listed once the
     * credit-note aggregate the part names is transmitted, or at once when it names none, whatever the state of the
     * sales aggregate; refunds of any other part only once its sales aggregate has `transmitted_at` set.
     */
    fun closedPartsWithLateTransactions(): List<LatePart> = emptyList()

    /**
     * The number of late supplementary aggregates of [late] (same kind) that already hold transactions; the closing
     * run keys the next one on this number plus one, so a second firing replays and a half-done part is finished.
     */
    fun lateSupplementaryCount(late: LatePart): Int = 0

    /**
     * Hands the unassigned late transactions of [late] (its kind only) to [aggregateId] and stores its lines, in one
     * transaction. A transmitted aggregate, its lines and its transaction rows are never written. For
     * [LateTarget.EmptySales], [aggregateId] is the target's: its row is locked in that transaction and nothing is
     * written unless it still holds no line and is not transmitted, not handed on and not superseded. A fill that
     * hands it a transaction records, in that transaction, that the sales of the part were filled late.
     */
    fun assignLate(
        late: LatePart,
        aggregateId: UUID,
    ) {}
}

/** The one place the late transactions of a [LatePart] go (INV-REQ-439). */
sealed interface LateTarget {
    /** A new supplementary aggregate of the part and kind. */
    data object Supplementary : LateTarget

    /** The never-issued sales aggregate of the part, which holds no line: late sales fill it. */
    data class EmptySales(
        val aggregateId: UUID,
    ) : LateTarget

    /** The first credit-note aggregate of a part that names none: late refunds make it; it is not supplementary. */
    data object FirstCreditNote : LateTarget
}

/** A closed part that holds late transactions of one kind. */
data class LatePart(
    val window: OpenWindow,
    val part: WindowPart,
    /** True for the refunds and returns of the part, which are never netted with its sales (INV-REQ-438). */
    val isCreditNote: Boolean,
    val target: LateTarget,
)

/** One state change of a window part, made by the closing run. */
data class WindowChange(
    val window: OpenWindow,
    val part: WindowPart,
    val state: WindowState,
    val aggregateId: UUID?,
)

/** One call per state change that the closing run makes. */
fun interface WindowChangePublisher {
    fun changed(change: WindowChange)
}

/** A due part of [window] that a closing run could not close; a null [part] means the span of the window is unknown. */
data class MissedPart(
    val window: OpenWindow,
    val part: WindowPart?,
)

/** One call per missed part of a closing run (INV-REQ-413). A missed part is not a [WindowState]. */
fun interface WindowMissedPublisher {
    fun missed(item: MissedPart)
}

/** A dated transaction of the transaction-level feed (INV-REQ-435 item 2: windows hold the transactions by date). */
data class DatedTransaction(
    val transactionRef: String,
    val transactionDate: LocalDate,
    val internalTaxCode: String,
    val amount: String,
    /** The batch that delivered the transaction (FR-4.9); the first sort key of the drill-down. */
    val underlyingRef: String = "",
    /** A refund or return: its aggregate is a credit-note aggregate (INV-REQ-438). */
    val isCreditNote: Boolean = false,
    /** The reference of an expense claimant, never a name (INV-REQ-884). */
    val claimantReference: String? = null,
    /** PCP only: the claimable input tax as the ERP stated it, summed per internal tax code (INV-REQ-441). */
    val claimableInputTax: String? = null,
    /** PCP only: the tax-exclusive amount on which the claimable input tax is claimed, as the ERP stated it. */
    val taxableAmount: String? = null,
)

data class PlacedTransaction(
    val transaction: DatedTransaction,
    val placement: Placement,
)

interface TransactionRepository {
    fun find(
        entityRef: String,
        sourceKey: String,
        sourceRevision: Long,
    ): List<PlacedTransaction>?

    /** The highest sourceRevision stored for the entity and sourceKey within the tenant; null when none is stored. */
    fun highestRevision(
        entityRef: String,
        sourceKey: String,
    ): Long?

    fun store(
        entityRef: String,
        sourceKey: String,
        sourceRevision: Long,
        placed: List<PlacedTransaction>,
    )
}
