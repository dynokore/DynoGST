package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptions
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptionsQuery
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptionsResult
import com.dynokore.gst.consoleBff.application.exceptions.QueuedException
import com.dynokore.gst.consoleBff.application.override.OverrideException
import com.dynokore.gst.consoleBff.application.override.OverrideOutcome
import com.dynokore.gst.consoleBff.application.override.PreviewApprovalKind
import com.dynokore.gst.consoleBff.application.override.PreviewDecision
import com.dynokore.gst.consoleBff.application.override.PreviewOutcome
import com.dynokore.gst.consoleBff.application.override.PreviewOverride
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroupOutcome
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolvedIdentifier
import com.dynokore.gst.consoleBff.contract.api.ExceptionsApi
import com.dynokore.gst.consoleBff.contract.model.ExceptionPage
import com.dynokore.gst.consoleBff.contract.model.OverridePreview
import com.dynokore.gst.consoleBff.contract.model.OverridePreviewApprovalRule
import com.dynokore.gst.consoleBff.contract.model.OverridePreviewRequesterAuthority
import com.dynokore.gst.consoleBff.contract.model.OverrideRequest
import com.dynokore.gst.consoleBff.contract.model.OverrideResult
import com.dynokore.gst.consoleBff.contract.model.PendingOverride
import com.dynokore.gst.consoleBff.contract.model.ResolveGroupRequest
import com.dynokore.gst.consoleBff.contract.model.ResolveGroupResult
import com.dynokore.gst.consoleBff.domain.badge.ItemState
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.http.StoredResponse
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.gst.consoleBff.contract.model.Exception as ExceptionItem

private fun ResolveGroupRequest.toUseCase() =
    com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroupRequest(
        errorCode = errorCode,
        counterpartyRef = counterpartyRef,
        docUuids = docUuids.map { it.toString() },
        resolvedIdentifiers = resolvedIdentifiers.map { ResolvedIdentifier(it.scheme, it.value) },
        evidenceRef = evidenceRef,
    )

/** A refusal carrying its closed problem answer; [ExceptionsProblemAdvice] writes it. */
class ExceptionsRefusal(
    val answer: StoredResponse,
) : RuntimeException(null, null, false, false)

/**
 * GET /v1/exceptions (INV-REQ-940): the page of [ListExceptions] with the stored members only. The route is
 * authorised by the read filter on `exception.view`; the entity scope is decided in the use case per request
 * (INV-Q-10027). A member the stored row does not hold is omitted, never guessed.
 */
@RestController
@Suppress("TooManyFunctions") // one generated interface of the tag, one method per operation plus the handlers
open class ExceptionsController(
    private val listExceptions: ListExceptions,
    private val overrideException: OverrideException,
    private val overrides: OverridesProblemMapper,
    private val previewOverride: PreviewOverride,
    private val resolveGroup: ResolveGroup,
    private val resolveGroupProblems: ResolveGroupProblemMapper,
) : ExceptionsApi {
    override fun getExceptions(
        entityRef: String?,
        state: String?,
        deferred: Boolean,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<ExceptionPage> {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
        val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
        val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
        if (principal == null || tenant == null) refuse(Problems.unauthenticated(correlation()))
        val itemState = state?.let { stateOf(it) }
        val query = ListExceptionsQuery(tenant, principal, entityRef, itemState, deferred, limit, cursor)
        return when (val result = listExceptions.list(query)) {
            is ListExceptionsResult.Listed -> {
                ResponseEntity.ok(ExceptionPage(result.items.map(::toItem), result.nextCursor))
            }

            is ListExceptionsResult.OutOfScope -> {
                refuse(Problems.accessDenied(correlation()))
            }

            ListExceptionsResult.BadCursor -> {
                refuse(Problems.contractViolation("cursor is not valid", correlation()))
            }

            ListExceptionsResult.BadLimit -> {
                refuse(Problems.contractViolation("limit is out of bounds", correlation()))
            }
        }
    }

    /**
     * overrideException (INV-REQ-500): routes through [OverrideException], which decides `validation.override` per
     * request (INV-Q-10027); no role is compared. The exception row is never written here: it moves to OVERRIDDEN only
     * from the owning service's event (single writer per state).
     */
    override fun overrideException(
        id: UUID,
        overrideRequest: OverrideRequest,
    ): ResponseEntity<OverrideResult> {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
        val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
        val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
        if (principal == null || tenant == null) refuse(Problems.unauthenticated(correlation()))
        val reason = overrideRequest.reason
        if (reason.isBlank()) refuse(overrides.contractViolation("reason is required", correlation()))
        return respond(overrideException.execute(tenant, principal, id.toString(), reason), id, reason)
    }

    /**
     * getOverridePreview (INV-REQ-943): read-only, through [PreviewOverride]; the entity scope of `validation.override`
     * is decided there per request (INV-Q-10027). Nothing is written.
     */
    override fun getOverridePreview(id: UUID): ResponseEntity<OverridePreview> {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
        val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
        val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
        if (principal == null || tenant == null) refuse(Problems.unauthenticated(correlation()))
        return when (val outcome = previewOverride.preview(tenant, principal, id.toString())) {
            is PreviewOutcome.Previewed -> ResponseEntity.ok(previewed(outcome))
            PreviewOutcome.NotFound -> refuse(overrides.notFound(correlation()))
            PreviewOutcome.Forbidden -> refuse(overrides.accessDenied(correlation()))
            PreviewOutcome.NotPreviewable -> refuse(overrides.notOffered(correlation()))
            is PreviewOutcome.Relayed -> refuse(overrides.relayed(outcome.refusal, correlation()))
            is PreviewOutcome.Unavailable -> refuse(overrides.unavailable(correlation()))
        }
    }

    /**
     * resolveGroup (INV-REQ-941, INV-REQ-959): routes through [ResolveGroup]; the entity of the path and the
     * principal and tenant of the request attributes reach the use case, never the body. The header is read as
     * received and checked as 8-4-4-4-12 hexadecimal text before anything else (the converter of the generated
     * UUID parameter accepts shorter texts such as `1-1-1-1-1`). The correlation id is that of the request.
     */
    override fun resolveGroup(
        entityRef: String,
        idempotencyKey: UUID,
        resolveGroupRequest: ResolveGroupRequest,
    ): ResponseEntity<ResolveGroupResult> {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
        val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
        val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
        if (principal == null || tenant == null) refuse(Problems.unauthenticated(correlation()))
        val key = request.getHeader(IDEMPOTENCY_KEY)
        if (key == null || !UUID_TEXT.matches(key)) {
            refuse(resolveGroupProblems.contractViolation("$IDEMPOTENCY_KEY must be a UUID", correlation()))
        }
        val outcome = resolveGroup.execute(tenant, principal, entityRef, key, resolveGroupRequest.toUseCase())
        resolveGroupProblems.refusal(outcome, correlation())?.let { refuse(it) }
        val resolved = outcome as ResolveGroupOutcome.Resolved
        return ResponseEntity.ok(ResolveGroupResult(resolved.resolvedCount, resolved.unchangedCount))
    }

    /**
     * An Idempotency-Key header that is absent or that the UUID converter refuses is SRT-001, no use case. Only the
     * header of resolveGroup is claimed here; any other parameter keeps the framework answer.
     */
    @ExceptionHandler(MissingRequestHeaderException::class, MethodArgumentTypeMismatchException::class)
    fun unreadableHeader(failure: Exception): ResponseEntity<String> {
        val header =
            when (failure) {
                is MissingRequestHeaderException -> failure.headerName == IDEMPOTENCY_KEY
                is MethodArgumentTypeMismatchException -> failure.name == IDEMPOTENCY_KEY
                else -> false
            }
        if (!header) throw failure
        val answer = resolveGroupProblems.contractViolation("$IDEMPOTENCY_KEY must be a UUID", correlation())
        return ResponseEntity.status(answer.status).header("Content-Type", Problems.CONTENT_TYPE).body(answer.body)
    }

    private fun previewed(outcome: PreviewOutcome.Previewed): OverridePreview {
        val version = outcome.docVersion
        // An exact Int check: a version outside the Int range is the closed 503, never a truncated value.
        if (version.toInt().toLong() != version) refuse(overrides.unavailable(correlation()))
        val docUuid = runCatching { UUID.fromString(outcome.docUuid) }.getOrNull()
        val exceptionId = runCatching { UUID.fromString(outcome.exceptionId) }.getOrNull()
        if (docUuid == null || exceptionId == null) refuse(overrides.unavailable(correlation()))
        return OverridePreview(
            exceptionId = exceptionId,
            docUuid = docUuid,
            docVersion = version.toInt(),
            code = outcome.code,
            requesterAuthority =
                OverridePreviewRequesterAuthority(
                    permissionKey = outcome.permissionKey,
                    decision =
                        when (outcome.decision) {
                            PreviewDecision.ALLOW -> OverridePreviewRequesterAuthority.Decision.ALLOW
                        },
                ),
            approvalRule =
                OverridePreviewApprovalRule(
                    kind =
                        when (outcome.approvalKind) {
                            PreviewApprovalKind.ONE_APPROVER -> OverridePreviewApprovalRule.Kind.ONE_APPROVER
                        },
                ),
            willTransmit = outcome.willTransmit,
            residualRisk = outcome.residualRisk,
        )
    }

    private fun respond(
        outcome: OverrideOutcome,
        id: UUID,
        reason: String,
    ): ResponseEntity<OverrideResult> =
        when (outcome) {
            is OverrideOutcome.Overridden -> {
                ResponseEntity.ok(
                    OverrideResult(
                        exceptionId = id,
                        state = OverrideResult.State.forValue("OVERRIDDEN"),
                        reason = reason,
                        overriddenAt = outcome.overriddenAt.atOffset(ZoneOffset.UTC),
                    ),
                )
            }

            is OverrideOutcome.PendingApproval -> {
                accepted(
                    PendingOverride(
                        exceptionId = id,
                        reason = reason,
                        requestedAt = outcome.requestedAt.atOffset(ZoneOffset.UTC),
                        status = PendingOverride.Status.forValue("PENDING"),
                    ),
                )
            }

            is OverrideOutcome.Relayed -> {
                refuse(overrides.relayed(outcome.refusal, correlation()))
            }

            OverrideOutcome.NotFound -> {
                refuse(overrides.notFound(correlation()))
            }

            OverrideOutcome.Forbidden -> {
                refuse(overrides.accessDenied(correlation()))
            }

            is OverrideOutcome.Unavailable -> {
                refuse(overrides.unavailable(correlation()))
            }
        }

    /** The generated signature names the 200 body only; the 202 body is another schema, so the type is erased here. */
    @Suppress("UNCHECKED_CAST")
    private fun accepted(body: PendingOverride): ResponseEntity<OverrideResult> =
        ResponseEntity.status(HttpStatus.ACCEPTED).body(body) as ResponseEntity<OverrideResult>

    /** A body the model cannot read or bounds (no reason, wrong type, over 500 characters): SRT-001, no use case. */
    @ExceptionHandler(HttpMessageNotReadableException::class, MethodArgumentNotValidException::class)
    fun unreadableBody(): ResponseEntity<String> {
        val answer = overrides.contractViolation("the request body is not valid", correlation())
        return ResponseEntity.status(answer.status).header("Content-Type", Problems.CONTENT_TYPE).body(answer.body)
    }

    private fun refuse(answer: StoredResponse): Nothing = throw ExceptionsRefusal(answer)

    private fun stateOf(wire: String): ItemState =
        when (wire) {
            "OPEN" -> ItemState.OPEN
            "RESOLVED" -> ItemState.RESOLVED
            "OVERRIDDEN" -> ItemState.OVERRIDDEN
            else -> refuse(Problems.contractViolation("state is not a known value", correlation()))
        }

    private fun toItem(queued: QueuedException): ExceptionItem {
        val row = queued.row
        return ExceptionItem(
            exceptionId = row.exceptionId,
            entityRef = row.entityRef,
            code = row.code,
            state = ExceptionItem.State.forValue(row.state.name),
            raisedAt = row.raisedAt.atOffset(ZoneOffset.UTC),
            remediationOwner = row.remediationOwner,
            disposition = row.disposition,
            periodRef = row.periodRef.takeIf { it.isNotEmpty() },
            dueDate = queued.dueDate,
        )
    }

    private companion object {
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
        val UUID_TEXT = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }

    private fun correlation(): String = CorrelationContext.currentCorrelationId()?.value ?: "http:${UUID.randomUUID()}"
}
