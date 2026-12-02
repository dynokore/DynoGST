package com.dynokore.gst.submission.application.filing

import com.dynokore.gst.submission.application.gate.LatestChecks
import com.dynokore.gst.submission.application.readiness.ReleasedOverrideChecks
import com.dynokore.gst.submission.domain.filer.FilerOfRecord
import com.dynokore.gst.submission.domain.filer.FilerOption
import com.dynokore.gst.submission.domain.filer.Party
import com.dynokore.gst.submission.domain.filing.FilingConflict
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.ConsentScopeItem
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant
import java.time.LocalDate

/** The catalogue keys of `confirmFiling`: the person key and the machine key (both exist; no role name here). */
object ConfirmFilingActions {
    const val PERSON = "filing.confirm"
    const val MACHINE = "machine.filing.confirm"
}

/** The call; [filedAt] is a calendar date (the HTTP binding converts the contract instant before the call). */
data class ConfirmFilingRequest(
    val tenant: TenantId,
    val principal: Principal,
    val entityRef: String,
    val periodRef: String,
    val filedAt: LocalDate,
    val acknowledgementRef: String,
    val portalRef: String?,
    val correction: Boolean,
)

sealed interface ConfirmFilingResult {
    data class Recorded(
        val governingFiledAt: LocalDate,
        val conflict: FilingConflict?,
        val confirmedAt: Instant,
    ) : ConfirmFilingResult

    /** [mayPerform] names the filer of record only when the agent consent lacks `FILE_GST_RETURN` (INV-AC-928). */
    data class Forbidden(
        val reason: DecisionReason,
        val mayPerform: Party? = null,
    ) : ConfirmFilingResult

    data object NoDueDate : ConfirmFilingResult

    data class GateRefused(
        val code: String,
    ) : ConfirmFilingResult
}

/** The VP-11 filer option of an entity on a date (INV-REQ-1272); an unreadable option throws (fail closed). */
fun interface FilerOptionsAt {
    fun at(
        tenant: TenantId,
        entityRef: String,
        on: LocalDate,
    ): FilerOption
}

/**
 * Confirms a filing (INV-REQ-917). Order: permission (one decision point, `AuthorityReplica.decide`, for every caller
 * kind), due date, gate, append; a refusal appends nothing. Reads no clock: `confirmedAt` is the `recordedAt` the store
 * stamped on the stored fact equal to the request, so a repeat answers the first call's value. More than one due
 * date is a corrupt-state invariant violation: [AmbiguousDueDateException] propagates out of [handle] after the
 * permission decision and before any gate read or append; only no date is [ConfirmFilingResult.NoDueDate]. The gate
 * mode is read at the filing's own calendar date, its transaction date (INV-REQ-1351).
 */
@Suppress("LongParameterList")
class ConfirmFiling(
    private val replica: AuthorityReplica,
    dueDates: FilingDueDates,
    gateModes: GateModesAt,
    latestChecks: LatestChecks,
    releasedOverrides: ReleasedOverrideChecks,
    facts: FilingFactStore,
    private val filerOptions: FilerOptionsAt,
) {
    private val ports = FilingRecordingPorts(dueDates, gateModes, latestChecks, releasedOverrides, facts)

    fun handle(
        request: ConfirmFilingRequest,
        deadline: Deadline,
    ): ConfirmFilingResult {
        permissionRefusal(request, deadline)?.let { return it }
        val outcome =
            recordFiling(
                ports,
                request.entityRef,
                request.periodRef,
                request.filedAt,
                request.acknowledgementRef,
                request.portalRef,
                request.correction,
                request.principal.id,
            )
        return when (outcome) {
            is FilingRecordingOutcome.Recorded -> {
                ConfirmFilingResult.Recorded(outcome.governingFiledAt, outcome.conflict, outcome.recordedAt)
            }

            FilingRecordingOutcome.NoDueDate -> {
                ConfirmFilingResult.NoDueDate
            }

            is FilingRecordingOutcome.GateRefused -> {
                ConfirmFilingResult.GateRefused(outcome.code)
            }
        }
    }

    /** The permission refusal; null when the caller may confirm. */
    private fun permissionRefusal(
        request: ConfirmFilingRequest,
        deadline: Deadline,
    ): ConfirmFilingResult.Forbidden? {
        val decision =
            replica.decide(
                AuthorizationRequest(
                    request.tenant,
                    request.principal,
                    request.entityRef,
                    actionOf(request.principal),
                    requiredScopeItem = ConsentScopeItem.FILE_GST_RETURN,
                ),
                deadline,
            )
        return if (!decision.allowed || decision.reason == DecisionReason.AUTHORITY_UNAVAILABLE) {
            ConfirmFilingResult.Forbidden(decision.reason, mayPerformOf(request, decision.reason))
        } else {
            null
        }
    }

    /**
     * The filer of record named in the refusal: only when a live agent consent lacks `FILE_GST_RETURN`, the caller
     * lacks the item, so `FilerOfRecord.decide(option, false)`. An unreadable option names nobody (fail closed).
     */
    private fun mayPerformOf(
        request: ConfirmFilingRequest,
        reason: DecisionReason,
    ): Party? =
        if (reason != DecisionReason.CONSENT_SCOPE_MISSING) {
            null
        } else {
            runCatching {
                FilerOfRecord.decide(filerOptions.at(request.tenant, request.entityRef, request.filedAt), false).named
            }.getOrNull()
        }

    private fun actionOf(principal: Principal): String =
        if (principal.kind == PrincipalKind.MACHINE) ConfirmFilingActions.MACHINE else ConfirmFilingActions.PERSON
}
