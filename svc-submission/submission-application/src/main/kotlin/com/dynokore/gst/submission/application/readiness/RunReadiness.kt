package com.dynokore.gst.submission.application.readiness

import com.dynokore.gst.submission.domain.gate.CheckVerdict
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.gst.submission.domain.readiness.CompletenessGate
import com.dynokore.gst.submission.domain.readiness.CompletenessState
import com.dynokore.gst.submission.domain.readiness.PeriodVerdict
import com.dynokore.gst.submission.domain.readiness.ReadinessCounter
import com.dynokore.gst.submission.domain.readiness.ReadinessEntry
import com.dynokore.gst.submission.domain.readiness.ReadinessResult
import java.time.Clock
import java.time.LocalDate
import java.util.Locale

/** The register entries of a period; null means the register data for the period cannot be read. */
fun interface ReadinessEntrySource {
    fun entries(
        entityRef: String,
        periodRef: String,
    ): List<ReadinessEntry>?
}

/** The obligation start date and the completeness state of a period. */
data class ReadinessInputs(
    val obligationStartDate: LocalDate?,
    val completeness: CompletenessState,
)

fun interface ReadinessInputSource {
    fun inputs(
        entityRef: String,
        periodRef: String,
    ): ReadinessInputs
}

sealed interface ReadinessRunResult {
    data class Determined(
        val verdict: PeriodVerdict,
        val result: ReadinessResult,
        val check: StoredReadinessCheck,
        /** Unreviewed activations of the tenant up to the period end: a fact, never read by the verdict. */
        val unreviewedActivations: List<UnreviewedActivation> = emptyList(),
    ) : ReadinessRunResult

    /** The data is unavailable: no verdict is shown and no check is stored (INV-REQ-974). */
    data object Undetermined : ReadinessRunResult
}

/**
 * Runs the period readiness check (INV-REQ-71): the counter verdict combined with the completeness gate, one stored
 * check per determined run, none when the data is unavailable. Appends in the caller's open tenant transaction.
 */
@Suppress("LongParameterList") // the ports of one use case: three sources, the recorder, the clock, two signal ports
class RunReadiness(
    private val entries: ReadinessEntrySource,
    private val inputs: ReadinessInputSource,
    private val recorder: ReadinessCheckRecorder,
    private val clock: Clock,
    private val unreviewed: UnreviewedActivationLookup? = null,
    private val memory: ReadinessSignalMemory,
    private val signals: ReadinessSignals,
    private val relaxedControls: PeriodRelaxedControls? = null,
) {
    fun run(
        entityRef: String,
        periodRef: String,
        approver: String,
    ): ReadinessRunResult {
        require(entityRef.isNotBlank()) { "entityRef must not be blank" }
        require(periodRef.isNotBlank()) { "periodRef must not be blank" }
        require(approver.isNotBlank()) { "approver must not be blank" }

        val register = entries.entries(entityRef, periodRef)
        val input = inputs.inputs(entityRef, periodRef)
        val counted =
            if (register == null) {
                ReadinessResult.UnableToDetermine
            } else {
                ReadinessCounter.evaluate(register, input.obligationStartDate, dataAvailable = true)
            }
        val verdict = CompletenessGate.decide(counted, input.completeness)
        val checkVerdict =
            when (verdict) {
                PeriodVerdict.Ready -> CheckVerdict.READY
                is PeriodVerdict.NotReady -> CheckVerdict.NOT_READY
                PeriodVerdict.UnableToDetermine -> null
            }
        if (checkVerdict == null || register == null) return ReadinessRunResult.Undetermined
        val outcomeValues = outcomeValues(entityRef, periodRef, counted)
        val check = recorder.append(entityRef, periodRef, checkVerdict, clock.instant(), approver, outcomeValues)
        stageWhenChanged(entityRef, periodRef, check, checkVerdict, counted, register, input.obligationStartDate)
        return ReadinessRunResult.Determined(
            verdict,
            counted,
            check,
            unreviewed?.forPeriod(entityRef, periodRef).orEmpty(),
        )
    }

    /**
     * Records the snapshot of a determined run and stages one `ReadinessChanged` when the verdict or the counts differ
     * from the last signalled ones (INV-REQ-570), in the caller's open tenant transaction.
     */
    @Suppress("LongParameterList")
    private fun stageWhenChanged(
        entityRef: String,
        periodRef: String,
        check: StoredReadinessCheck,
        checkVerdict: CheckVerdict,
        counted: ReadinessResult,
        register: List<ReadinessEntry>,
        obligationStartDate: LocalDate?,
    ) {
        val counts =
            when (counted) {
                is ReadinessResult.Ready -> counted.counts
                is ReadinessResult.Blocked -> counted.counts
                ReadinessResult.UnableToDetermine -> error("a determined run has counts")
            }
        val snapshot =
            ReadinessSnapshot(
                checkVerdict,
                counts.unsubmitted,
                ReadinessCounter.countsByState(register, obligationStartDate),
            )
        if (memory.record(entityRef, periodRef, snapshot)) {
            signals.stage(ReadinessChangedFacts(entityRef, periodRef, snapshot, check.checkId))
        }
    }

    /**
     * The outcome values: `heldDocUuids` only when a residual is HELD (INV-REQ-72), then `relaxedControls` only when
     * the period source is wired (INV-REQ-1244); null when neither member exists. A failed read propagates.
     */
    private fun outcomeValues(
        entityRef: String,
        periodRef: String,
        counted: ReadinessResult,
    ): String? {
        val held = heldMember(counted)
        val relaxed = relaxedControls?.json(entityRef, periodRef)?.let { """"$RELAXED_KEY":$it""" }
        val members = listOfNotNull(held, relaxed)
        return if (members.isEmpty()) null else members.joinToString(",", "{", "}")
    }

    /** `"heldDocUuids":[...]` of the HELD residuals in residual order, or null when none is HELD. */
    private fun heldMember(counted: ReadinessResult): String? {
        val residual =
            when (counted) {
                is ReadinessResult.Ready -> counted.residual
                is ReadinessResult.Blocked -> counted.residual
                else -> emptyList()
            }
        val held = residual.filter { it.state == LifecycleState.HELD }.map { it.docUuid }
        return if (held.isEmpty()) null else """"$HELD_KEY":[${held.joinToString(",") { quoted(it) }}]"""
    }

    private fun quoted(text: String): String {
        val out = StringBuilder("\"")
        for (c in text) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c < ' ' -> out.append("\\u%04x".format(Locale.ROOT, c.code))
                else -> out.append(c)
            }
        }
        return out.append('"').toString()
    }

    private companion object {
        const val HELD_KEY = "heldDocUuids"
        const val RELAXED_KEY = "relaxedControls"
    }
}
