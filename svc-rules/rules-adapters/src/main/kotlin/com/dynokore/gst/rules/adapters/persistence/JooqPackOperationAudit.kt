package com.dynokore.gst.rules.adapters.persistence

import com.dynokore.gst.rules.adapters.persistence.jooq.tables.references.MAPPING_ENTRY_ACCEPTANCE
import com.dynokore.gst.rules.adapters.persistence.jooq.tables.references.PACK_REGISTRY
import com.dynokore.gst.rules.domain.pack.PackLayer
import com.dynokore.gst.rules.domain.pack.PackStatus
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.Condition
import org.jooq.DSLContext
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The calling user ID and the Idempotency-Key of the call that runs on this thread (INV-REQ-2588), opened by
 * `PacksController` around `arming.execute` and `deltaAcknowledgements.execute` and always cleared. The arming store
 * writes the entries of `armRegulatoryPack` and `acknowledgePackDelta` from it, never from the principal that binds
 * the platform tenant. Without a bound call [current] throws (fail closed). The store runs on the controller's thread.
 */
object PackCallBinding {
    class Call(
        val userId: String,
        val idempotencyKey: UUID,
    )

    private val bound = ThreadLocal<Call>()

    /** Runs [block] with the call bound; the binding is removed after it returns or throws. */
    fun <T> bind(
        userId: String,
        idempotencyKey: UUID,
        block: () -> T,
    ): T {
        bound.set(Call(userId, idempotencyKey))
        try {
            return block()
        } finally {
            bound.remove()
        }
    }

    /** The bound call; throws where none is bound. */
    fun current(): Call = checkNotNull(bound.get()) { "no pack call is bound" }
}

/**
 * The audit entries of `acceptSourceClassEntry`, `activateMappingPack`, `importMappingSpreadsheet`,
 * `armRegulatoryPack` and `acknowledgePackDelta` (INV-REQ-2588):
 * actor, action, scope, reason and prior state, written on the open transaction of the call after its use case
 * succeeded, so a failure of the writer rolls the change back (INV-REQ-1226). The registry row of the pack is locked
 * before the prior state is read, so two calls on one pack are serialised. No role name is recorded (INV-Q-10647).
 */
@Suppress("TooManyFunctions") // one recorder for the pack operations of INV-REQ-2588, a before/record pair for each
class JooqPackOperationAudit(
    private val dsl: DSLContext,
    private val tenants: TenantContext,
    private val writer: AuditWriter,
) {
    private val mapper = JsonMapper()

    /** The registry row of the pack before the call, and the stored acceptance of the entry where there was one. */
    class AcceptanceBefore internal constructor(
        internal val entityRef: String,
        internal val acceptance: StoredAcceptance?,
    )

    /** The registry row of the pack before the call. */
    class ActivationBefore internal constructor(
        internal val entityRef: String,
        internal val status: String,
        internal val effectiveFrom: LocalDate?,
        internal val effectiveTo: LocalDate?,
    )

    internal data class StoredAcceptance(
        val rationale: String,
        val expiresOn: LocalDate,
        val acceptedBy: String,
        val acceptedAt: OffsetDateTime,
        val acceptedIrasCode: String,
        val acceptedSourceClass: String,
    )

    private fun mine(packId: String): Condition =
        PACK_REGISTRY.PACK_ID
            .eq(packId)
            .and(PACK_REGISTRY.PACK_TYPE.eq(MAPPING))
            .and(PACK_REGISTRY.LAYER.eq(PackLayer.TENANT_MAPPING.name))
            .and(PACK_REGISTRY.TENANT_ID.eq(tenants.current().value))

    /** Locks the registry row (SELECT ... FOR UPDATE); null where the tenant holds no such pack. */
    private fun lockedPack(packId: String) =
        dsl
            .selectFrom(PACK_REGISTRY)
            .where(mine(packId))
            .forUpdate()
            .fetchOne()

    private fun storedAcceptance(
        version: String,
        entryId: String,
    ): StoredAcceptance? =
        dsl
            .selectFrom(MAPPING_ENTRY_ACCEPTANCE)
            .where(acceptanceOf(tenants.current().value, version, entryId))
            .fetchOne()
            ?.let {
                StoredAcceptance(
                    checkNotNull(it.rationale),
                    checkNotNull(it.expiresOn),
                    checkNotNull(it.acceptedBy),
                    checkNotNull(it.acceptedAt),
                    checkNotNull(it.acceptedIrasCode),
                    checkNotNull(it.acceptedSourceClass),
                )
            }

    /** Locks the pack row, then reads the stored acceptance of the entry; null where the tenant holds no such pack. */
    fun beforeAcceptance(
        packId: String,
        entryId: String,
    ): AcceptanceBefore? {
        val pack = lockedPack(packId) ?: return null
        return AcceptanceBefore(checkNotNull(pack.entityRef), storedAcceptance(checkNotNull(pack.packVersion), entryId))
    }

    /**
     * Records the acceptance after the use case succeeded. The prior state is the row read before the call where the
     * call replaced it (a new `accepted_at`), null for a first acceptance and for a repeat that stored nothing.
     */
    fun recordAcceptance(
        before: AcceptanceBefore?,
        packId: String,
        entryId: String,
        rationale: String,
    ) {
        before ?: return
        val version = checkNotNull(lockedPack(packId)?.packVersion)
        val prior =
            before.acceptance?.takeIf { storedAcceptance(version, entryId)?.acceptedAt != it.acceptedAt }
        val scope = "$packId:$entryId"
        record(
            tenants.current(),
            EntityRef(before.entityRef),
            scope,
            AuditEntry(
                actor = actor(),
                action = "acceptSourceClassEntry",
                scope = scope,
                reason = rationale,
                priorStateJson = prior?.let { mapper.writeValueAsString(priorOf(it)) },
            ),
        )
    }

    /** Locks the pack row, then reads its status and dates; null where the tenant holds no such pack. */
    fun beforeActivation(packId: String): ActivationBefore? {
        val pack = lockedPack(packId) ?: return null
        return ActivationBefore(
            checkNotNull(pack.entityRef),
            checkNotNull(pack.status),
            pack.effectiveFrom,
            pack.effectiveTo,
        )
    }

    /** Records the activation; the prior state is the registry row before a first activation, null for a repeat. */
    fun recordActivation(
        before: ActivationBefore?,
        packId: String,
        idempotencyKey: UUID,
    ) {
        before ?: return
        val prior =
            if (before.status == PackStatus.ARMED.name) {
                null
            } else {
                mapper.writeValueAsString(
                    linkedMapOf(
                        "status" to before.status,
                        "effectiveFrom" to before.effectiveFrom?.toString(),
                        "effectiveTo" to before.effectiveTo?.toString(),
                    ),
                )
            }
        record(
            tenants.current(),
            EntityRef(before.entityRef),
            packId,
            AuditEntry(
                actor = actor(),
                action = "activateMappingPack",
                scope = packId,
                reason = idempotencyKey.toString(),
                priorStateJson = prior,
            ),
        )
    }

    /** Records the import of the pack [packId] (the created outcome, a repeat of a clean import included). */
    fun recordImport(
        packId: String,
        idempotencyKey: UUID,
    ) {
        val pack = checkNotNull(dsl.selectFrom(PACK_REGISTRY).where(mine(packId)).fetchOne()) { "no pack $packId" }
        record(
            tenants.current(),
            EntityRef(checkNotNull(pack.entityRef)),
            packId,
            AuditEntry(
                actor = actor(),
                action = "importMappingSpreadsheet",
                scope = packId,
                reason = idempotencyKey.toString(),
                priorStateJson = null,
            ),
        )
    }

    /**
     * Records the arming on the open platform-bound transaction of the arming store: actor is the bound calling user,
     * the prior state is the registry status read before `rules.arm_platform_pack` ran.
     */
    fun recordArming(
        packType: String,
        version: String,
        priorStatus: String,
        call: PackCallBinding.Call,
    ) {
        val scope = "$packType@$version"
        record(
            TenantId.PLATFORM,
            EntityRef.PLATFORM,
            scope,
            AuditEntry(
                actor = call.userId,
                action = "armRegulatoryPack",
                scope = scope,
                reason = call.idempotencyKey.toString(),
                priorStateJson = mapper.writeValueAsString(linkedMapOf("status" to priorStatus)),
            ),
        )
    }

    /** Records an acknowledgement (a repeat included) in the calling tenant, with no prior state. */
    fun recordAcknowledgement(
        packType: String,
        version: String,
        call: PackCallBinding.Call,
    ) {
        val scope = "$packType@$version"
        record(
            tenants.current(),
            EntityRef.TENANT_WIDE,
            scope,
            AuditEntry(
                actor = call.userId,
                action = "acknowledgePackDelta",
                scope = scope,
                reason = call.idempotencyKey.toString(),
                priorStateJson = null,
            ),
        )
    }

    private fun priorOf(row: StoredAcceptance): Map<String, String> =
        linkedMapOf(
            "rationale" to row.rationale,
            "expiresOn" to row.expiresOn.toString(),
            "acceptedBy" to row.acceptedBy,
            "acceptedAt" to row.acceptedAt.toInstant().toString(),
            "acceptedIrasCode" to row.acceptedIrasCode,
            "acceptedSourceClass" to row.acceptedSourceClass,
        )

    private fun actor(): String = checkNotNull(tenants.currentActor()) { "no actor is bound" }

    private fun record(
        tenant: TenantId,
        entity: EntityRef,
        scope: String,
        entry: AuditEntry,
    ) {
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
        val causation = CorrelationContext.currentCausationId()?.value ?: correlation
        writer.record(
            entry,
            EventContext(
                tenant = tenant,
                entity = entity,
                docUuid = null,
                transactionDate = null,
                aggregateKey = scope,
                aggregateVersion = null,
                correlation = CorrelationId(correlation),
                causation = CausationId(causation),
            ),
        )
    }

    private companion object {
        const val MAPPING = "MAPPING"
    }
}
