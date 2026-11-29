package com.dynokore.gst.submission.application.completeness

import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant
import java.time.LocalDate

/** One missed window part as stored; [spanKnown] is false for a part of unknown period span. */
data class MissedPart(
    val from: LocalDate,
    val to: LocalDate,
    val missedAt: Instant,
    val spanKnown: Boolean,
)

/**
 * The missed window parts that apply to a period of an entity: the MISSED parts of the period, and each MISSED part of
 * unknown span of the entity that no later reported window part of the same business unit and category supersedes.
 */
fun interface MissedWindowParts {
    fun open(
        tenant: TenantId,
        entityRef: String,
        periodRef: String,
    ): List<MissedPart>
}

/** One missed window listed by a [WindowFinding]. */
data class FindingSpan(
    val from: LocalDate,
    val to: LocalDate,
    val spanKnown: Boolean,
)

/** The open window finding of a period. It is advisory: it changes no readiness verdict (INV-REQ-413). */
data class WindowFinding(
    val code: String,
    val raisedAt: Instant,
    val windows: List<FindingSpan>,
)

/**
 * Reads the open window finding of a period for period readiness (INV-REQ-413, INV-AC-27724): none when no part is
 * missed, otherwise one finding. Its windows are sorted by start then end date and each is listed once (two business
 * units or categories can miss the same dates); it is raised at the earliest missed instant of all the parts.
 */
class ReadWindowFindings(
    private val parts: MissedWindowParts,
) {
    fun execute(
        tenant: TenantId,
        entityRef: String,
        periodRef: String,
    ): WindowFinding? {
        val open = parts.open(tenant, entityRef, periodRef)
        if (open.isEmpty()) return null
        val windows =
            open
                .map { FindingSpan(it.from, it.to, it.spanKnown) }
                .distinct()
                .sortedWith(compareBy<FindingSpan> { it.from }.thenBy { it.to }.thenBy { it.spanKnown })
        return WindowFinding(WINDOW_FINDING_CODE, open.minOf { it.missedAt }, windows)
    }
}
