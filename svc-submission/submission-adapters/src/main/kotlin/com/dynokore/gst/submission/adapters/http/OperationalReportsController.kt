package com.dynokore.gst.submission.adapters.http

import com.dynokore.gst.submission.adapters.persistence.UnreadableCursor
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingBucket
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingCriteria
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingQuery
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingRequest
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingResult
import com.dynokore.gst.submission.application.compliance.PackActivation
import com.dynokore.gst.submission.application.compliance.PackActivationHistoryQuery
import com.dynokore.gst.submission.application.compliance.PackActivationHistoryRequest
import com.dynokore.gst.submission.application.compliance.PackActivationHistoryResult
import com.dynokore.gst.submission.contract.model.ExceptionAgeingEntry
import com.dynokore.gst.submission.contract.model.ExceptionAgeingEntryAgeBucketsInner
import com.dynokore.gst.submission.contract.model.ExceptionAgeingPage
import com.dynokore.gst.submission.contract.model.PackActivationEntry
import com.dynokore.gst.submission.contract.model.PackActivationHistoryPage
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import java.time.ZoneOffset

/**
 * The delegate for the operational reports of the submission contract (INV-REQ-980); it serves no operation. It
 * implements no generated interface and is no controller bean of Spring MVC. The permission is decided inside the use
 * case through `AuthorityReplica.decide`; this class reads no role name and holds no permission string. Refusals are
 * thrown as [ComplianceRefusal].
 */
class OperationalReportsController(
    private val history: PackActivationHistoryQuery,
    private val ageing: ExceptionAgeingQuery,
) {
    /**
     * `getExceptionAgeing` (INV-REQ-980): 400 SRT-001 for a filter or limit that breaks the contract or an unreadable
     * cursor, 403 SRT-004 when the use case refuses, 404 SRT-005 for a named entity outside the caller's scope.
     */
    fun exceptionAgeing(
        caller: EndUserPrincipal,
        entityRef: String?,
        periodRef: String?,
        limit: Int,
        cursor: String?,
    ): ExceptionAgeingPage {
        val tenant = caller.tenant ?: throw ComplianceRefusal(ClosedErrorCode.UNAUTHENTICATED)
        require400(entityRef == null || (entityRef.isNotBlank() && entityRef.length <= MAX_ENTITY_REF))
        require400(periodRef == null || (periodRef.isNotBlank() && periodRef.length <= MAX_PERIOD_REF))
        require400(limit in 1..MAX_LIMIT)
        entityRef?.let { refuseOutsideScope(caller, it) }
        val request =
            ExceptionAgeingRequest(
                tenant,
                Principal(caller.actor, PrincipalKind.HUMAN),
                ExceptionAgeingCriteria(entityRef, periodRef, cursor, limit),
            )
        return when (val result = readingCursor { ageing.handle(request, deadline()) }) {
            is ExceptionAgeingResult.Allowed -> {
                ExceptionAgeingPage(result.buckets.map(::ageingEntry), result.nextCursor)
            }

            is ExceptionAgeingResult.Forbidden -> {
                throw ComplianceRefusal(ClosedErrorCode.ACCESS_DENIED)
            }
        }
    }

    private fun ageingEntry(bucket: ExceptionAgeingBucket) =
        ExceptionAgeingEntry(
            code = bucket.code,
            owner = bucket.owner,
            entityRef = bucket.entityRef,
            periodRef = bucket.periodRef,
            openCount = bucket.openCount,
            oldestRaisedAt = bucket.oldestRaisedAt.atOffset(ZoneOffset.UTC),
            ageBuckets = bucket.ageBuckets.map { ExceptionAgeingEntryAgeBucketsInner(it.label, it.count) },
        )

    fun packActivationHistory(
        caller: EndUserPrincipal,
        entityRef: String,
        limit: Int,
        cursor: String?,
    ): PackActivationHistoryPage {
        val tenant = caller.tenant ?: throw ComplianceRefusal(ClosedErrorCode.UNAUTHENTICATED)
        require400(entityRef.isNotBlank() && entityRef.length <= MAX_ENTITY_REF)
        require400(limit in 1..MAX_LIMIT)
        refuseOutsideScope(caller, entityRef)
        val request =
            PackActivationHistoryRequest(
                tenant,
                Principal(caller.actor, PrincipalKind.HUMAN),
                entityRef,
                cursor,
                limit,
            )
        return when (val result = readingCursor { history.handle(request, deadline()) }) {
            is PackActivationHistoryResult.Allowed -> {
                PackActivationHistoryPage(result.activations.map(::entry), result.nextCursor)
            }

            is PackActivationHistoryResult.Forbidden -> {
                throw ComplianceRefusal(ClosedErrorCode.ACCESS_DENIED)
            }
        }
    }

    /** API-24: an entityRef outside the token's current entity set is SRT-005, as on `getComplianceMetrics`. */
    private fun refuseOutsideScope(
        caller: EndUserPrincipal,
        entityRef: String,
    ) {
        if (caller.entitySetCurrent && !caller.covers(EntityRef(entityRef))) {
            throw ComplianceRefusal(ClosedErrorCode.NOT_FOUND)
        }
    }

    private fun <T> readingCursor(read: () -> T): T =
        try {
            read()
        } catch (_: UnreadableCursor) {
            throw ComplianceRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        }

    private fun require400(valid: Boolean) {
        if (!valid) throw ComplianceRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
    }

    private fun deadline(): Deadline = CurrentDeadline.current() ?: error("no call deadline is bound")

    private fun entry(activation: PackActivation) =
        PackActivationEntry(
            packId = activation.packId,
            packVersion = activation.packLabel,
            effectiveFrom = activation.effectiveFrom,
            effectiveTo = activation.effectiveTo,
            activatedBy = activation.activatedBy,
            activatedAt = activation.activatedAt.atOffset(ZoneOffset.UTC),
        )

    private companion object {
        const val MAX_LIMIT = 500
        const val MAX_ENTITY_REF = 40
        const val MAX_PERIOD_REF = 20
    }
}
