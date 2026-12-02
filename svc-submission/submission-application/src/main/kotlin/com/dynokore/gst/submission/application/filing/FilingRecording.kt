package com.dynokore.gst.submission.application.filing

import com.dynokore.gst.submission.application.gate.LatestChecks
import com.dynokore.gst.submission.application.readiness.ReleasedOverrideChecks
import com.dynokore.gst.submission.domain.filing.FiledFact
import com.dynokore.gst.submission.domain.filing.FilingConflict
import com.dynokore.gst.submission.domain.filing.GoverningFiling
import com.dynokore.gst.submission.domain.gate.FilingGate
import com.dynokore.gst.submission.domain.gate.Refuse
import java.time.Instant
import java.time.LocalDate

/** The outcome of the steps after the permission decision: due date, gate, append, read-back. */
internal sealed interface FilingRecordingOutcome {
    data class Recorded(
        val governingFiledAt: LocalDate,
        val conflict: FilingConflict?,
        val recordedAt: Instant,
    ) : FilingRecordingOutcome

    data object NoDueDate : FilingRecordingOutcome

    data class GateRefused(
        val code: String,
    ) : FilingRecordingOutcome
}

/** The ports the recording steps read and write; both filing use cases hand the same adapter beans. */
internal class FilingRecordingPorts(
    val dueDates: FilingDueDates,
    val gateModes: GateModesAt,
    val latestChecks: LatestChecks,
    val releasedOverrides: ReleasedOverrideChecks,
    val facts: FilingFactStore,
)

/**
 * The one path every filing fact takes after the permission decision: the due date (none is
 * [FilingRecordingOutcome.NoDueDate]; more than one throws [AmbiguousDueDateException]), the gate at the filing's own
 * calendar date (INV-REQ-1351), then the append and the read-back. A refusal appends nothing.
 */
@Suppress("LongParameterList")
internal fun recordFiling(
    ports: FilingRecordingPorts,
    entityRef: String,
    periodRef: String,
    filedAt: LocalDate,
    acknowledgementRef: String,
    portalRef: String?,
    correction: Boolean,
    recordedBy: String,
): FilingRecordingOutcome {
    if (ports.dueDates.dueDateOf(entityRef, periodRef) == null) return FilingRecordingOutcome.NoDueDate
    val refused = gateRefusal(ports, entityRef, periodRef, filedAt)
    return refused?.let { FilingRecordingOutcome.GateRefused(it) }
        ?: append(
            ports,
            NewFilingFact(entityRef, periodRef, filedAt, acknowledgementRef, portalRef, correction, recordedBy),
        )
}

/** The refusal code of the gate, null when the filing may be recorded. */
private fun gateRefusal(
    ports: FilingRecordingPorts,
    entityRef: String,
    periodRef: String,
    filedAt: LocalDate,
): String? {
    val latest = ports.latestChecks.latest(entityRef, periodRef)
    val released = ports.releasedOverrides.releasedCheckIds(entityRef, periodRef)
    val overridden = latest?.checkId?.takeIf { it in released }
    val gate = FilingGate.decide(ports.gateModes.modeAt(entityRef, filedAt), latest, overridden)
    return (gate as? Refuse)?.code
}

private fun append(
    ports: FilingRecordingPorts,
    fact: NewFilingFact,
): FilingRecordingOutcome.Recorded {
    ports.facts.append(fact)
    val stored = ports.facts.facts(fact.entityRef, fact.periodRef)
    val own =
        stored.firstOrNull {
            it.filedAt == fact.filedAt && it.acknowledgementRef == fact.acknowledgementRef &&
                it.correction == fact.correction
        } ?: error("The appended filing fact is not readable")
    val governing =
        checkNotNull(GoverningFiling.of(stored.map { FiledFact(it.filedAt, it.correction) })) {
            "A period with a stored fact has a governing date"
        }
    return FilingRecordingOutcome.Recorded(governing.governingFiledAt, governing.conflict, own.recordedAt)
}
