package com.dynokore.gst.submission.application.filing

import com.dynokore.gst.submission.application.gate.LatestChecks
import com.dynokore.gst.submission.application.readiness.ReleasedOverrideChecks
import com.dynokore.gst.submission.domain.filer.FilerOfRecord
import com.dynokore.gst.submission.domain.filer.Party
import com.dynokore.gst.submission.domain.filing.FilingConflict
import com.dynokore.platform.configresolver.ScopeLevel
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.ConsentKey
import com.dynokore.platform.serviceruntime.replica.ConsentScopeItem
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** The catalogue key of recording a filing through the signed link (INV-REQ-915); no role name appears here. */
object RecordFilingBySignedLinkActions {
    const val KEY = "filing.confirm-by-signed-link"

    /** The id prefix of a link principal (access-svc, INV-T-9364). */
    const val LINK_PREFIX = "link:"
}

/** The call; there is no correction input: a link recipient never corrects a filing. */
data class RecordFilingBySignedLinkRequest(
    val tenant: TenantId,
    val principal: Principal,
    val entityRef: String,
    val periodRef: String,
    val filedAt: LocalDate,
    val acknowledgementRef: String,
    val portalRef: String?,
)

sealed interface RecordFilingBySignedLinkResult {
    data class Recorded(
        val governingFiledAt: LocalDate,
        val conflict: FilingConflict?,
        val recordedAt: Instant,
    ) : RecordFilingBySignedLinkResult

    /** Not a link principal, the key is not allowed, the authority is unavailable, or the client is not the filer. */
    data class Forbidden(
        val reason: DecisionReason?,
    ) : RecordFilingBySignedLinkResult

    data object NoDueDate : RecordFilingBySignedLinkResult

    data class GateRefused(
        val code: String,
    ) : RecordFilingBySignedLinkResult
}

/**
 * Records a filing through the signed-link page (INV-REQ-915, INV-AC-30596). Order, each refusal appending nothing:
 * (a) a HUMAN principal whose id begins with `link:`; (b) one `AuthorityReplica.decide` for the key
 * `filing.confirm-by-signed-link` at CLIENT_ENTITY for the requested entity (OWASP ASVS V4.1, deny by default);
 * (c) the filer of record: the VP-11 option at `filedAt` must name the client or let either party record, with the
 * agent holding `FILE_GST_RETURN` only when the consent of the entity is live now and lists it; a replica beyond its
 * lag bound or an unreadable option refuses (fail closed); (d) the due date and (e) the gate, the same code as
 * `confirmFiling`; then the append with correction false and the principal id as `recordedBy`.
 */
@Suppress("LongParameterList")
class RecordFilingBySignedLink(
    private val replica: AuthorityReplica,
    dueDates: FilingDueDates,
    gateModes: GateModesAt,
    latestChecks: LatestChecks,
    releasedOverrides: ReleasedOverrideChecks,
    facts: FilingFactStore,
    private val filerOptions: FilerOptionsAt,
    private val clock: Clock,
) {
    private val ports = FilingRecordingPorts(dueDates, gateModes, latestChecks, releasedOverrides, facts)

    fun handle(
        request: RecordFilingBySignedLinkRequest,
        deadline: Deadline,
    ): RecordFilingBySignedLinkResult {
        refusal(request, deadline)?.let { return it }
        val outcome =
            recordFiling(
                ports,
                request.entityRef,
                request.periodRef,
                request.filedAt,
                request.acknowledgementRef,
                request.portalRef,
                correction = false,
                recordedBy = request.principal.id,
            )
        return when (outcome) {
            is FilingRecordingOutcome.Recorded -> {
                RecordFilingBySignedLinkResult.Recorded(outcome.governingFiledAt, outcome.conflict, outcome.recordedAt)
            }

            FilingRecordingOutcome.NoDueDate -> {
                RecordFilingBySignedLinkResult.NoDueDate
            }

            is FilingRecordingOutcome.GateRefused -> {
                RecordFilingBySignedLinkResult.GateRefused(outcome.code)
            }
        }
    }

    /** The first refusal in the order (a) link principal, (b) permission, (c) filer of record; null when none. */
    private fun refusal(
        request: RecordFilingBySignedLinkRequest,
        deadline: Deadline,
    ): RecordFilingBySignedLinkResult.Forbidden? =
        if (!isLinkPrincipal(request.principal)) {
            RecordFilingBySignedLinkResult.Forbidden(null)
        } else {
            val decision = decide(request, deadline)
            if (!decision.allowed || decision.reason == DecisionReason.AUTHORITY_UNAVAILABLE) {
                RecordFilingBySignedLinkResult.Forbidden(decision.reason)
            } else if (!clientMayRecord(request)) {
                RecordFilingBySignedLinkResult.Forbidden(null)
            } else {
                null
            }
        }

    private fun isLinkPrincipal(principal: Principal): Boolean =
        principal.kind == PrincipalKind.HUMAN && principal.id.startsWith(RecordFilingBySignedLinkActions.LINK_PREFIX)

    private fun decide(
        request: RecordFilingBySignedLinkRequest,
        deadline: Deadline,
    ) = replica.decide(
        AuthorizationRequest(
            request.tenant,
            request.principal,
            request.entityRef,
            RecordFilingBySignedLinkActions.KEY,
            level = ScopeLevel.CLIENT_ENTITY,
        ),
        deadline,
    )

    /**
     * True when the filer of record is the client or either party may record. The consent is read only inside the
     * lag bound; beyond it, or with an unreadable option, the answer is false (fail closed).
     */
    private fun clientMayRecord(request: RecordFilingBySignedLinkRequest): Boolean {
        val option =
            runCatching { filerOptions.at(request.tenant, request.entityRef, request.filedAt) }.getOrNull()
        return if (option == null || !replica.tracker.lag().isWithin(replica.lagBound)) {
            false
        } else {
            val consent = replica.consents.peek(ConsentKey(request.tenant, request.entityRef))
            val agentHolds =
                consent != null && consent.isLiveAt(clock.instant()) &&
                    consent.lists(ConsentScopeItem.FILE_GST_RETURN)
            val decision = FilerOfRecord.decide(option, agentHolds)
            decision.named == Party.CLIENT || decision.eitherMayRecord
        }
    }
}
