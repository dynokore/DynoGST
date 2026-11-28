package com.dynokore.gst.transport.adapters.http

import com.dynokore.gst.transport.application.DocUuidRecordedUnderOtherEntity
import com.dynokore.gst.transport.application.InvalidPackage
import com.dynokore.gst.transport.application.PackageInFlight
import com.dynokore.gst.transport.application.PackageMember
import com.dynokore.gst.transport.application.PackageRefReused
import com.dynokore.gst.transport.application.SubmitPackage
import com.dynokore.gst.transport.application.SubmitPayload
import com.dynokore.gst.transport.contract.api.DespatchApi
import com.dynokore.gst.transport.contract.model.Acknowledgement
import com.dynokore.gst.transport.contract.model.PackageOutcome
import com.dynokore.gst.transport.contract.model.PackageOutcomeMembersInner
import com.dynokore.gst.transport.contract.model.SubmitPackageRequest
import com.dynokore.gst.transport.contract.model.SubmitPayloadRequest
import com.dynokore.gst.transport.contract.model.TransportOutcomeReasonsInner
import com.dynokore.gst.transport.domain.DocRef
import com.dynokore.gst.transport.domain.EntityRef
import com.dynokore.gst.transport.domain.TransportOutcome
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.identity.TokenIssuerUnavailableException
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.gst.transport.application.PackageOutcome as SubmittedPackage
import com.dynokore.gst.transport.contract.model.TransportOutcome as TransportOutcomeBody

/**
 * The `despatch` operations of the transport contract (TPL-08): submitPayload, submitPackage and sendNetworkDocument.
 * `submitPayload` (INV-T-4981) and `submitPackage` (INV-T-24970) are implemented here; `sendNetworkDocument` answers
 * 501 until the task named for it in `operations.tsv` overrides its method: the generated interface's default is
 * NOT_IMPLEMENTED.
 *
 * Both (INV-Q-8339 D, INV-Q-8387; API-24, API-25): a machine-to-machine call, so no authorisation decision
 * is asked and no entity set is read. The calling service is checked before this method runs, by the runtime's
 * `SyncEdgeCallerFilter` from the `x-sync-edge` of the contract (403 SRT-004, nothing stored); the workload credential
 * by `WorkloadTokenAuthenticationFilter` (401). Here only the tenant of the token is required: the request reads and
 * writes under it alone. A Doc UUID already recorded under another entity is 404 SRT-005.
 *
 * submitPackage (INV-REQ-424, INV-REQ-553) answers one outcome for every member. An invalid package is 400 SRT-001, a
 * reused packageRef with other content 422 SRT-009 and a packageRef in flight 409 SRT-007. As for `submitPayload`, an
 * entity with no adapter assigned and an adapter that cannot send are not the caller's refusals and are not mapped
 * here. The use case commits its records before it sends, so no transaction wraps it.
 */
@RestController
open class DespatchController(
    private val submit: SubmitPayload,
    private val packages: SubmitPackage,
    private val principals: ObjectProvider<EndUserPrincipalResolver>,
    private val scope: TenantScope,
    private val token: CallerToken,
) : DespatchApi {
    override fun submitPayload(
        idempotencyKey: UUID,
        submitPayloadRequest: SubmitPayloadRequest,
    ): ResponseEntity<TransportOutcomeBody> {
        val principal = caller()
        val entity = EntityRef(submitPayloadRequest.entityRef)
        val tenant = principal.tenant ?: throw denied()
        val doc = DocRef(submitPayloadRequest.docUuid, submitPayloadRequest.version)
        val payload = String(submitPayloadRequest.payload, StandardCharsets.UTF_8)
        val (outcome, receivedAt) =
            scope.bind(tenant, principal.actor) {
                val result =
                    try {
                        submit.submit(entity, doc, payload)
                    } catch (_: DocUuidRecordedUnderOtherEntity) {
                        throw ApiRefusal(ClosedErrorCode.NOT_FOUND)
                    }
                result to (result as? TransportOutcome.Accepted)?.let { submit.receivedAt(doc) }
            }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body(doc, outcome, receivedAt))
    }

    override fun submitPackage(
        idempotencyKey: UUID,
        submitPackageRequest: SubmitPackageRequest,
    ): ResponseEntity<PackageOutcome> {
        val principal = caller()
        val tenant = principal.tenant ?: throw denied()
        val ref = submitPackageRequest.packageRef
        val members =
            submitPackageRequest.members.map {
                PackageMember(DocRef(it.docUuid, it.version), it.payload, it.sizeBytes.toLong())
            }
        val result =
            scope.bind(tenant, principal.actor) {
                refusingPackage {
                    packages.submit(
                        ref,
                        EntityRef(submitPackageRequest.entityRef),
                        submitPackageRequest.documentTypeCode,
                        members,
                    )
                }
            }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(packageBody(ref, result))
    }

    private fun <T> refusingPackage(block: () -> T): T =
        try {
            block()
        } catch (_: InvalidPackage) {
            throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        } catch (_: DocUuidRecordedUnderOtherEntity) {
            throw ApiRefusal(ClosedErrorCode.NOT_FOUND)
        } catch (_: PackageRefReused) {
            throw ApiRefusal(ClosedErrorCode.DIFFERENT_REQUEST)
        } catch (_: PackageInFlight) {
            throw ApiRefusal(ClosedErrorCode.IN_FLIGHT)
        }

    private fun packageBody(
        ref: String,
        result: SubmittedPackage,
    ): PackageOutcome =
        PackageOutcome(
            packageRef = ref,
            outcome = PackageOutcome.Outcome.valueOf(result.outcome.kind.name),
            members = result.members.map { PackageOutcomeMembersInner(it.docUuid, it.version) },
            reasons = (result.outcome as? TransportOutcome.Rejected)?.let { reasons(it) },
        )

    private fun reasons(rejected: TransportOutcome.Rejected): List<TransportOutcomeReasonsInner> =
        rejected.reasons.map { TransportOutcomeReasonsInner(it.code, it.message, it.field) }

    private fun caller(): EndUserPrincipal =
        try {
            // a service with no identity provider bound has no resolver: every call is unauthenticated, never open
            principals.getIfAvailable()?.resolve(token.authorization())
        } catch (_: TokenIssuerUnavailableException) {
            throw ApiRefusal(ClosedErrorCode.ISSUER_UNAVAILABLE)
        } ?: throw ApiRefusal(ClosedErrorCode.UNAUTHENTICATED)

    private fun denied() = ApiRefusal(ClosedErrorCode.ACCESS_DENIED)

    private fun body(
        doc: DocRef,
        outcome: TransportOutcome,
        receivedAt: Instant?,
    ): TransportOutcomeBody =
        when (outcome) {
            is TransportOutcome.Accepted -> {
                TransportOutcomeBody(
                    docUuid = doc.docUuid,
                    version = doc.version,
                    outcome = TransportOutcomeBody.Outcome.ACCEPTED,
                    acknowledgement =
                        Acknowledgement(
                            reference = outcome.acknowledgementId,
                            receivedAt = checkNotNull(receivedAt).atOffset(ZoneOffset.UTC),
                        ),
                )
            }

            is TransportOutcome.Rejected -> {
                TransportOutcomeBody(
                    docUuid = doc.docUuid,
                    version = doc.version,
                    outcome = TransportOutcomeBody.Outcome.REJECTED,
                    reasons = reasons(outcome),
                )
            }

            TransportOutcome.TransientFailure -> {
                TransportOutcomeBody(
                    docUuid = doc.docUuid,
                    version = doc.version,
                    outcome = TransportOutcomeBody.Outcome.TRANSIENT_FAILURE,
                )
            }
        }
}
