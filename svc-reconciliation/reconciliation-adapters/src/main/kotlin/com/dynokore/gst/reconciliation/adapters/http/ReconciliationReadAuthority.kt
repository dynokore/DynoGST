package com.dynokore.gst.reconciliation.adapters.http

import com.dynokore.platform.serviceruntime.replica.AuthorityDecision
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.tenancykernel.TenantContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/** Decides whether a principal may use a permission key on an entity of the bound tenant now. */
fun interface ReconciliationReadAuthority {
    /**
     * True allows, false refuses. [principal] is the platform replica principal; its `kind` states its type (MACHINE is
     * a machine principal, HUMAN and CONSENT_AGENT are a person). A MACHINE principal is the verified instance the
     * caller holds.
     */
    fun decide(
        principal: Principal,
        permissionKey: String,
        entityRef: String,
    ): Boolean
}

/**
 * [ReconciliationReadAuthority] over `AuthorityReplica.decide` (INV-Q-10027, INV-T-29696, INV-AC-29692). One decision
 * is asked per call, for the bound tenant and exactly the given principal, key and entity; no principal is built, no
 * key is substituted or added and no resource period is set. Only a LOCAL or FALLBACK decision that allows grants: a
 * deny, a DEGRADED answer, a missing call deadline and any exception refuse (deny by default and fail closed, ASVS
 * V4.1, V4.2, NIST SP 800-53 AC-3). The log of a failed decision names the exception type only.
 */
class AuthorityReplicaReconciliationReadAuthority(
    private val decision: (AuthorizationRequest, Deadline) -> AuthorityDecision,
    private val tenants: TenantContext,
) : ReconciliationReadAuthority {
    constructor(replica: AuthorityReplica, tenants: TenantContext) : this(replica::decide, tenants)

    @Suppress("TooGenericExceptionCaught") // every failure of the decision is a refusal (fail closed)
    override fun decide(
        principal: Principal,
        permissionKey: String,
        entityRef: String,
    ): Boolean =
        try {
            val deadline = CurrentDeadline.current() ?: error("no call deadline is bound")
            val answer =
                decision(AuthorizationRequest(tenants.current(), principal, entityRef, permissionKey), deadline)
            answer.allowed && answer.source in GRANTING
        } catch (e: Exception) {
            LOG.warn("a read decision failed and is refused: {}", e.javaClass.name)
            false
        }

    private companion object {
        val GRANTING = setOf(DecisionSource.LOCAL, DecisionSource.FALLBACK)
        val LOG: Logger = LoggerFactory.getLogger(AuthorityReplicaReconciliationReadAuthority::class.java)
    }
}
