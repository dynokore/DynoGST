package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.application.readiness.PeriodEndReader
import com.dynokore.gst.submission.application.readiness.UnreviewedActivation
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationSource
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationStore
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.PeriodRecord as PeriodRecordTable
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.UnreviewedActivation as UnreviewedActivationTable

/**
 * [UnreviewedActivationStore] and [UnreviewedActivationSource] over `submission.unreviewed_activation`
 * (INV-REQ-952), and [PeriodEndReader] over `submission.period_record`, which bounds the source for a period. The
 * write is `insert ... on conflict do nothing` (the first row of a pack type and version wins) and returns whether a
 * row was inserted. Forced row level security and the explicit tenant predicate both apply; the runtime role has no
 * update or delete grant on the activation table.
 */
class JooqUnreviewedActivationStore(
    private val dsl: DSLContext,
    private val runner: TransactionRunner,
    private val clock: Clock,
) : UnreviewedActivationStore,
    UnreviewedActivationSource,
    PeriodEndReader {
    private val a = UnreviewedActivationTable.UNREVIEWED_ACTIVATION
    private val p = PeriodRecordTable.PERIOD_RECORD

    override fun record(
        tenant: TenantId,
        activation: UnreviewedActivation,
    ): Boolean =
        runner.inTransaction {
            dsl
                .insertInto(a)
                .set(a.TENANT_ID, tenant.value)
                .set(a.PACK_TYPE, activation.packType)
                .set(a.PACK_VERSION, activation.packVersion)
                .set(a.EFFECTIVE_FROM, activation.effectiveFrom)
                .set(a.RECORDED_AT, clock.instant().atOffset(ZoneOffset.UTC))
                .onConflict(a.TENANT_ID, a.PACK_TYPE, a.PACK_VERSION)
                .doNothing()
                .execute() == 1
        }

    override fun upTo(
        tenant: TenantId,
        periodEnd: LocalDate,
    ): List<UnreviewedActivation> =
        runner.inTransaction {
            dsl
                .select(a.PACK_TYPE, a.PACK_VERSION, a.EFFECTIVE_FROM)
                .from(a)
                .where(a.TENANT_ID.eq(tenant.value))
                .and(a.EFFECTIVE_FROM.le(periodEnd))
                .orderBy(a.EFFECTIVE_FROM, a.PACK_TYPE, a.PACK_VERSION)
                .fetch()
                .map { r ->
                    UnreviewedActivation(
                        checkNotNull(r.get(a.PACK_TYPE)),
                        checkNotNull(r.get(a.PACK_VERSION)),
                        checkNotNull(r.get(a.EFFECTIVE_FROM)),
                    )
                }
        }

    override fun periodEnd(
        tenant: TenantId,
        entityRef: String,
        periodRef: String,
    ): LocalDate? =
        runner.inTransaction {
            dsl
                .select(p.PERIOD_END)
                .from(p)
                .where(p.TENANT_ID.eq(tenant.value))
                .and(p.ENTITY_REF.eq(entityRef))
                .and(p.PERIOD_REF.eq(periodRef))
                .fetchOne(p.PERIOD_END)
        }
}
