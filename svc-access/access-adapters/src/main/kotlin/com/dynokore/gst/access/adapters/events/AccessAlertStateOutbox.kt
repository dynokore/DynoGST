package com.dynokore.gst.access.adapters.events

import com.dynokore.gst.access.adapters.persistence.jooq.tables.references.ORPHAN_ALERT_VERSION
import com.dynokore.gst.access.application.alert.AccessAlertStates
import com.dynokore.gst.access.application.alert.AlertState
import com.dynokore.gst.access.domain.grant.EntityRef
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import org.jooq.DSLContext
import tools.jackson.databind.ObjectMapper
import java.time.Clock

/**
 * TPL-05: publishes the settled state of ACC-001 as the contract event AccessAlertStateSettled, in the command
 * transaction the caller holds (CS-17). The stateVersion of an entity comes from one upsert on
 * `access.orphan_alert_version`, whose row lock orders concurrent writers; a rollback takes back the version with the
 * event. The event is filed under the same entity and aggregate key as the AccessAlertRaised of that entity. The
 * DSLContext adds the bound tenant to the statement.
 */
class AccessAlertStateOutbox(
    private val dsl: DSLContext,
    private val outbox: OutboxWriter,
    private val tenants: TenantContext,
    private val mapper: ObjectMapper,
    private val alertEntity: AlertEntity,
    private val clock: Clock,
) : AccessAlertStates {
    override fun settled(
        entity: EntityRef,
        state: AlertState,
    ) {
        val payload = mapper.createObjectNode()
        payload.put("accCode", ACC_CODE)
        payload.put("entityRef", entity.value)
        payload.put("state", state.name)
        payload.put("stateVersion", nextVersion(entity))
        payload.put("settledAt", clock.instant().toString())
        val scope = "entity:${entity.value}"
        outbox.append(
            listOf(OutboundEvent(EVENT_TYPE, payload.toString())),
            EventContexts.forAggregate(tenants.current(), alertEntity.of(scope), scope),
        )
    }

    private fun nextVersion(entity: EntityRef): Long {
        val stored =
            dsl
                .insertInto(ORPHAN_ALERT_VERSION)
                .set(ORPHAN_ALERT_VERSION.ENTITY_REF, entity.value)
                .set(ORPHAN_ALERT_VERSION.ACC_CODE, ACC_CODE)
                .set(ORPHAN_ALERT_VERSION.STATE_VERSION, 1L)
                .onConflict(
                    ORPHAN_ALERT_VERSION.TENANT_ID,
                    ORPHAN_ALERT_VERSION.ENTITY_REF,
                    ORPHAN_ALERT_VERSION.ACC_CODE,
                ).doUpdate()
                .set(ORPHAN_ALERT_VERSION.STATE_VERSION, ORPHAN_ALERT_VERSION.STATE_VERSION.plus(1L))
                .returningResult(ORPHAN_ALERT_VERSION.STATE_VERSION)
                .fetchOne()
        return checkNotNull(stored?.value1()) { "the state version statement returned no row" }
    }

    companion object {
        /** The asyncapi channel this class publishes. */
        const val CHANNEL = "accessAccessAlertStateSettled"

        /** The name of the channel's message in the asyncapi document. */
        const val EVENT_TYPE = "com.dynokore.gst.access.AccessAlertStateSettled.v1"

        private const val ACC_CODE = "ACC-001"
    }
}
