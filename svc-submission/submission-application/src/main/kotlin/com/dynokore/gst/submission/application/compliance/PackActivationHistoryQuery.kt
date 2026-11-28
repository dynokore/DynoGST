package com.dynokore.gst.submission.application.compliance

import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId

/** The scoped permission key of the pack-activation-history read (INV-REQ-980, INV-AC-29115). */
object PackActivationHistoryActions {
    const val VIEW = "pack-activation-history.view"
}

/** One cursor page of the read port (API-18): a null [nextCursor] is the last page; there is no total count. */
data class PackActivationSlice(
    val activations: List<PackActivation>,
    val nextCursor: String?,
)

/**
 * Reads one page of the activations of one entity of one tenant. The pages follow each other in ascending
 * (activatedAt, eventId) order; a null [cursor] asks for the first page, and it is opaque to the caller.
 */
fun interface PackActivationHistorySource {
    fun page(
        tenant: TenantId,
        entityRef: String,
        cursor: String?,
        limit: Int,
    ): PackActivationSlice
}

/** The call: [principal] comes from the call context. */
data class PackActivationHistoryRequest(
    val tenant: TenantId,
    val principal: Principal,
    val entityRef: String,
    val cursor: String?,
    val limit: Int,
)

sealed interface PackActivationHistoryResult {
    data class Allowed(
        val activations: List<PackActivation>,
        val nextCursor: String?,
    ) : PackActivationHistoryResult

    data class Forbidden(
        val reason: DecisionReason,
    ) : PackActivationHistoryResult
}

/**
 * Reads the mapping pack activation history of one entity behind [PackActivationHistoryActions.VIEW] (INV-REQ-980,
 * INV-AC-29115). The permission is decided by the replica alone, before any read; no role name is read. The page is
 * served oldest first, one row per activation event.
 */
class PackActivationHistoryQuery(
    private val replica: AuthorityReplica,
    private val source: PackActivationHistorySource,
) {
    fun handle(
        query: PackActivationHistoryRequest,
        deadline: Deadline,
    ): PackActivationHistoryResult {
        val decision =
            replica.decide(
                AuthorizationRequest(
                    query.tenant,
                    query.principal,
                    query.entityRef,
                    PackActivationHistoryActions.VIEW,
                ),
                deadline,
            )
        if (!decision.allowed || decision.reason == DecisionReason.AUTHORITY_UNAVAILABLE) {
            return PackActivationHistoryResult.Forbidden(decision.reason)
        }
        val slice = source.page(query.tenant, query.entityRef, query.cursor, query.limit)
        return PackActivationHistoryResult.Allowed(
            slice.activations
                .distinctBy { it.eventId }
                .sortedWith(compareBy({ it.activatedAt }, { it.eventId })),
            slice.nextCursor,
        )
    }
}
