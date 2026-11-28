package com.dynokore.gst.consoleBff.adapters.authz

import com.dynokore.gst.consoleBff.application.authz.ReadPermissions
import com.dynokore.gst.consoleBff.application.exceptions.EntityScope
import com.dynokore.gst.consoleBff.application.index.DocumentSearchScopes
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * The entities of the document search: [entitiesAllowed] gives the entities the replica holds a grant on now, kept
 * when [AuthorityReplica.decide] allows the asked permission key on that entity; [entitiesOf] is the same for the key
 * of the `searchDocuments` route, read from [CatalogueReadPermissions.ENTRIES], never written again here. No role name
 * is read (INV-Q-10027). Fail closed (OWASP ASVS V4.1): an unmapped route, a malformed tenant id, a decision that is
 * not allowed and a thrown exception all give no entity.
 */
class ReplicaDocumentSearchScope(
    private val replica: AuthorityReplica,
    private val permissions: ReadPermissions,
    private val clock: Clock,
    private val budget: Duration,
) : EntityScope,
    DocumentSearchScopes {
    private val log = LoggerFactory.getLogger(ReplicaDocumentSearchScope::class.java)

    override fun entitiesOf(
        tenantId: String,
        principalId: String,
    ): Set<String> {
        val route = CatalogueReadPermissions.ENTRIES.firstOrNull { it.operationId == OPERATION }
        val key = route?.let { permissions.keyFor(it.method, it.pathTemplate) }
        return if (key == null) emptySet() else entitiesAllowed(tenantId, principalId, key)
    }

    @Suppress("TooGenericExceptionCaught") // any exception of heldEntities or of a decide gives no entity
    override fun entitiesAllowed(
        tenantId: String,
        principalId: String,
        permissionKey: String,
    ): Set<String> =
        try {
            val tenant = TenantId.of(tenantId)
            val principal = Principal(principalId, PrincipalKind.HUMAN)
            replica
                .heldEntities(tenant, principalId)
                .filterTo(mutableSetOf()) { entity ->
                    replica
                        .decide(
                            AuthorizationRequest(tenant, principal, entity, permissionKey),
                            Deadline.after(budget, clock),
                        ).allowed
                }
        } catch (e: RuntimeException) {
            log.warn("document search entity scope failed", e)
            emptySet()
        }

    private companion object {
        const val OPERATION = "searchDocuments"
    }
}
