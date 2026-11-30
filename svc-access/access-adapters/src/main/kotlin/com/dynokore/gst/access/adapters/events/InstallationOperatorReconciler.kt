package com.dynokore.gst.access.adapters.events

import com.dynokore.gst.access.adapters.persistence.AuthorityHeadStore
import com.dynokore.gst.access.adapters.persistence.AuthorityIncarnationStore
import com.dynokore.gst.access.adapters.persistence.JooqInstallationOperatorGrants
import com.dynokore.gst.access.application.grant.GrantAudit
import com.dynokore.gst.access.application.grant.GrantAuditEntry
import com.dynokore.gst.access.application.grant.GrantRepository
import com.dynokore.gst.access.application.grant.RoleGrantChange
import com.dynokore.gst.access.application.grant.RoleGrantMapper
import com.dynokore.gst.access.domain.grant.Grant
import com.dynokore.gst.access.domain.grant.GrantHeader
import com.dynokore.gst.access.domain.grant.GranteeKind
import com.dynokore.gst.access.domain.grant.IdentityRef
import com.dynokore.gst.access.domain.grant.Scope
import com.dynokore.gst.access.domain.grant.TenantRef
import com.dynokore.gst.access.domain.grant.ValidityWindow
import com.dynokore.gst.access.domain.role.Role
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.productruntime.PlatformEventCatalogue
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import java.time.Clock

/** The stores a grant change of the operator step writes through: those of every other grant change. */
class InstallationOperatorStores(
    val grants: GrantRepository,
    val own: JooqInstallationOperatorGrants,
    val versions: StoredAuthorityVersions,
    val head: AuthorityHeadStore,
    val incarnations: AuthorityIncarnationStore,
)

/**
 * Makes the live `deployment.operator` grants of the platform tenant that the operator step created equal to the
 * configured operators of a private installation (INV-REQ-862 behaviour 6 (c), INV-T-29919), in one transaction bound
 * to the platform tenant. A listed operator without a live grant of the step gets the identity (when absent) and a new
 * grant; a live grant of the step whose operator is not listed is revoked and stays as history. Each change takes a new
 * authority version, appends one AuthorityChanged event under `TenantId.PLATFORM` and `EntityRef.PLATFORM` keyed on
 * the operator, stores the version in the grant row, advances the authority head and writes one audit entry whose actor
 * is the given actor and whose reason names the installer run. An unchanged list writes nothing.
 */
@Suppress("LongParameterList") // one collaborator per step of the reconcile transaction
class InstallationOperatorReconciler(
    private val platform: PlatformTenantBinding,
    private val tx: TransactionRunner,
    private val stores: InstallationOperatorStores,
    private val outbox: OutboxWriter,
    private val payloads: AuthorityChangedPayloads,
    private val audit: GrantAudit,
    private val clock: Clock,
) {
    private val records = RoleGrantMapper()

    /**
     * Applies [operators], the validated identity references, for [actor] and [runId]; returns the changes written, in
     * the order of their events.
     */
    fun reconcile(
        operators: List<IdentityRef>,
        actor: String,
        runId: String,
    ): List<RoleGrantChange> =
        platform.bindPlatform(JooqInstallationOperatorGrants.CREATED_BY) {
            tx.inTransaction {
                val held = stores.own.live().associateBy { it.identity }
                val wanted = operators.toSet()
                val changing = ((wanted - held.keys) + (held.keys - wanted)).sortedBy { it.value }
                if (changing.isNotEmpty()) {
                    // the payload carries the incarnation: at a first install no service start has written it yet
                    stores.incarnations.start()
                }
                // every identity row is locked, in one order, before the first authority version is drawn
                changing.forEach { stores.grants.lockIdentity(it, GranteeKind.STAFF) }
                changing.map { identity -> apply(identity, held[identity], actor, "installer run $runId") }
            }
        }

    private fun apply(
        identity: IdentityRef,
        held: Grant?,
        actor: String,
        reason: String,
    ): RoleGrantChange {
        val changed = if (held == null) create(identity) else revoke(held)
        val change = records.forChange(changed, stores.grants::nextAuthorityVersion).single()
        append(change)
        stores.versions.ofGrant(change)
        stores.head.advance(change.authorityVersion)
        audit.record(
            GrantAuditEntry(
                actor = actor,
                action = if (held == null) "grantRole" else "revokeGrant",
                scope = "${changed.scope.level}:${RoleGrantMapper.scopeRefOf(changed.scope)}",
                reason = reason,
                priorStateJson = held?.let { """{"status":"${it.status}","role":"${it.role.wire}"}""" },
            ),
        )
        return change
    }

    private fun create(identity: IdentityRef): Grant {
        val tenant = TenantRef(TenantId.PLATFORM.toString())
        val grant =
            Grant.issue(
                GrantHeader(stores.grants.nextGrantRef(), tenant, identity),
                Role.DEPLOYMENT_OPERATOR,
                Scope.Tenant(tenant),
                ValidityWindow(clock.instant(), null),
            )
        stores.grants.insert(grant)
        return grant
    }

    private fun revoke(held: Grant): Grant = held.revoked().also { stores.grants.update(held, it) }

    private fun append(change: RoleGrantChange) {
        // a platform tenant pairs with the platform entity only: AuthorityChangedOutbox (tenant-wide) cannot carry it
        val context = EventContexts.forAggregate(TenantId.PLATFORM, EntityRef.PLATFORM, change.identity.value)
        val json = payloads.roleGrant(change).toString()
        outbox.append(listOf(OutboundEvent(PlatformEventCatalogue.AUTHORITY_CHANGED.eventType, json)), context)
    }
}
