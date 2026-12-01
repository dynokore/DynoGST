package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Submission
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.SubmissionAttempt
import com.dynokore.gst.submission.application.amendment.DespatchHistory
import com.dynokore.gst.submission.domain.amendment.EarlierVersion
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import org.jooq.impl.DSL

/**
 * [DespatchHistory] over `submission` and `submission_attempt`, in the caller's open tenant transaction. The attempt
 * count is the greater of the counter and the number of attempt rows, and the latest request time is the greatest
 * `requested_at` of the attempt rows, so a counter without a row and a row without a counter both reach the rule as an
 * attempt (fail closed).
 */
class JooqDespatchHistory(
    private val dsl: DSLContext,
) : DespatchHistory {
    override fun versionsBelow(
        tenant: TenantId,
        docUuid: String,
        version: Int,
    ): List<EarlierVersion> {
        val s = Submission.SUBMISSION_
        val a = SubmissionAttempt.SUBMISSION_ATTEMPT
        val rows = DSL.count(a.ATTEMPT_NUMBER)
        val latest = DSL.max(a.REQUESTED_AT)
        return dsl
            .select(s.VERSION, s.STATE, s.ATTEMPT_COUNT, rows, latest)
            .from(s)
            .leftJoin(a)
            .on(a.TENANT_ID.eq(s.TENANT_ID))
            .and(a.DOC_UUID.eq(s.DOC_UUID))
            .and(a.VERSION.eq(s.VERSION))
            .where(s.TENANT_ID.eq(tenant.value))
            .and(s.DOC_UUID.eq(docUuid))
            .and(s.VERSION.lt(version))
            .groupBy(s.VERSION, s.STATE, s.ATTEMPT_COUNT)
            .orderBy(s.VERSION)
            .fetch()
            .map {
                EarlierVersion(
                    checkNotNull(it.value1()),
                    LifecycleState.valueOf(checkNotNull(it.value2())),
                    maxOf(checkNotNull(it.value3()), checkNotNull(it.value4())),
                    it.value5()?.toInstant(),
                )
            }
    }
}
