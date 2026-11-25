package com.dynokore.gst.evidence.adapters.http

import com.dynokore.gst.evidence.application.migration.PriorEvidenceAuthorizer
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Clock
import java.time.Duration

/**
 * The [PriorEvidenceAuthorizer] over `AuthorityReplica.decide` on the entity (INV-REQ-1109). It asks for the
 * permission key it is given, never a role name (INV-Q-10027). Fail closed: only a decision that is `allowed` with
 * source LOCAL permits (so no synchronous call to access-svc ever grants), and any failure of the decision refuses.
 */
class ReplicaPriorEvidenceAuthorizer(
    private val replica: AuthorityReplica,
    private val clock: Clock,
) : PriorEvidenceAuthorizer {
    @Suppress("TooGenericExceptionCaught") // any failure of the decision refuses: fail closed
    override fun permitted(
        tenant: TenantId,
        principal: Principal,
        entityRef: String,
        permission: String,
    ): Boolean =
        try {
            val decision =
                replica.decide(
                    AuthorizationRequest(tenant, principal, entityRef, permission),
                    Deadline.after(DECISION_BUDGET, clock),
                )
            decision.allowed && decision.source == DecisionSource.LOCAL
        } catch (_: Exception) {
            false
        }

    private companion object {
        /** The budget `AuthorityReplica.decideTenant` gives its own local decision. */
        val DECISION_BUDGET: Duration = Duration.ofSeconds(1)
    }
}
