package com.dynokore.gst.submission.application.compliance

import com.dynokore.platform.serviceruntime.replica.AuthorityDecision
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant

/** The scoped permission key of the exception-ageing read (INV-REQ-980, INV-AC-29115). */
object ExceptionAgeingActions {
    const val VIEW = "exception-ageing.view"
}

/** The count of one age band of a bucket; [label] names the band. The read port supplies both. */
data class AgeBand(
    val label: String,
    val count: Int,
)

/** What the read port knows of the exceptions of one error code of one entity and period. */
data class OpenExceptionGroup(
    val code: String,
    val entityRef: String,
    val periodRef: String,
    val openCount: Int,
    val oldestRaisedAt: Instant,
    val ageBuckets: List<AgeBand>,
)

/** One cursor page of the read port (API-18): a null [nextCursor] is the last page; there is no total count. */
data class OpenExceptionPage(
    val groups: List<OpenExceptionGroup>,
    val nextCursor: String?,
)

/** The equality filters, combined with AND (a null filter is not applied), and the cursor page asked for. */
data class ExceptionAgeingCriteria(
    val entityRef: String?,
    val periodRef: String?,
    val cursor: String?,
    val limit: Int,
)

/** Reads one page of the exception groups of one tenant; [ExceptionAgeingCriteria.cursor] is opaque to the caller. */
fun interface ExceptionAgeingSource {
    fun page(
        tenant: TenantId,
        criteria: ExceptionAgeingCriteria,
    ): OpenExceptionPage
}

/** The catalogue owner of an error code; this module holds no catalogue, so the adapter supplies the lookup. */
fun interface ErrorCodeOwners {
    fun ownerOf(code: String): String
}

/** The call: [principal] comes from the call context. */
data class ExceptionAgeingRequest(
    val tenant: TenantId,
    val principal: Principal,
    val criteria: ExceptionAgeingCriteria,
)

/** One ageing bucket by error code and catalogue owner (INV-REQ-980). */
data class ExceptionAgeingBucket(
    val code: String,
    val owner: String,
    val entityRef: String,
    val periodRef: String,
    val openCount: Int,
    val oldestRaisedAt: Instant,
    val ageBuckets: List<AgeBand>,
)

sealed interface ExceptionAgeingResult {
    data class Allowed(
        val buckets: List<ExceptionAgeingBucket>,
        val nextCursor: String?,
    ) : ExceptionAgeingResult

    data class Forbidden(
        val reason: DecisionReason,
    ) : ExceptionAgeingResult
}

/**
 * Reads the exception ageing behind [ExceptionAgeingActions.VIEW] (INV-REQ-980, INV-AC-29115). The permission is
 * decided by the replica alone, before any read; no role name is read.
 */
class ExceptionAgeingQuery(
    private val replica: AuthorityReplica,
    private val source: ExceptionAgeingSource,
    private val owners: ErrorCodeOwners,
) {
    fun handle(
        query: ExceptionAgeingRequest,
        deadline: Deadline,
    ): ExceptionAgeingResult {
        val decision = decide(query, deadline)
        if (!decision.allowed || decision.reason == DecisionReason.AUTHORITY_UNAVAILABLE) {
            return ExceptionAgeingResult.Forbidden(decision.reason)
        }
        val page = source.page(query.tenant, query.criteria)
        return ExceptionAgeingResult.Allowed(page.groups.map(::bucket), page.nextCursor)
    }

    private fun bucket(group: OpenExceptionGroup) =
        ExceptionAgeingBucket(
            code = group.code,
            owner = owners.ownerOf(group.code),
            entityRef = group.entityRef,
            periodRef = group.periodRef,
            openCount = group.openCount,
            oldestRaisedAt = group.oldestRaisedAt,
            ageBuckets = group.ageBuckets,
        )

    /** A named entity is decided on its grants; without one the read is tenant-wide (INV-Q-11688 A). */
    private fun decide(
        query: ExceptionAgeingRequest,
        deadline: Deadline,
    ): AuthorityDecision =
        query.criteria.entityRef
            ?.let {
                replica.decide(
                    AuthorizationRequest(query.tenant, query.principal, it, ExceptionAgeingActions.VIEW),
                    deadline,
                )
            }
            ?: replica.decideTenant(query.tenant, query.principal, ExceptionAgeingActions.VIEW)
}
