package com.dynokore.gst.submission.application.readiness

import java.time.LocalDate

/** The stored first and last day of a period, both included. */
data class PeriodSpan(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
)

/** Port: the stored span of one period; null means the span is not stored. */
fun interface PeriodSpanLookup {
    fun span(
        entityRef: String,
        periodRef: String,
    ): PeriodSpan?
}

/** The `relaxedControls` array of a period: every acknowledgement in force on any day of the stored span. */
class PeriodRelaxedControls(
    private val periods: PeriodSpanLookup,
    private val outcome: RelaxedControlsOutcome,
) {
    fun json(
        entityRef: String,
        periodRef: String,
    ): String {
        val span = periods.span(entityRef, periodRef)
        if (span == null) throw RelaxedControlsUnreadable("the period span is not stored")
        return outcome.json(entityRef, span.periodStart, span.periodEnd)
    }
}
