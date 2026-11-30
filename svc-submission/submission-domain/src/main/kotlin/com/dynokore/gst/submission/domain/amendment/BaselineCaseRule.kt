package com.dynokore.gst.submission.domain.amendment

import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.gst.submission.domain.ordering.isTransmitted
import java.time.Instant

/** The despatch history of one earlier version of a document. */
data class EarlierVersion(
    val version: Int,
    val state: LifecycleState,
    val attemptCount: Int,
    val latestAttemptRequestedAt: Instant?,
)

/** The baseline case of a new version (INV-REQ-577 behaviour 4). */
sealed interface BaselineCase {
    /** Case 1: compare the new version with [baselineVersion]. */
    data class Compare(
        val baselineVersion: Int,
    ) : BaselineCase

    /** Case 2: IRAS may hold an earlier version and there is no safe baseline. */
    data object Unsafe : BaselineCase

    /** Case 3: every earlier version is never despatched or refused. */
    data object FirstSubmission : BaselineCase
}

/** Decides the baseline case from despatch history, not from the current state alone (INV-AC-30714). Pure. */
object BaselineCaseRule {
    fun decide(earlierVersions: List<EarlierVersion>): BaselineCase {
        val held = earlierVersions.filter { isDespatched(it) && !isRefused(it) }
        if (held.isEmpty()) return BaselineCase.FirstSubmission
        val highest = held.maxBy { it.version }
        val safe =
            held.all { it.state == LifecycleState.ACKNOWLEDGED || it.state == LifecycleState.SUPERSEDED } &&
                highest.state == LifecycleState.ACKNOWLEDGED &&
                held.none { it !== highest && mayBeRequestedAfter(it, highest) }
        return if (safe) BaselineCase.Compare(highest.version) else BaselineCase.Unsafe
    }

    private fun isDespatched(version: EarlierVersion): Boolean =
        version.attemptCount >= 1 || isTransmitted(version.state)

    private fun isRefused(version: EarlierVersion): Boolean =
        version.state == LifecycleState.REJECTED && version.attemptCount <= 1

    /** Fails closed: an attempt whose order against the baseline cannot be shown counts as later. */
    private fun mayBeRequestedAfter(
        other: EarlierVersion,
        baseline: EarlierVersion,
    ): Boolean {
        val otherAt = other.latestAttemptRequestedAt
        if (otherAt == null && other.attemptCount < 1) return false
        val baselineAt = baseline.latestAttemptRequestedAt
        return otherAt == null || baselineAt == null || otherAt.isAfter(baselineAt)
    }
}
