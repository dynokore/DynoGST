package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.override.OwnerReply
import com.dynokore.gst.consoleBff.application.promotion.PromotionDiff
import com.dynokore.gst.consoleBff.application.promotion.PromotionDiffResult
import com.dynokore.gst.consoleBff.contract.api.ConfigurationApi
import com.dynokore.gst.consoleBff.contract.model.ConfigurationChange
import com.dynokore.gst.consoleBff.contract.model.ConfigurationDiff
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.http.StoredResponse
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.method.annotation.HandlerMethodValidationException
import java.util.UUID

/**
 * GET /bff/configuration-bundles/{bundleId}/promotion-diff (INV-REQ-1128): the diff of one domain of a bundle
 * against production, computed by the owning service, with the approval path that remains. The read filter decides
 * the permission key of the requested domain before this class runs (INV-Q-10027); nothing is decided again here
 * and no role is read. Nothing is stored. An owner's refusal is relayed with its envelope and an unavailable owner
 * is the closed 503 (OWASP ASVS V4.1.1: fail closed, never an empty diff). `promoteConfiguration` keeps the
 * generated 501.
 */
@RestController
open class ConfigurationController(
    private val promotionDiff: PromotionDiff,
    private val problems: OverridesProblemMapper,
) : ConfigurationApi {
    override fun previewConfigurationPromotion(
        bundleId: String,
        domain: String,
    ): ResponseEntity<ConfigurationDiff> =
        if (!identified()) {
            refused(problems.unauthenticated(correlation()))
        } else {
            when (val result = promotionDiff.diff(bundleId, domain)) {
                is PromotionDiffResult.Diff -> {
                    // a change kind the contract does not carry is answered like an unavailable owner, never guessed
                    contractDiff(result)?.let { ResponseEntity.ok(it) } ?: refused(problems.unavailable(correlation()))
                }

                is PromotionDiffResult.UnknownDomain -> {
                    refused(problems.contractViolation("domain is not a promotable domain", correlation()))
                }

                is PromotionDiffResult.OwnerFailed -> {
                    when (val failure = result.failure) {
                        is OwnerReply.Refused -> refused(problems.relayed(failure.refusal, correlation()))

                        // an Ok is no failure and cannot occur here; it is never answered as a success
                        is OwnerReply.Unavailable, is OwnerReply.Ok -> refused(problems.unavailable(correlation()))
                    }
                }
            }
        }

    /** A parameter the contract bounds (over 64 characters) fails the generated validation. */
    @ExceptionHandler(HandlerMethodValidationException::class)
    fun invalidParameter(): ResponseEntity<String> =
        write(Problems.contractViolation("a request parameter is out of bounds", correlation()))

    /** jakarta's ConstraintViolationException is matched by class name (no compile dependency on it). */
    @ExceptionHandler(RuntimeException::class)
    fun constraintViolation(failure: RuntimeException): ResponseEntity<String> {
        if (failure.javaClass.name != CONSTRAINT_VIOLATION) throw failure
        return invalidParameter()
    }

    private fun contractDiff(result: PromotionDiffResult.Diff): ConfigurationDiff? {
        val diff = result.diff
        val approval = ConfigurationDiff.ApprovalPath.entries.first { it.value == diff.approvalPath.name }
        val changes =
            diff.changes.map { owned ->
                val kind = ConfigurationChange.Change.entries.firstOrNull { it.value == owned.change } ?: return null
                ConfigurationChange(
                    path = owned.path,
                    change = kind,
                    current = owned.current,
                    proposed = owned.proposed,
                )
            }
        return ConfigurationDiff(diff.bundleId, diff.domain, changes, approval)
    }

    /** The generated signature names the 200 body only; the problem body is a string, so the type is erased here. */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> refused(answer: StoredResponse): ResponseEntity<T> = write(answer) as ResponseEntity<T>

    private fun write(answer: StoredResponse): ResponseEntity<String> =
        ResponseEntity
            .status(answer.status)
            .header("Content-Type", Problems.CONTENT_TYPE)
            .body(answer.body)

    private fun correlation(): String = CorrelationContext.currentCorrelationId()?.value ?: "http:${UUID.randomUUID()}"

    private companion object {
        const val CONSTRAINT_VIOLATION = "jakarta.validation.ConstraintViolationException"
    }
}

/** True when the session filter set both the principal and the tenant of the request being served. */
private fun identified(): Boolean {
    val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
    val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
    val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
    return principal != null && tenant != null
}
