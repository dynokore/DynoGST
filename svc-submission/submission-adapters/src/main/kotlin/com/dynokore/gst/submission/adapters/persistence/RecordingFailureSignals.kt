package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.ObligationRegisterEntry
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.ProvisionalRegisterEntry
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Submission
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.VersionFailure
import com.dynokore.gst.submission.application.queue.FailureSignals
import com.dynokore.gst.submission.application.queue.SubmissionFailure
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Clock
import java.time.ZoneOffset

/**
 * [FailureSignals] that first appends one row of `submission.version_failure`, the facts the exception ageing report
 * needs (INV-REQ-980, INV-AC-29876), and then calls [delegate]. It runs in the caller's open tenant transaction, after
 * the state write, so the row commits or rolls back with the state change. A version that is missing or in a state
 * other than REJECTED or DEAD_LETTERED throws before anything is written or published. The table is append-only.
 */
class RecordingFailureSignals(
    private val dsl: DSLContext,
    private val tenants: TenantContext,
    private val clock: Clock,
    private val delegate: FailureSignals,
) : FailureSignals {
    private val s = Submission.SUBMISSION_
    private val f = VersionFailure.VERSION_FAILURE

    override fun stage(failure: SubmissionFailure) {
        record(tenants.current(), failure)
        delegate.stage(failure)
    }

    private fun record(
        tenant: TenantId,
        failure: SubmissionFailure,
    ) {
        val row =
            checkNotNull(
                dsl
                    .select(s.STATE, s.ENTITY_REF)
                    .from(s)
                    .where(s.TENANT_ID.eq(tenant.value))
                    .and(s.DOC_UUID.eq(failure.docUuid))
                    .and(s.VERSION.eq(failure.version))
                    .fetchOne(),
            ) { "submission ${failure.docUuid} version ${failure.version} does not exist" }
        val state = LifecycleState.valueOf(checkNotNull(row.get(s.STATE)))
        check(state == LifecycleState.REJECTED || state == LifecycleState.DEAD_LETTERED) {
            "no failure fact for ${failure.docUuid} version ${failure.version} in state $state"
        }
        dsl
            .insertInto(f)
            .set(f.TENANT_ID, tenant.value)
            .set(f.DOC_UUID, failure.docUuid)
            .set(f.VERSION, failure.version)
            .set(f.STATE, state.name)
            .set(f.CODE, failure.failureClass)
            .set(f.ENTITY_REF, checkNotNull(row.get(s.ENTITY_REF)))
            .set(f.PERIOD_REF, dsl.documentPeriod(tenant, failure.docUuid))
            .set(f.RAISED_AT, clock.instant().atOffset(ZoneOffset.UTC))
            .execute()
    }
}

/**
 * The period of the register entry of the document, else of its provisional entry, else null. One statement, so one
 * snapshot: the register writer replaces the provisional entry in one transaction, and two reads could miss both.
 */
internal fun DSLContext.documentPeriod(
    tenant: TenantId,
    docUuid: String,
): String? {
    val register = ObligationRegisterEntry.OBLIGATION_REGISTER_ENTRY
    val provisional = ProvisionalRegisterEntry.PROVISIONAL_REGISTER_ENTRY
    return select(
        DSL.coalesce(
            DSL.field(
                DSL
                    .select(register.PERIOD_REF)
                    .from(register)
                    .where(register.TENANT_ID.eq(tenant.value))
                    .and(register.DOC_UUID.eq(docUuid)),
            ),
            DSL.field(
                DSL
                    .select(provisional.PERIOD_REF)
                    .from(provisional)
                    .where(provisional.TENANT_ID.eq(tenant.value))
                    .and(provisional.DOC_UUID.eq(docUuid)),
            ),
        ),
    ).fetchSingle()
        .value1()
}
