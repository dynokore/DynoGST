package com.dynokore.gst.evidence.adapters.http

import com.dynokore.gst.evidence.application.migration.ImportPriorEvidence
import com.dynokore.gst.evidence.application.migration.ImportPriorEvidenceCommand
import com.dynokore.gst.evidence.application.migration.ImportResult
import com.dynokore.gst.evidence.application.migration.PRIOR_EVIDENCE_IMPORT_PERMISSION
import com.dynokore.gst.evidence.application.migration.PriorEvidenceAuthorizer
import com.dynokore.gst.evidence.application.migration.PriorSubmissionRecordCommand
import com.dynokore.gst.evidence.contract.api.MigrationApi
import com.dynokore.gst.evidence.contract.model.ImportPriorEvidenceRequest
import com.dynokore.gst.evidence.contract.model.PriorEvidenceImportResult
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.IdempotencyOutcome
import com.dynokore.platform.serviceruntime.http.IdempotencyStore
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.http.StoredResponse
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.ConstraintViolationException
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.MethodParameter
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
import java.lang.reflect.Type
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

/**
 * The one permission decision of a request, handed from the controller to the use case. The controller asks the
 * [PriorEvidenceAuthorizer] bean once, before the idempotent replay; the use case, which authorises before any read,
 * is given [authorizer], which permits only the exact tenant, principal, entity and key that were just permitted, on
 * the same thread and only while [during] runs. Outside it, and for any other question, it refuses (fail closed).
 * So a request holds one decision, and no path reaches the use case without it.
 */
class PermittedPriorEvidenceCall {
    private data class Asked(
        val tenant: TenantId,
        val principal: Principal,
        val entityRef: String,
        val permission: String,
    )

    private val held = ThreadLocal<Asked>()

    /** The authorizer of the use case. */
    val authorizer =
        PriorEvidenceAuthorizer { tenant, principal, entityRef, permission ->
            held.get() == Asked(tenant, principal, entityRef, permission)
        }

    /** Runs [block] holding a decision the caller has already obtained as permitted. */
    fun <T> during(
        tenant: TenantId,
        principal: Principal,
        entityRef: String,
        permission: String,
        block: () -> T,
    ): T {
        held.set(Asked(tenant, principal, entityRef, permission))
        return try {
            block()
        } finally {
            held.remove()
        }
    }
}

/**
 * The migration operations of the evidence contract (TPL-08). An operation answers 501 until the task named for it in
 * `operations.tsv` overrides its method: the generated interface's default is NOT_IMPLEMENTED.
 *
 * importPriorEvidence (INV-REQ-1109): the permission is decided per request on the entity of the path, first, so a
 * replay of an earlier answer never outlives the grant (403 SRT-004, nothing read). The call then runs as
 * `tx.inTransaction { idempotency.once(...) { ImportPriorEvidence } }` (API-15, TPL-04), so the rows, the outbox
 * events and the stored answer commit or roll back together: a fresh key answers 201 (also when nothing was new), a
 * replay 200 with the stored body, another body under the key 422 SRT-009, a key in flight 409 SRT-007. A refusal of
 * the use case is thrown inside the transaction, so nothing of it is stored.
 */
@RestController
@Suppress("LongParameterList") // the use case, its ports and the request context; one controller per tag
open class MigrationController(
    private val importer: ImportPriorEvidence,
    private val authorizer: PriorEvidenceAuthorizer,
    private val permittedCall: PermittedPriorEvidenceCall,
    private val idempotency: IdempotencyStore,
    private val transactions: TransactionRunner,
    private val requests: ObjectProvider<HttpServletRequest>,
    private val mapper: ObjectMapper,
    @Suppress("UnusedPrivateProperty") // the wiring hands the controller the service clock; the use case stamps time
    private val clock: Clock,
) : MigrationApi {
    override fun importPriorEvidence(
        entityRef: String,
        idempotencyKey: UUID,
        importPriorEvidenceRequest: ImportPriorEvidenceRequest,
    ): ResponseEntity<PriorEvidenceImportResult> {
        val caller = caller()
        val tenant = checkNotNull(caller.tenant)
        val principal = Principal(caller.actor, PrincipalKind.HUMAN)
        // the permission first: a replay of an earlier answer never outlives the grant (fail closed)
        requirePermission(tenant, principal, entityRef)
        val command = command(importPriorEvidenceRequest)
        val fingerprint = fingerprint(PATH.replace("{entityRef}", entityRef), importPriorEvidenceRequest)
        val outcome =
            transactions.inTransaction {
                idempotency.once(tenant, caller.actor, idempotencyKey, fingerprint) {
                    val result =
                        permittedCall.during(tenant, principal, entityRef, PRIOR_EVIDENCE_IMPORT_PERMISSION) {
                            importer.execute(tenant, principal, entityRef, command)
                        }
                    stored(result)
                }
            }
        return when (outcome) {
            is IdempotencyOutcome.Fresh -> reply(HttpStatus.CREATED, outcome.response)
            is IdempotencyOutcome.Replay -> reply(HttpStatus.OK, outcome.response)
            IdempotencyOutcome.InFlight -> throw PriorEvidenceRefusal.Closed(ClosedErrorCode.IN_FLIGHT)
            IdempotencyOutcome.DifferentRequest -> throw PriorEvidenceRefusal.Closed(ClosedErrorCode.DIFFERENT_REQUEST)
        }
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // any failure of the decision refuses: fail closed
    private fun requirePermission(
        tenant: TenantId,
        principal: Principal,
        entityRef: String,
    ) {
        val permitted =
            try {
                authorizer.permitted(tenant, principal, entityRef, PRIOR_EVIDENCE_IMPORT_PERMISSION)
            } catch (e: Exception) {
                false
            }
        if (!permitted) throw PriorEvidenceRefusal.Closed(ClosedErrorCode.ACCESS_DENIED)
    }

    private fun command(request: ImportPriorEvidenceRequest) =
        ImportPriorEvidenceCommand(
            request.priorSolution,
            request.records.map {
                PriorSubmissionRecordCommand(
                    it.documentNumber,
                    it.transactionDate,
                    it.acknowledgementRef,
                    it.priorDocUuid,
                )
            },
        )

    /** The answer to store for an import; every refusal is thrown, so the transaction rolls back. */
    private fun stored(result: ImportResult): StoredResponse =
        when (result) {
            is ImportResult.Imported -> {
                val body =
                    PriorEvidenceImportResult(
                        entityRef = result.entityRef,
                        priorSolution = result.priorSolution,
                        importedCount = result.importedCount,
                        alreadyImportedCount = result.alreadyImportedCount,
                        importedAt = result.importedAt.atOffset(ZoneOffset.UTC),
                        importedBy = result.importedBy,
                    )
                StoredResponse(HttpStatus.CREATED.value(), mapper.writeValueAsString(body))
            }

            ImportResult.Conflict -> {
                throw PriorEvidenceRefusal.Conflict()
            }

            is ImportResult.Rejected -> {
                throw PriorEvidenceRefusal.Closed(ClosedErrorCode.CONTRACT_VIOLATION, result.reason)
            }

            ImportResult.Forbidden -> {
                throw PriorEvidenceRefusal.Closed(ClosedErrorCode.ACCESS_DENIED)
            }
        }

    private fun reply(
        status: HttpStatus,
        stored: StoredResponse,
    ): ResponseEntity<PriorEvidenceImportResult> =
        ResponseEntity.status(status).body(mapper.readValue(stored.body, PriorEvidenceImportResult::class.java))

    /** API-15: the fingerprint of the method, path and body; the body is the request as the contract names it. */
    private fun fingerprint(
        path: String,
        request: Any,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("POST $path\n".toByteArray(StandardCharsets.UTF_8))
        digest.update(mapper.writeValueAsBytes(request))
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun caller(): EndUserPrincipal {
        val caller =
            requests.getObject().getAttribute(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE) as? EndUserPrincipal
        return caller?.takeIf { it.tenant != null }
            ?: throw PriorEvidenceRefusal.Closed(ClosedErrorCode.UNAUTHENTICATED)
    }

    private companion object {
        const val PATH = "/internal/v1/evidence/entities/{entityRef}/prior-evidence"
    }
}

/** A refused import. */
sealed class PriorEvidenceRefusal(
    message: String,
) : RuntimeException(message) {
    /** One closed service-runtime case. */
    class Closed(
        val code: ClosedErrorCode,
        val detail: String? = null,
    ) : PriorEvidenceRefusal(code.code)

    /** A record already imported with another acknowledgementRef; the contract names it by status only. */
    class Conflict : PriorEvidenceRefusal("conflicting record")
}

/**
 * ARC-19, CS-14: the one place a refusal of importPriorEvidence becomes the API-20 envelope. The 409 of a conflicting
 * record has no catalogue code (`x-error-codes: []`), so its body carries `type` `about:blank` and no `code`. A
 * detail is fixed text and never a value the caller sent.
 */
@RestControllerAdvice(assignableTypes = [MigrationController::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class PriorEvidenceRefusalAdvice(
    private val mapper: ObjectMapper,
) {
    @ExceptionHandler(PriorEvidenceRefusal.Closed::class)
    fun refuse(refusal: PriorEvidenceRefusal.Closed): ResponseEntity<String> = closed(refusal.code, refusal.detail)

    @ExceptionHandler(PriorEvidenceRefusal.Conflict::class)
    fun conflict(): ResponseEntity<String> {
        val status = HttpStatus.CONFLICT
        val body = mapper.createObjectNode()
        body.put("type", "about:blank")
        body.put("title", status.reasonPhrase)
        body.put("status", status.value())
        body.put("detail", "A record is already imported with another acknowledgementRef; nothing was stored")
        body.put("correlationId", correlation())
        return ResponseEntity
            .status(status)
            .header(HttpHeaders.CONTENT_TYPE, Problems.CONTENT_TYPE)
            .body(mapper.writeValueAsString(body))
    }

    @ExceptionHandler(MissingRequestHeaderException::class)
    fun missingHeader(e: MissingRequestHeaderException): ResponseEntity<String> =
        if (e.headerName == IDEMPOTENCY_KEY) {
            closed(ClosedErrorCode.IDEMPOTENCY_KEY_INVALID, "Idempotency-Key is required")
        } else {
            closed(ClosedErrorCode.CONTRACT_VIOLATION, "a request header is missing")
        }

    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun wrongType(e: MethodArgumentTypeMismatchException): ResponseEntity<String> =
        if (e.name == IDEMPOTENCY_KEY_PARAMETER || e.name == IDEMPOTENCY_KEY) {
            closed(ClosedErrorCode.IDEMPOTENCY_KEY_INVALID, "Idempotency-Key must be a UUID")
        } else {
            closed(ClosedErrorCode.CONTRACT_VIOLATION, "a request parameter has the wrong type")
        }

    @ExceptionHandler(
        MethodArgumentNotValidException::class,
        HandlerMethodValidationException::class,
        ConstraintViolationException::class,
        HttpMessageNotReadableException::class,
    )
    fun invalid(): ResponseEntity<String> = closed(ClosedErrorCode.CONTRACT_VIOLATION, MISMATCH)

    private fun closed(
        code: ClosedErrorCode,
        detail: String?,
    ): ResponseEntity<String> {
        val problem = Problems.closed(code, correlation(), detail)
        return ResponseEntity
            .status(problem.status)
            .header(HttpHeaders.CONTENT_TYPE, Problems.CONTENT_TYPE)
            .body(problem.body)
    }

    private fun correlation(): String = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()

    private companion object {
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
        const val IDEMPOTENCY_KEY_PARAMETER = "idempotencyKey"
        const val MISMATCH = "the request body does not match the contract"
    }
}

/**
 * `additionalProperties: false` of `ImportPriorEvidenceRequest` and `PriorSubmissionRecord`. The generated model
 * ignores a member it does not know and coerces some values (a date-time to a date, a number to a text), so the body
 * is read once here and compared, at every depth, with what the model serialises back: a member the model does not
 * write, a null, or a value of another JSON type or text is refused as 400 SRT-001 before the use case runs. The known
 * names are those the model serialises back, not a list kept here. A body the model cannot read at all is left to the
 * converter, whose failure is the same 400.
 */
@RestControllerAdvice(assignableTypes = [MigrationController::class])
class PriorEvidenceBodyMembersAdvice(
    private val mapper: ObjectMapper,
) : RequestBodyAdviceAdapter() {
    override fun supports(
        methodParameter: MethodParameter,
        targetType: Type,
        converterType: Class<out HttpMessageConverter<*>>,
    ): Boolean = targetType == ImportPriorEvidenceRequest::class.java

    override fun beforeBodyRead(
        inputMessage: HttpInputMessage,
        parameter: MethodParameter,
        targetType: Type,
        converterType: Class<out HttpMessageConverter<*>>,
    ): HttpInputMessage {
        val bytes = inputMessage.body.readAllBytes()
        val sent = runCatching { mapper.readTree(bytes) }.getOrNull()
        val model = runCatching { mapper.readValue(bytes, ImportPriorEvidenceRequest::class.java) }.getOrNull()
        if (sent != null && model != null && !conforms(sent, mapper.valueToTree(model))) {
            throw PriorEvidenceRefusal.Closed(
                ClosedErrorCode.CONTRACT_VIOLATION,
                "the request body holds an unknown member or a value of the wrong form",
            )
        }
        return object : HttpInputMessage {
            override fun getBody() = ByteArrayInputStream(bytes)

            override fun getHeaders() = inputMessage.headers
        }
    }

    /** Whether [sent] says nothing that [read], the model written back, does not say. */
    private fun conforms(
        sent: JsonNode,
        read: JsonNode?,
    ): Boolean =
        when {
            read == null || sent.isNull || sent.nodeType != read.nodeType -> false
            sent.isObject -> sent.propertyNames().all { conforms(sent.get(it), read.get(it)) }
            sent.isArray -> sent.size() == read.size() && (0 until sent.size()).all { conforms(sent[it], read[it]) }
            else -> sameText(sent, read)
        }

    /** The same value; a UUID may be sent in either case, the model writes it in lower case. */
    private fun sameText(
        sent: JsonNode,
        read: JsonNode,
    ): Boolean {
        if (sent == read) return true
        val written = read.asString()
        return UUID_FORM.matches(written) && sent.asString().equals(written, ignoreCase = true)
    }

    private companion object {
        val UUID_FORM = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
