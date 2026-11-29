package com.dynokore.gst.aggregation.application

import com.dynokore.gst.aggregation.domain.PeriodSplit
import com.dynokore.gst.aggregation.domain.SplitResult
import com.dynokore.gst.aggregation.domain.WindowPart
import com.dynokore.gst.aggregation.domain.WindowState
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** What one closing run did: the parts it closed, the windows it held and the due parts it could not close. */
data class CloseResult(
    val closed: List<WindowChange>,
    val held: List<OpenWindow>,
    val missed: List<MissedPart> = emptyList(),
)

/**
 * The closing run of a tick (INV-REQ-413 item 3, INV-REQ-435 items 1 and 2). Each open window that starts on or
 * before the tick is split at the prescribed periods; one aggregate is made per part, with the part dates as its
 * period. Only a part whose end is on or before the tick is due (a part ending on the tick is due) and is closed;
 * a part that ends after the tick gets no aggregate, no part row and no event, and stays open for a later tick.
 * The source key `window:<businessUnitRef>:<aggregateType>:<L>:<partStart>:<partEnd>` at revision 1, with L the length
 * of the window (D one day, W seven days, M otherwise), names the whole identity of the part (INV-REQ-434): a second
 * firing of the same tick replays, so nothing is created twice, and a part left open by a failed run is closed and
 * published by the next. An earlier release keyed `window:<entityRef>:<aggregateType>:<partStart>:<partEnd>`; an
 * aggregate it left unfinished under that key is finished under it ([IntakeAggregate.finishingUnder]). The same holds
 * for the prefixes `window-credit`, `window-late` and `window-late-credit`.
 * A window with no known span, or with a date no span covers, is held when its own end is on or before the tick; a
 * window that ends after the tick and has no usable spans is neither closed nor held. [CloseResult.missed] lists each
 * due part that this run could not close, and each window held for want of usable spans with a null part; a later run
 * lists it again while it stays unclosed.
 *
 * A part that holds refunds or returns also gets a separate credit-note aggregate (INV-REQ-438); the sales aggregate
 * carries the sales only, and each aggregate has one line per distinct internal tax code (INV-REQ-437).
 *
 * After the parts, the run places the late transactions of closed parts as each [LatePart.target] says (INV-REQ-439):
 * in a supplementary aggregate, in the sales aggregate of the part that holds no line (no aggregate is made and no
 * number drawn), or in the first credit-note aggregate of the part, made and recorded as at the close of a part.
 *
 * [intake] must be an [IntakeAggregate] built without a window repository: the part is closed here, not placed again.
 */
class CloseWindows(
    private val windows: WindowRepository,
    private val periods: PeriodBoundarySource,
    private val intake: IntakeAggregate,
    private val publisher: WindowChangePublisher,
) {
    fun execute(tick: LocalDate): CloseResult {
        val closed = mutableListOf<WindowChange>()
        val held = mutableListOf<OpenWindow>()
        val missed = mutableListOf<MissedPart>()
        for (open in windows.openWindowsStartingOnOrBefore(tick)) {
            val parts = partsOf(open)
            if (parts == null) {
                if (open.window.end <= tick) {
                    held += open
                    missed += MissedPart(open, null)
                }
                continue
            }
            // a part that an earlier run closed is complete: it makes no intake call
            val unclosed =
                parts.filter { it.end <= tick && !windows.isPartClosed(open, it) && !closePart(open, it, closed) }
            if (unclosed.isNotEmpty()) held += open
            missed += unclosed.map { MissedPart(open, it) }
        }
        lateTransactions()
        return CloseResult(closed, held, missed)
    }

    /** Places the late transactions of each listed closed part in its target (INV-REQ-439). */
    private fun lateTransactions() {
        for (late in windows.closedPartsWithLateTransactions()) {
            when (val target = late.target) {
                LateTarget.Supplementary -> supplementary(late)
                is LateTarget.EmptySales -> windows.assignLate(late, target.aggregateId)
                LateTarget.FirstCreditNote -> firstCreditNote(late)
            }
        }
    }

    /** A credit-note aggregate that cannot be made now changes nothing, so a later run tries again. */
    private fun firstCreditNote(late: LatePart) {
        val credit = creditNote(late.window, late.part)
        if (credit is Credit.Made) windows.closeCreditNotes(late.window, late.part, credit.aggregateId)
    }

    /**
     * One supplementary aggregate per part and kind, sales and credit note apart (INV-REQ-438). The source key ends in
     * k, 1 plus the late supplementaries of the business unit's part that already hold transactions, so a second firing
     * finds no late transaction and creates nothing, and a supplementary made but not yet filled by a failed run is
     * replayed and filled by the next.
     */
    private fun supplementary(late: LatePart) {
        val open = late.window
        val part = late.part
        val k = windows.lateSupplementaryCount(late) + 1
        val command =
            IntakeCommand(
                entityRef = open.entityRef,
                businessUnitRef = open.businessUnitRef,
                aggregateType = open.aggregateType,
                periodStart = part.start,
                periodEnd = part.end,
                sourceKey = "${lateKeyPrefix(late)}$k",
                sourceRevision = 1,
                isCreditNote = late.isCreditNote,
                isSupplementary = true,
            )
        when (
            val outcome =
                intake.execute(
                    intake.finishingUnder(command, "${earlierLateKeyPrefix(late)}$k", windows),
                )
        ) {
            is IntakeOutcome.Created -> windows.assignLate(late, outcome.aggregate.aggregateId)
            is IntakeOutcome.Replayed -> windows.assignLate(late, outcome.aggregate.aggregateId)
            else -> Unit
        }
    }

    /**
     * The sales aggregate and, when the part holds refunds or returns, the credit-note aggregate of [part]; the part
     * is closed (its change appended to [closed]) once both exist. False when one cannot be made now. Called only for a
     * part that was not closed.
     */
    private fun closePart(
        open: OpenWindow,
        part: WindowPart,
        closed: MutableList<WindowChange>,
    ): Boolean {
        val command =
            IntakeCommand(
                entityRef = open.entityRef,
                businessUnitRef = open.businessUnitRef,
                aggregateType = open.aggregateType,
                periodStart = part.start,
                periodEnd = part.end,
                sourceKey = partKey(SALES, open, part),
                sourceRevision = 1,
            )
        val aggregate =
            when (
                val outcome =
                    intake.execute(
                        intake.finishingUnder(command, earlierPartKey(SALES, open, part), windows),
                    )
            ) {
                is IntakeOutcome.Created -> outcome.aggregate

                // made by an earlier run that may have failed before closing or publishing: finish it below
                is IntakeOutcome.Replayed -> outcome.aggregate

                else -> null
            }
        val credit = if (aggregate == null) null else creditNote(open, part)
        if (aggregate == null || credit == Credit.Refused) return false
        if (!windows.isPartClosed(open, part)) {
            closed += close(open, part, aggregate.aggregateId)
            if (credit is Credit.Made) windows.closeCreditNotes(open, part, credit.aggregateId)
        }
        return true
    }

    private sealed interface Credit {
        data object None : Credit

        /** The credit-note aggregate cannot be made now (for example no usable short code): the part stays open. */
        data object Refused : Credit

        data class Made(
            val aggregateId: UUID,
        ) : Credit
    }

    /**
     * The credit-note aggregate of [part] (INV-REQ-438): made only when the part holds refunds or returns, under its
     * own source key, so it never shares an aggregate, a number or a line with the sales of the part.
     */
    private fun creditNote(
        open: OpenWindow,
        part: WindowPart,
    ): Credit {
        if (!windows.hasCreditNotes(open, part)) return Credit.None
        val command =
            IntakeCommand(
                entityRef = open.entityRef,
                businessUnitRef = open.businessUnitRef,
                aggregateType = open.aggregateType,
                periodStart = part.start,
                periodEnd = part.end,
                sourceKey = partKey(CREDIT, open, part),
                sourceRevision = 1,
                isCreditNote = true,
            )
        val earlierKey = earlierPartKey(CREDIT, open, part)
        return when (val outcome = intake.execute(intake.finishingUnder(command, earlierKey, windows))) {
            is IntakeOutcome.Created -> Credit.Made(outcome.aggregate.aggregateId)
            is IntakeOutcome.Replayed -> Credit.Made(outcome.aggregate.aggregateId)
            else -> Credit.Refused
        }
    }

    private fun close(
        open: OpenWindow,
        part: WindowPart,
        aggregateId: UUID,
    ): WindowChange {
        // publish first: a failure between the two leaves the part open, so the next run publishes again
        // (at-least-once) rather than never; consumers deduplicate on the aggregate id
        val change = WindowChange(open, part, WindowState.CLOSED, aggregateId)
        publisher.changed(change)
        windows.closePart(open, part, aggregateId)
        return change
    }

    private fun partsOf(open: OpenWindow) =
        when (val known = periods.spans(open.entityRef, open.window.start, open.window.end)) {
            PeriodSpans.Unknown -> {
                null
            }

            is PeriodSpans.Known -> {
                when (val split = PeriodSplit.split(open.window, known.spans)) {
                    is SplitResult.Split -> split.parts
                    is SplitResult.Uncovered -> null
                }
            }
        }
}

private const val SALES = "window"
private const val CREDIT = "window-credit"
private const val DAYS_OF_A_WEEK = 7L

/** The start of every key of the late supplementaries of [late] (its kind); the number k follows it. */
fun lateKeyPrefix(late: LatePart): String = partKey(latePrefix(late), late.window, late.part) + ":"

/** [lateKeyPrefix] as an earlier release built it: without a business unit, so it is shared between units. */
fun earlierLateKeyPrefix(late: LatePart): String = earlierPartKey(latePrefix(late), late.window, late.part) + ":"

private fun latePrefix(late: LatePart) = if (late.isCreditNote) "window-late-credit" else "window-late"

private fun partKey(
    prefix: String,
    open: OpenWindow,
    part: WindowPart,
) = "$prefix:${open.businessUnitRef}:${open.aggregateType}:${lengthCode(open)}:${part.start}:${part.end}"

private fun earlierPartKey(
    prefix: String,
    open: OpenWindow,
    part: WindowPart,
) = "$prefix:${open.entityRef}:${open.aggregateType}:${part.start}:${part.end}"

/** Tells a one-day part of a longer window from the daily window of the same date. */
private fun lengthCode(open: OpenWindow) =
    when (ChronoUnit.DAYS.between(open.window.start, open.window.end) + 1) {
        1L -> "D"
        DAYS_OF_A_WEEK -> "W"
        else -> "M"
    }
