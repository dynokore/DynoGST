package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.application.readiness.PeriodEndReader
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import java.time.LocalDate
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.PeriodRecord as PeriodRecordTable

/**
 * [PeriodEndReader] over `submission.period_record`: the end of the period a readiness run is for, which bounds the
 * unreviewed activations it lists (INV-REQ-952). Null when the tenant has no row for the entity and period reference.
 * Forced row level security and the explicit tenant predicate both apply.
 */
class JooqPeriodEndReader(
    private val dsl: DSLContext,
    private val runner: TransactionRunner,
) : PeriodEndReader {
    private val p = PeriodRecordTable.PERIOD_RECORD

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
