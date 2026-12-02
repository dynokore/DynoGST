package com.dynokore.gst.reconciliation.adapters.http

import com.dynokore.gst.reconciliation.application.returns.StoredReturn
import com.dynokore.gst.reconciliation.application.returns.UploadGstReturn
import com.dynokore.gst.reconciliation.application.returns.UploadResult
import com.dynokore.gst.reconciliation.contract.api.ReturnsApi
import com.dynokore.gst.reconciliation.contract.model.ErrorEnvelope
import com.dynokore.gst.reconciliation.contract.model.GstReturnRecord
import com.dynokore.gst.reconciliation.contract.model.UploadGstReturnRequest
import com.dynokore.gst.reconciliation.domain.returns.RefusalReason
import com.dynokore.gst.reconciliation.domain.returns.ReturnForm
import com.dynokore.gst.reconciliation.domain.returns.ReturnUpload
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.identity.MachineTokenFilter
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.time.ZoneOffset
import java.util.UUID

/**
 * The filed-return intake operations of the reconciliation contract (TPL-08). `uploadGstReturn` is implemented
 * (INV-T-24367, INV-REQ-653); every other operation answers 501 until the task named for it in `operations.tsv`
 * overrides its method: the generated interface's default is NOT_IMPLEMENTED.
 *
 * The acting user ID is the actor the platform bound with the tenant of the verified principal
 * ([TenantContext.currentActor], the `sub` of the token), never a role and never the free-text preparer. Who may
 * upload is decided here, per request, on the entity of the path (INV-T-29698, INV-AC-29695): the principal is the
 * verified MACHINE [Principal] of [MachineTokenFilter.PRINCIPAL_ATTRIBUTE]; without it the answer is 401 with no
 * decision (a bound end-user principal is never a fallback). Then exactly one decision of
 * [UPLOAD_GST_RETURN_PERMISSION] on the path entity, before the transaction and the use case; a refusal is 403 through
 * the standard error envelope. Deny by default (OWASP ASVS V4.1, V4.2; NIST SP 800-53 AC-3).
 *
 * A created or replayed upload writes one audit entry in the transaction of the use case (INV-T-30199, INV-REQ-2588):
 * a failed write propagates, so nothing commits. A refused or failed call writes one `uploadGstReturn.refused` entry
 * (INV-T-30376), see [recordRefused].
 */
@RestController
open class ReturnsController(
    private val upload: UploadGstReturn,
    private val transactions: TransactionRunner,
    private val tenants: TenantContext,
    private val readAuthority: ReconciliationReadAuthority,
    private val requests: ObjectProvider<HttpServletRequest>,
    private val audit: AuditWriter,
) : ReturnsApi {
    @Suppress("TooGenericExceptionCaught") // any failure of the block is audited and rethrown unchanged
    override fun uploadGstReturn(
        entityRef: String,
        periodRef: String,
        uploadGstReturnRequest: UploadGstReturnRequest,
    ): ResponseEntity<GstReturnRecord> {
        refusalOf(entityRef)?.let { return it }
        val tenantId = tenants.current()
        val tenant = tenantId.toString()
        val actor = checkNotNull(tenants.currentActor()?.takeIf { it.isNotBlank() }) { "no acting user is bound" }
        val request = uploadGstReturnRequest
        val call = RefusedCall(tenantId, actor, entityRef, periodRef, request.version)
        val result =
            try {
                runUpload(call, tenant, request)
            } catch (failure: Exception) {
                val reason = failure.javaClass.simpleName
                recordRefused(call, reason, failure)
                throw failure
            }
        if (result is UploadResult.Refused) {
            val reason = refusalCode(result.reason)
            recordRefused(call, reason, null)
        }
        return when (result) {
            is UploadResult.Created -> {
                ResponseEntity.status(HttpStatus.CREATED).body(record(entityRef, periodRef, result.stored))
            }

            is UploadResult.Replayed -> {
                ResponseEntity.ok(record(entityRef, periodRef, result.stored))
            }

            is UploadResult.Refused -> {
                refusal(result.reason)
            }
        }
    }

    private fun runUpload(
        call: RefusedCall,
        tenant: String,
        request: UploadGstReturnRequest,
    ): UploadResult =
        transactions.inTransaction {
            upload
                .execute(
                    tenant = tenant,
                    entityRef = call.entityRef,
                    periodRef = call.periodRef,
                    upload = returnUpload(request),
                    boxes = request.boxes.associate { it.box to it.amount },
                    filingReference = request.filingReference,
                    preparer = request.preparer,
                    uploadedBy = call.actor,
                ).also { outcome ->
                    uploadAuditEntry(call.actor, call.entityRef, call.periodRef, outcome)?.let {
                        audit.record(
                            it,
                            auditContext(call.tenantId, call.entityRef, "${call.entityRef}:${call.periodRef}"),
                        )
                    }
                }
        }

    /**
     * The `uploadGstReturn.refused` entry of a refused or failed call (INV-T-30376, INV-REQ-587; NIST SP 800-53 AU-2,
     * AU-12), in a transaction of its own after the refused work has ended, so a rollback never takes it. The reason is
     * the code the controller answers, or the simple class name of the exception, never its message. A failed write
     * propagates, so the call does not succeed; the exception that caused the refusal stays as suppressed.
     */
    @Suppress("TooGenericExceptionCaught") // a failed write of any kind fails the call
    private fun recordRefused(
        call: RefusedCall,
        reason: String,
        cause: Exception?,
    ) {
        try {
            transactions.inTransaction {
                audit.record(
                    AuditEntry(
                        call.actor,
                        "uploadGstReturn.refused",
                        uploadAuditScope(call.entityRef, call.periodRef, call.version),
                        reason,
                        null,
                    ),
                    auditContext(call.tenantId, call.entityRef, "${call.entityRef}:${call.periodRef}"),
                )
            }
        } catch (writeFailure: Exception) {
            cause?.let { writeFailure.addSuppressed(it) }
            throw writeFailure
        }
    }

    private class RefusedCall(
        val tenantId: TenantId,
        val actor: String,
        val entityRef: String,
        val periodRef: String,
        val version: Int,
    )

    private fun refusalCode(reason: RefusalReason): String =
        when (reason) {
            RefusalReason.MISSING_FILING_ACKNOWLEDGEMENT -> MISSING_ACKNOWLEDGEMENT_CODE
            RefusalReason.VERSION_LOWER_THAN_RECORDED -> ClosedErrorCode.STALE_AGGREGATE.code
        }

    /** The answer of a request that is not allowed to upload on [entityRef], or null after exactly one allow. */
    private fun refusalOf(entityRef: String): ResponseEntity<GstReturnRecord>? {
        val principal =
            (requests.getObject().getAttribute(MachineTokenFilter.PRINCIPAL_ATTRIBUTE) as? Principal)
                ?.takeIf { it.kind == PrincipalKind.MACHINE }
        return when {
            principal == null -> exportRefusal(ExportRefusal.UNAUTHENTICATED)

            !readAuthority.decide(
                principal,
                UPLOAD_GST_RETURN_PERMISSION,
                entityRef,
            ) -> exportRefusal(ExportRefusal.ACCESS_DENIED)

            else -> null
        }
    }

    private fun returnUpload(request: UploadGstReturnRequest) =
        ReturnUpload(
            version = request.version,
            form = ReturnForm.valueOf(request.formType.value),
            filedAt = request.filedAt.toInstant(),
            filingAcknowledgement = request.filingAcknowledgement,
            amends = request.amends,
        )

    private fun record(
        entityRef: String,
        periodRef: String,
        stored: StoredReturn,
    ) = GstReturnRecord(
        entityRef = entityRef,
        periodRef = periodRef,
        version = stored.recorded.version,
        form = GstReturnRecord.Form.forValue(stored.recorded.form.value),
        filedAt = stored.recorded.filedAt.atOffset(ZoneOffset.UTC),
        recordedAt = stored.recordedAt.atOffset(ZoneOffset.UTC),
        formType = GstReturnRecord.FormType.forValue(stored.recorded.form.value),
        filingReference = stored.filingReference,
        preparer = stored.preparer,
        amends = stored.recorded.amends,
    )

    /**
     * A refusal is a client error, never a 5xx: PER-014 is the 422 of the contract (BLOCK, MANUAL, Tax operations); a
     * version lower than a recorded one is a stale write (optimistic concurrency), RFC 9110 409 with the catalogue code
     * SRT-008, through the contract `default` response.
     * The body of an error response is the envelope; the generated signature names the success type only.
     */
    @Suppress("UNCHECKED_CAST")
    private fun refusal(reason: RefusalReason): ResponseEntity<GstReturnRecord> {
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: "http:${UUID.randomUUID()}"
        val envelope =
            when (reason) {
                RefusalReason.MISSING_FILING_ACKNOWLEDGEMENT -> {
                    ErrorEnvelope(
                        type = URI.create(Problems.typeOf(MISSING_ACKNOWLEDGEMENT_CODE)),
                        title = "Filing acknowledgement missing",
                        status = UNPROCESSABLE,
                        code = MISSING_ACKNOWLEDGEMENT_CODE,
                        correlationId = correlation,
                        detail = "The upload carries no filing acknowledgement; nothing is recorded.",
                        severity = ErrorEnvelope.Severity.BLOCK,
                        disposition = "MANUAL",
                        remediationOwner = "Tax operations",
                    )
                }

                RefusalReason.VERSION_LOWER_THAN_RECORDED -> {
                    val closed = ClosedErrorCode.STALE_AGGREGATE
                    ErrorEnvelope(
                        type = URI.create(Problems.typeOf(closed.code)),
                        title = closed.title,
                        status = closed.httpStatus,
                        code = closed.code,
                        correlationId = correlation,
                        detail = "A higher version of this return is already recorded; nothing is recorded.",
                        severity = ErrorEnvelope.Severity.BLOCK,
                        disposition = closed.disposition,
                        remediationOwner = closed.remediationOwner,
                    )
                }
            }
        return ResponseEntity
            .status(envelope.status)
            .header(HttpHeaders.CONTENT_TYPE, Problems.CONTENT_TYPE)
            .body(envelope) as ResponseEntity<GstReturnRecord>
    }

    private companion object {
        const val MISSING_ACKNOWLEDGEMENT_CODE = "PER-014"
        const val UNPROCESSABLE = 422
    }
}

/** The permission key the contract names for `uploadGstReturn` (x-principal `filing-workflow`, scope entity+period). */
const val UPLOAD_GST_RETURN_PERMISSION = "machine.gst-return-figures.upload"
