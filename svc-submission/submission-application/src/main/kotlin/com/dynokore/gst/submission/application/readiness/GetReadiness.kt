package com.dynokore.gst.submission.application.readiness

import com.dynokore.gst.submission.application.completeness.ReadWindowFindings
import com.dynokore.gst.submission.application.completeness.WindowFinding
import com.dynokore.gst.submission.application.drain.DrainRequest
import com.dynokore.gst.submission.application.drain.ResidualTiers
import com.dynokore.gst.submission.application.drain.TierBlocked
import com.dynokore.gst.submission.application.filing.FilingFactStore
import com.dynokore.gst.submission.domain.readiness.PeriodVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import java.time.Instant

/** The catalogue key of a HUMAN or CONSENT_AGENT principal that views period readiness (INV-Q-10027). */
const val READINESS_VIEW_PERSON = "period-readiness.view"

/** The permission key the contract names for a MACHINE caller of `getReadiness`. */
const val READINESS_VIEW_MACHINE = "machine.readiness.view"

/** What period readiness shows. [windowFinding] is advisory: [ready] and [tiers] never read it (INV-REQ-413). */
data class ReadinessView(
    val entityRef: String,
    val periodRef: String,
    val ready: Boolean,
    val tiers: List<TierBlocked>,
    val computedAt: Instant,
    val checkId: String,
    val outcomeValues: String?,
    val filingDateRecorded: Boolean,
    val windowFinding: WindowFinding?,
)

sealed interface ReadinessViewResult {
    data class Viewed(
        val view: ReadinessView,
    ) : ReadinessViewResult

    data object Forbidden : ReadinessViewResult

    data object Unavailable : ReadinessViewResult
}

/**
 * The read behind the contract operation `getReadiness` (INV-AC-27750). Order, fail closed: the permission decision
 * before anything is read or appended; then one readiness check in its own tenant transaction, run for the acting user
 * id (INV-Q-10647); then the residual tiers, which open their own reads as in the drain; then the filing facts and the
 * window finding in one tenant transaction.
 */
@Suppress("LongParameterList") // one port or collaborator per fact of the view
class GetReadiness(
    private val replica: AuthorityReplica,
    private val run: RunReadiness,
    private val tiers: ResidualTiers,
    private val windows: ReadWindowFindings,
    private val facts: FilingFactStore,
    private val transactions: TransactionRunner,
    private val tenants: TenantContext,
) {
    fun execute(
        principal: Principal,
        entityRef: String,
        periodRef: String,
        deadline: Deadline,
    ): ReadinessViewResult =
        if (!mayView(principal, entityRef, deadline)) {
            ReadinessViewResult.Forbidden
        } else {
            view(principal, entityRef, periodRef)
        }

    private fun mayView(
        principal: Principal,
        entityRef: String,
        deadline: Deadline,
    ): Boolean {
        val key = if (principal.kind == PrincipalKind.MACHINE) READINESS_VIEW_MACHINE else READINESS_VIEW_PERSON
        val decision =
            replica.decide(AuthorizationRequest(tenants.current(), principal, entityRef, key), deadline)
        return decision.allowed &&
            (decision.source == DecisionSource.LOCAL || decision.source == DecisionSource.FALLBACK)
    }

    @Suppress("ReturnCount")
    private fun view(
        principal: Principal,
        entityRef: String,
        periodRef: String,
    ): ReadinessViewResult {
        val determined = determine(entityRef, periodRef, principal.id) ?: return ReadinessViewResult.Unavailable
        val residual =
            tiers.items(DrainRequest(tenants.current(), principal, entityRef, periodRef))
                ?: return ReadinessViewResult.Unavailable
        val check = determined.check
        return transactions.inTransaction {
            ReadinessViewResult.Viewed(
                ReadinessView(
                    entityRef = entityRef,
                    periodRef = periodRef,
                    ready = determined.verdict == PeriodVerdict.Ready,
                    tiers = tiers.remaining(residual),
                    computedAt = check.checkedAt,
                    checkId = check.checkId,
                    outcomeValues = check.outcomeValues,
                    filingDateRecorded = facts.facts(entityRef, periodRef).isNotEmpty(),
                    windowFinding = windows.execute(tenants.current(), entityRef, periodRef),
                ),
            )
        }
    }

    /** Null when no check could be made: the run failed or its data is unavailable. */
    private fun determine(
        entityRef: String,
        periodRef: String,
        approver: String,
    ): ReadinessRunResult.Determined? =
        try {
            transactions.inTransaction { run.run(entityRef, periodRef, approver) }
                as? ReadinessRunResult.Determined
        } catch (_: RuntimeException) {
            null
        }
}
