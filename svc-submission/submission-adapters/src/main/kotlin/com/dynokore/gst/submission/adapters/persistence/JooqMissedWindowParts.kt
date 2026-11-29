package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.WindowPartState
import com.dynokore.gst.submission.application.completeness.MissedPart
import com.dynokore.gst.submission.application.completeness.MissedWindowParts
import com.dynokore.gst.submission.application.completeness.SPAN_UNKNOWN_PERIOD
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL

/**
 * [MissedWindowParts] over `submission.window_part_state`, read in one statement and one transaction of the bound
 * tenant (INV-REQ-413, INV-AC-27724). A row under [SPAN_UNKNOWN_PERIOD] is always returned with spanKnown false, in
 * every period of the entity, until a row of another period, in any state, of the same business unit and category lies
 * inside its dates. A MISSED row without `missed_at` fails closed with an exception. It writes nothing.
 */
class JooqMissedWindowParts(
    private val dsl: DSLContext,
    private val runner: TransactionRunner,
) : MissedWindowParts {
    private val w = WindowPartState.WINDOW_PART_STATE
    private val reported = WindowPartState.WINDOW_PART_STATE.`as`("reported")

    override fun open(
        tenant: TenantId,
        entityRef: String,
        periodRef: String,
    ): List<MissedPart> =
        runner.inTransaction {
            dsl
                .select(w.PERIOD_REF, w.PART_FROM, w.PART_TO, w.MISSED_AT)
                .from(w)
                .where(w.TENANT_ID.eq(tenant.value))
                .and(w.ENTITY_REF.eq(entityRef))
                .and(w.STATE.eq("MISSED"))
                .and(ofPeriod(periodRef).or(unknownSpanNotSuperseded()))
                .fetch()
                .map {
                    MissedPart(
                        checkNotNull(it.get(w.PART_FROM)),
                        checkNotNull(it.get(w.PART_TO)),
                        checkNotNull(it.get(w.MISSED_AT)).toInstant(),
                        it.get(w.PERIOD_REF) != SPAN_UNKNOWN_PERIOD,
                    )
                }
        }

    // never the unknown-span rows, even if they are asked for as a period: those follow the supersede rule only
    private fun ofPeriod(periodRef: String): Condition =
        w.PERIOD_REF.eq(periodRef).and(w.PERIOD_REF.ne(SPAN_UNKNOWN_PERIOD))

    private fun unknownSpanNotSuperseded(): Condition =
        w.PERIOD_REF
            .eq(SPAN_UNKNOWN_PERIOD)
            .andNotExists(
                DSL
                    .selectOne()
                    .from(reported)
                    .where(reported.TENANT_ID.eq(w.TENANT_ID))
                    .and(reported.ENTITY_REF.eq(w.ENTITY_REF))
                    .and(reported.PERIOD_REF.ne(SPAN_UNKNOWN_PERIOD))
                    .and(reported.BUSINESS_UNIT_REF.eq(w.BUSINESS_UNIT_REF))
                    .and(reported.AGGREGATE_TYPE.eq(w.AGGREGATE_TYPE))
                    .and(reported.PART_FROM.ge(w.PART_FROM))
                    .and(reported.PART_TO.le(w.PART_TO)),
            )
}
