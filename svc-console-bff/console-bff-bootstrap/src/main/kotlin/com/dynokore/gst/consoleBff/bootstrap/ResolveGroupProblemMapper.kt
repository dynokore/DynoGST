package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.consoleBff.application.override.OwnerRefusal
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroupOutcome
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.ProblemResponse
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.http.RelayedRefusal
import com.dynokore.platform.serviceruntime.http.StoredResponse

/**
 * The refusals of resolveGroup (RFC 9457): the catalogue rows SRT-014, SRT-015, SRT-001 and SRT-004, the owner's
 * refusal relayed through the one platform builder, and the closed 503 SRT-013 with no member of the owner's text.
 * Every answer carries the correlation id of the request being served, never the owner's.
 */
class ResolveGroupProblemMapper {
    fun unauthenticated(correlationId: String): StoredResponse = Problems.unauthenticated(correlationId)

    fun contractViolation(
        detail: String,
        correlationId: String,
    ): StoredResponse = Problems.contractViolation(detail, correlationId)

    fun accessDenied(correlationId: String): StoredResponse = Problems.accessDenied(correlationId)

    /** The group has more than 5000 documents (catalogue SRT-014): 413 with the catalogue members. */
    fun tooMany(correlationId: String): StoredResponse =
        catalogue(ErrorCode.SRT_014, HTTP_PAYLOAD_TOO_LARGE, emptyMap(), correlationId)

    /** The group has submitted members (catalogue SRT-015): 409 with the extension member `submittedCount`. */
    fun groupSubmitted(
        submittedCount: Int,
        correlationId: String,
    ): StoredResponse =
        catalogue(ErrorCode.SRT_015, HTTP_CONFLICT, mapOf("submittedCount" to submittedCount.toLong()), correlationId)

    fun relayed(
        refusal: OwnerRefusal,
        correlationId: String,
    ): StoredResponse =
        stored(
            Problems.renderRelayed(
                RelayedRefusal(
                    status = refusal.status,
                    code = refusal.code,
                    title = refusal.title,
                    severity = refusal.severity,
                    disposition = refusal.disposition,
                    remediationOwner = refusal.remediationOwner,
                    detail = refusal.detail,
                ),
                correlationId,
            ),
        )

    fun unavailable(correlationId: String): StoredResponse =
        stored(Problems.render(ClosedErrorCode.SERVICE_NOT_READY, correlationId))

    private fun catalogue(
        row: ErrorCode,
        status: Int,
        extensions: Map<String, Long>,
        correlationId: String,
    ): StoredResponse =
        stored(
            Problems.renderRelayed(
                RelayedRefusal(
                    status = status,
                    code = row.code,
                    title = row.condition,
                    severity = row.severity.name,
                    disposition = row.disposition?.name,
                    remediationOwner = row.owner,
                    extensions = extensions,
                ),
                correlationId,
            ),
        )

    /** The refusal of an outcome, or null for the one that is no refusal (Resolved). */
    fun refusal(
        outcome: ResolveGroupOutcome,
        correlationId: String,
    ): StoredResponse? =
        when (outcome) {
            is ResolveGroupOutcome.Resolved -> null
            is ResolveGroupOutcome.GroupSubmitted -> groupSubmitted(outcome.submittedCount, correlationId)
            ResolveGroupOutcome.TooMany -> tooMany(correlationId)
            is ResolveGroupOutcome.Invalid -> contractViolation(outcome.reason, correlationId)
            ResolveGroupOutcome.Forbidden -> accessDenied(correlationId)
            is ResolveGroupOutcome.Relayed -> relayed(outcome.refusal, correlationId)
            is ResolveGroupOutcome.Unavailable -> unavailable(correlationId)
        }

    private fun stored(response: ProblemResponse) = StoredResponse(response.status, response.body)

    private companion object {
        const val HTTP_PAYLOAD_TOO_LARGE = 413
        const val HTTP_CONFLICT = 409
    }
}
