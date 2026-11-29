package com.dynokore.gst.consoleBff.adapters.exceptions

import com.dynokore.gst.consoleBff.adapters.persistence.jooq.tables.references.DEFERRAL
import com.dynokore.gst.consoleBff.adapters.persistence.jooq.tables.references.EXCEPTION
import com.dynokore.gst.consoleBff.adapters.persistence.jooq.tables.references.PERIOD_DUE_DATE
import com.dynokore.gst.consoleBff.application.exceptions.ExceptionQueue
import com.dynokore.gst.consoleBff.application.exceptions.QueuedException
import com.dynokore.gst.consoleBff.domain.badge.ItemState
import com.dynokore.gst.consoleBff.domain.exceptions.ExceptionRow
import com.dynokore.gst.consoleBff.domain.exceptions.ExceptionSortKey
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.Select
import org.jooq.impl.DSL
import java.time.ZoneOffset
import java.util.UUID

/**
 * The exception queue read over `console_bff.exception` with the due date of `console_bff.period_due_date` joined at
 * read time by (tenant, entity, period) and the deferral marker of `console_bff.deferral` matched by whole-key
 * equality (keyset pagination with a seek condition, never an offset). Isolation is the forced row level security of
 * the tables under the caller's signed tenant binding; the statement also names `exception.tenant_id` (defence in
 * depth, NIST SP 800-53 AC-3). It reads stored rows only and writes nothing.
 */
class JooqExceptionQueue(
    private val dsl: DSLContext,
) : ExceptionQueue {
    @Suppress("LongParameterList") // port shape fixed by INV-T-21104
    override fun page(
        tenantId: String,
        entityRefs: Set<String>,
        state: ItemState?,
        deferred: Boolean,
        after: ExceptionSortKey?,
        limit: Int,
    ): List<QueuedException> {
        if (entityRefs.isEmpty()) return emptyList()
        return statement(UUID.fromString(tenantId), entityRefs, state, deferred, after, limit)
            .fetch()
            .map { it.toQueued() }
    }

    @Suppress("LongParameterList", "SpreadOperator") // one argument per filter; jOOQ's any() takes a vararg
    internal fun statement(
        tenant: UUID,
        entityRefs: Set<String>,
        state: ItemState?,
        deferred: Boolean,
        after: ExceptionSortKey?,
        limit: Int,
    ): Select<out Record> {
        val covered = DSL.selectOne().from(DEFERRAL).where(deferralMatch())
        return dsl
            .select(EXCEPTION.fields().toList())
            .select(PERIOD_DUE_DATE.DUE_DATE)
            .from(EXCEPTION)
            .leftJoin(PERIOD_DUE_DATE)
            .on(PERIOD_DUE_DATE.TENANT_ID.eq(EXCEPTION.TENANT_ID))
            .and(PERIOD_DUE_DATE.ENTITY_REF.eq(EXCEPTION.ENTITY_REF))
            .and(PERIOD_DUE_DATE.PERIOD_REF.eq(EXCEPTION.PERIOD_REF))
            .and(EXCEPTION.PERIOD_REF.ne(""))
            .where(EXCEPTION.TENANT_ID.eq(tenant))
            .and(EXCEPTION.ENTITY_REF.eq(DSL.any(*entityRefs.toTypedArray())))
            .and(if (state == null) DSL.noCondition() else EXCEPTION.STATE.eq(state.name))
            .and(if (deferred) DSL.exists(covered) else DSL.notExists(covered))
            .and(if (after == null) DSL.noCondition() else seek(after))
            .orderBy(
                PERIOD_DUE_DATE.DUE_DATE.asc().nullsLast(),
                EXCEPTION.RAISED_AT.asc(),
                EXCEPTION.EXCEPTION_ID.asc(),
            ).limit(limit)
    }

    /** A deferral of the same tenant and entity, still DEFERRED, whose whole target key equals the row's. */
    private fun deferralMatch(): Condition =
        DEFERRAL.TENANT_ID
            .eq(EXCEPTION.TENANT_ID)
            .and(DEFERRAL.ENTITY_REF.eq(EXCEPTION.ENTITY_REF))
            .and(DEFERRAL.STATE.eq("DEFERRED"))
            .and(
                DEFERRAL.TARGET_KIND
                    .eq("DOCUMENT")
                    .and(DEFERRAL.TARGET_REF.eq(EXCEPTION.DOC_UUID))
                    .or(
                        DEFERRAL.TARGET_KIND
                            .eq("GROUP")
                            .and(
                                DEFERRAL.TARGET_REF.eq(
                                    DSL.concat(EXCEPTION.REMEDIATION_OWNER, DSL.inline("/"), EXCEPTION.CODE),
                                ),
                            ),
                    ),
            )

    private fun seek(after: ExceptionSortKey): Condition {
        val rest =
            DSL
                .row(EXCEPTION.RAISED_AT, EXCEPTION.EXCEPTION_ID)
                .gt(DSL.row(after.raisedAt.atOffset(ZoneOffset.UTC), UUID.fromString(after.exceptionId)))
        val due = after.dueDate
        return if (due == null) {
            PERIOD_DUE_DATE.DUE_DATE.isNull.and(rest)
        } else {
            PERIOD_DUE_DATE.DUE_DATE
                .gt(due)
                .or(PERIOD_DUE_DATE.DUE_DATE.isNull)
                .or(PERIOD_DUE_DATE.DUE_DATE.eq(due).and(rest))
        }
    }

    private fun Record.toQueued() =
        QueuedException(
            ExceptionRow(
                tenantId = req(EXCEPTION.TENANT_ID).toString(),
                exceptionId = req(EXCEPTION.EXCEPTION_ID),
                entityRef = req(EXCEPTION.ENTITY_REF),
                docUuid = req(EXCEPTION.DOC_UUID),
                code = req(EXCEPTION.CODE),
                remediationOwner = req(EXCEPTION.REMEDIATION_OWNER),
                disposition = req(EXCEPTION.DISPOSITION),
                state = ItemState.valueOf(req(EXCEPTION.STATE)),
                raisedAt = req(EXCEPTION.RAISED_AT).toInstant(),
                periodRef = req(EXCEPTION.PERIOD_REF),
                docsequence = req(EXCEPTION.DOCSEQUENCE),
            ),
            get(PERIOD_DUE_DATE.DUE_DATE),
        )

    private fun <T : Any> Record.req(field: org.jooq.Field<T?>): T =
        checkNotNull(get(field)) { "${field.name} is null" }
}
