package com.dynokore.gst.reconciliation.adapters.persistence

import com.dynokore.gst.reconciliation.adapters.persistence.jooq.tables.references.ENTITY_PERIOD
import com.dynokore.gst.reconciliation.adapters.persistence.jooq.tables.references.ENTITY_PERIOD_SET
import org.jooq.DSLContext
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** One period record of an entity: the opaque `periodRef` and its first and last day. */
data class PeriodSpan(
    val periodRef: String,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
)

/**
 * The period records of an entity, kept from `PeriodRecordsChanged` (INV-T-27456, INV-AC-27451, INV-REQ-1206). The
 * caller binds the tenant and opens the transaction. [replace] swaps the whole set only for a strictly higher version;
 * [periodEnd] answers the stored last day of a period, or null when there is none (never a guess from `periodRef`).
 */
class JooqEntityPeriods(
    private val dsl: DSLContext,
    private val clock: Clock,
) {
    /** True when the set was replaced (no row yet, or [version] above the stored one); false when nothing changed. */
    fun replace(
        tenant: String,
        entityRef: String,
        version: Long,
        spans: List<PeriodSpan>,
    ): Boolean {
        val tenantId = UUID.fromString(tenant)
        val receivedAt = clock.instant().atOffset(ZoneOffset.UTC)
        val changed =
            dsl
                .insertInto(ENTITY_PERIOD_SET)
                .set(ENTITY_PERIOD_SET.TENANT_ID, tenantId)
                .set(ENTITY_PERIOD_SET.ENTITY_REF, entityRef)
                .set(ENTITY_PERIOD_SET.VERSION, version)
                .set(ENTITY_PERIOD_SET.RECEIVED_AT, receivedAt)
                .onConflict(ENTITY_PERIOD_SET.TENANT_ID, ENTITY_PERIOD_SET.ENTITY_REF)
                .doUpdate()
                .set(ENTITY_PERIOD_SET.VERSION, version)
                .set(ENTITY_PERIOD_SET.RECEIVED_AT, receivedAt)
                .where(ENTITY_PERIOD_SET.VERSION.lt(version))
                .execute()
        if (changed == 0) return false
        dsl
            .deleteFrom(ENTITY_PERIOD)
            .where(ENTITY_PERIOD.TENANT_ID.eq(tenantId).and(ENTITY_PERIOD.ENTITY_REF.eq(entityRef)))
            .execute()
        spans.forEach { span ->
            dsl
                .insertInto(ENTITY_PERIOD)
                .set(ENTITY_PERIOD.TENANT_ID, tenantId)
                .set(ENTITY_PERIOD.ENTITY_REF, entityRef)
                .set(ENTITY_PERIOD.PERIOD_REF, span.periodRef)
                .set(ENTITY_PERIOD.PERIOD_START, span.periodStart)
                .set(ENTITY_PERIOD.PERIOD_END, span.periodEnd)
                .execute()
        }
        return true
    }

    /** The stored last day of [periodRef] of the entity, or null when no record has it. */
    fun periodEnd(
        tenant: String,
        entityRef: String,
        periodRef: String,
    ): LocalDate? =
        dsl
            .select(ENTITY_PERIOD.PERIOD_END)
            .from(ENTITY_PERIOD)
            .where(
                ENTITY_PERIOD.TENANT_ID
                    .eq(UUID.fromString(tenant))
                    .and(ENTITY_PERIOD.ENTITY_REF.eq(entityRef))
                    .and(ENTITY_PERIOD.PERIOD_REF.eq(periodRef)),
            ).fetchOne(ENTITY_PERIOD.PERIOD_END)
}
