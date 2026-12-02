package com.dynokore.gst.evidence.adapters.http

import com.dynokore.gst.evidence.application.lookup.AcknowledgementChainLookup
import com.dynokore.gst.evidence.application.lookup.ChainItem
import com.dynokore.gst.evidence.application.lookup.ChainLookupResult
import com.dynokore.gst.evidence.application.lookup.DecisionEntry
import com.dynokore.gst.evidence.application.lookup.DecisionTraceLookup
import com.dynokore.gst.evidence.application.lookup.DecisionTraceResult
import com.dynokore.gst.evidence.application.lookup.ReverseLookup
import com.dynokore.gst.evidence.application.lookup.ReverseLookupFilter
import com.dynokore.gst.evidence.application.lookup.ReverseLookupResult
import com.dynokore.gst.evidence.application.lookup.ReverseLookupRow
import com.dynokore.gst.evidence.application.lookup.TransmittedVersionLookup
import com.dynokore.gst.evidence.application.lookup.TransmittedVersionResult
import com.dynokore.gst.evidence.contract.api.LookupApi
import com.dynokore.gst.evidence.contract.model.ChainReproduction
import com.dynokore.gst.evidence.contract.model.DecisionTraceEntry
import com.dynokore.gst.evidence.contract.model.DecisionTraceInput
import com.dynokore.gst.evidence.contract.model.DecisionTraceView
import com.dynokore.gst.evidence.contract.model.EvidenceChain
import com.dynokore.gst.evidence.contract.model.EvidenceChainItem
import com.dynokore.gst.evidence.contract.model.IntegrityResult
import com.dynokore.gst.evidence.contract.model.PackVersion
import com.dynokore.gst.evidence.contract.model.ReverseLookupItem
import com.dynokore.gst.evidence.contract.model.ReverseLookupPage
import com.dynokore.gst.evidence.contract.model.TransmittedVersion
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.tenancykernel.TenantId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/** A refused lookup call: one closed service-runtime case, rendered once as the API-20 envelope. */
class LookupRefusal(
    val code: ClosedErrorCode,
) : RuntimeException(code.code)

/** A chain whose reproduction cannot be stated from the recorded versions: 409 with the catalogue code [CODE]. */
class ReproductionRefused : RuntimeException(CODE) {
    companion object {
        /** The catalogue code of INV-T-29328 (EVD-010), the whole refusal. */
        const val CODE = "EVD-010"
    }
}

/** ARC-19, CS-14: the one place a [LookupRefusal] becomes the API-20 envelope (SRT-001, -003, -004, -005, -010). */
@RestControllerAdvice(assignableTypes = [LookupController::class])
class LookupRefusalAdvice {
    @ExceptionHandler(LookupRefusal::class)
    fun refuse(refusal: LookupRefusal): ResponseEntity<String> {
        val problem =
            Problems.closed(
                refusal.code,
                CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString(),
            )
        val headers = HttpHeaders()
        headers.set(HttpHeaders.CONTENT_TYPE, Problems.CONTENT_TYPE)
        return ResponseEntity.status(problem.status).headers(headers).body(problem.body)
    }

    /** RFC 9457 fail closed: the generated catalogue entry, no detail and no value of the chain. */
    @ExceptionHandler(ReproductionRefused::class)
    fun reproductionRefused(refusal: ReproductionRefused): ResponseEntity<String> {
        val envelope =
            RetentionController.conflictEnvelope(
                refusal.message ?: ReproductionRefused.CODE,
                CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString(),
            )
        return ResponseEntity
            .status(HttpStatus.CONFLICT)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(ObjectMapper().writeValueAsString(envelope))
    }
}

/**
 * The lookup operations of the evidence contract (TPL-08). An operation answers 501 until the task named for it in
 * `operations.tsv` overrides its method: the generated interface's default is NOT_IMPLEMENTED.
 *
 * `getAcknowledgementChain` (INV-T-20577; INV-REQ-691): the permission is decided inside [AcknowledgementChainLookup]
 * through `AuthorityReplica.decideTenant`; this class reads no role name. Order: the caller's verified tenant (401),
 * the request against the contract (400, no store read; a cursor that [ChainPageCursor] refuses is part of it), then
 * the use case: Found 200, NotFound 404, Forbidden 403, Incomplete 500 (never an empty 200).
 */
@RestController
// one method per operation of the generated LookupApi; injected: its use cases, the request, the cursor and its clock
@Suppress("TooManyFunctions", "LongParameterList")
open class LookupController(
    private val acknowledgementChain: AcknowledgementChainLookup,
    private val reverseLookup: ReverseLookup,
    private val decisionTrace: DecisionTraceLookup,
    private val transmittedVersion: TransmittedVersionLookup,
    private val requests: ObjectProvider<HttpServletRequest>,
    private val chainCursors: ChainPageCursor,
    private val clock: Clock,
) : LookupApi {
    override fun getAcknowledgementChain(
        ackId: String,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<EvidenceChain> {
        val caller =
            requests.getObject().getAttribute(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE) as? EndUserPrincipal
        val tenant = caller?.tenant ?: throw LookupRefusal(ClosedErrorCode.UNAUTHENTICATED)
        requireContract(ackId, limit)
        val after = cursor?.let { positionOf(it, tenant, caller, ackId) }
        val context =
            EventContext(
                tenant,
                EntityRef.TENANT_WIDE,
                null,
                null,
                ackId,
                null,
                CorrelationId(correlation()),
                CausationId(correlation()),
            )
        return when (
            val result =
                acknowledgementChain.lookup(
                    tenant,
                    Principal(caller.actor, PrincipalKind.HUMAN),
                    ackId,
                    limit,
                    after,
                    context,
                )
        ) {
            is ChainLookupResult.Found -> ResponseEntity.ok(chain(result, tenant, caller))
            ChainLookupResult.NotFound -> refuse(ClosedErrorCode.NOT_FOUND)
            ChainLookupResult.Forbidden -> refuse(ClosedErrorCode.ACCESS_DENIED)
            ChainLookupResult.Incomplete -> refuse(ClosedErrorCode.INTERNAL_ERROR)
            ChainLookupResult.ReproductionUnavailable -> throw ReproductionRefused()
        }
    }

    /**
     * `reverseLookup` (INV-T-20725; INV-REQ-724): tenant 401, then the use case: Page 200, InvalidRequest 400 SRT-001,
     * Forbidden 403 SRT-004. No filter is ever refused (round h ruling 1, 5). The 202 tier answer is not produced.
     * The lookup is entity-scoped (INV-REQ-710 behavior 3): only rows of the entities the caller's grants of the key
     * cover are read, and a caller whose grants cover none is Forbidden.
     */
    @Suppress("LongParameterList") // the generated operation signature
    override fun reverseLookup(
        counterparty: String?,
        dateFrom: LocalDate?,
        dateTo: LocalDate?,
        documentNumber: String?,
        docUuid: UUID?,
        periodRef: String?,
        categoryCode: String?,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<ReverseLookupPage> {
        val caller =
            requests.getObject().getAttribute(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE) as? EndUserPrincipal
        val tenant = caller?.tenant ?: throw LookupRefusal(ClosedErrorCode.UNAUTHENTICATED)
        val filter =
            ReverseLookupFilter(counterparty, dateFrom, dateTo, documentNumber, docUuid, periodRef, categoryCode)
        return when (
            val result =
                reverseLookup.lookupScoped(
                    tenant,
                    Principal(caller.actor, PrincipalKind.HUMAN),
                    filter,
                    limit,
                    cursor,
                    reverseContext(tenant),
                )
        ) {
            is ReverseLookupResult.Page -> {
                ResponseEntity.ok(
                    ReverseLookupPage(
                        items = result.items.map(::row),
                        nextCursor = result.nextCursor,
                        integrityStatus = IntegrityResult.valueOf(result.integrityStatus.name),
                    ),
                )
            }

            ReverseLookupResult.InvalidRequest -> {
                refuse(ClosedErrorCode.CONTRACT_VIOLATION)
            }

            ReverseLookupResult.Forbidden -> {
                refuse(ClosedErrorCode.ACCESS_DENIED)
            }
        }
    }

    /**
     * `getDecisionTrace` (INV-T-20778; INV-REQ-942): tenant 401, version below 1 400 SRT-001 with no store read, then
     * the use case: Found 200, NotFound 404 SRT-005, Forbidden 403 SRT-004, Malformed 500 SRT-010 (no partial body).
     */
    override fun getDecisionTrace(
        docUuid: UUID,
        version: Int,
    ): ResponseEntity<DecisionTraceView> {
        val caller =
            requests.getObject().getAttribute(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE) as? EndUserPrincipal
        val tenant = caller?.tenant ?: throw LookupRefusal(ClosedErrorCode.UNAUTHENTICATED)
        if (version < 1) throw LookupRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        return when (
            val result = decisionTrace.lookup(tenant, Principal(caller.actor, PrincipalKind.HUMAN), docUuid, version)
        ) {
            is DecisionTraceResult.Found -> {
                ResponseEntity.ok(
                    DecisionTraceView(
                        docUuid = result.docUuid,
                        version = result.version,
                        recordedAt = result.recordedAt.atOffset(ZoneOffset.UTC),
                        decisions = result.decisions.map(::entry),
                    ),
                )
            }

            DecisionTraceResult.NotFound -> {
                refuse(ClosedErrorCode.NOT_FOUND)
            }

            DecisionTraceResult.Forbidden -> {
                refuse(ClosedErrorCode.ACCESS_DENIED)
            }

            DecisionTraceResult.Malformed -> {
                refuse(ClosedErrorCode.INTERNAL_ERROR)
            }
        }
    }

    /**
     * `getTransmittedVersion` (INV-T-26265; INV-REQ-645): tenant 401, version below 1 400 SRT-001 with no store read,
     * then the use case: Found 200 (the bytes as transmitted, base64, with their SHA-256), NotFound 404 SRT-005,
     * Forbidden 403 SRT-004, Unavailable 500 SRT-010 (never bytes of an untrusted record).
     */
    override fun getTransmittedVersion(
        docUuid: UUID,
        version: Int,
    ): ResponseEntity<TransmittedVersion> {
        val caller =
            requests.getObject().getAttribute(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE) as? EndUserPrincipal
        val tenant = caller?.tenant ?: throw LookupRefusal(ClosedErrorCode.UNAUTHENTICATED)
        if (version < 1) throw LookupRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        return when (
            val result =
                transmittedVersion.lookup(tenant, Principal(caller.actor, PrincipalKind.HUMAN), docUuid, version)
        ) {
            is TransmittedVersionResult.Found -> {
                ResponseEntity.ok(
                    TransmittedVersion(
                        docUuid = result.docUuid,
                        version = result.version,
                        xmlBase64 = Base64.getEncoder().encodeToString(result.xml),
                        xmlSha256 = result.xmlSha256,
                        submittedAt = result.submittedAt.atOffset(ZoneOffset.UTC),
                        acknowledgementId = result.acknowledgementId,
                        acknowledgedAt = result.acknowledgedAt?.atOffset(ZoneOffset.UTC),
                    ),
                )
            }

            TransmittedVersionResult.NotFound -> {
                refuse(ClosedErrorCode.NOT_FOUND)
            }

            TransmittedVersionResult.Forbidden -> {
                refuse(ClosedErrorCode.ACCESS_DENIED)
            }

            TransmittedVersionResult.Unavailable -> {
                refuse(ClosedErrorCode.INTERNAL_ERROR)
            }
        }
    }

    private fun entry(entry: DecisionEntry) =
        DecisionTraceEntry(
            code = entry.code,
            ruleId = entry.ruleId,
            packVersions = entry.packVersions.map { PackVersion(it.packIdentifier, it.version) },
            inputs = entry.inputs.map { DecisionTraceInput(it.name, it.value, it.businessTermId) },
            assertionText = entry.assertionText,
        )

    private fun reverseContext(tenant: TenantId) =
        EventContext(
            tenant,
            EntityRef.TENANT_WIDE,
            null,
            null,
            "reverseLookup",
            null,
            CorrelationId(correlation()),
            CausationId(correlation()),
        )

    private fun row(row: ReverseLookupRow) =
        ReverseLookupItem(
            docUuid = row.key.docUuid,
            version = row.key.version,
            state = row.state,
            ackId = row.ackId,
            acknowledgedAt = row.acknowledgedAt?.atOffset(ZoneOffset.UTC),
        )

    private fun refuse(code: ClosedErrorCode): Nothing = throw LookupRefusal(code)

    private fun requireContract(
        ackId: String,
        limit: Int,
    ) {
        if (ackId.isBlank() || ackId.length > MAX_ACK_ID || ackId.any { it.isISOControl() }) {
            throw LookupRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        }
        if (limit !in 1..AcknowledgementChainLookup.MAX_LIMIT) throw LookupRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
    }

    /** The signed position of [cursor]; one that [ChainPageCursor] refuses breaks the contract (SRT-001). */
    private fun positionOf(
        cursor: String,
        tenant: TenantId,
        caller: EndUserPrincipal,
        ackId: String,
    ) = chainCursors.open(cursor, tenant, caller.actor, ackId, clock.instant())
        ?: throw LookupRefusal(ClosedErrorCode.CONTRACT_VIOLATION)

    private fun correlation(): String = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()

    private fun chain(
        found: ChainLookupResult.Found,
        tenant: TenantId,
        caller: EndUserPrincipal,
    ) = EvidenceChain(
        ackId = found.ackId,
        docUuid = found.docUuid,
        version = found.version,
        imported = found.imported,
        importedGaps =
            if (found.imported) {
                found.importedGaps.map { EvidenceChain.ImportedGaps.valueOf(it.name) }.toCollection(LinkedHashSet())
            } else {
                null
            },
        reproduction =
            found.reproduction?.let {
                ChainReproduction(it.mappingTableVersion, it.scopeRulesVersion, it.schematronVersion)
            },
        integrityStatus = IntegrityResult.valueOf(found.integrityStatus.name),
        items = found.items.map(::item),
        nextCursor =
            found.nextCursor?.let { chainCursors.issue(tenant, caller.actor, found.ackId, it, clock.instant()) },
    )

    private fun item(item: ChainItem) =
        EvidenceChainItem(
            kind = EvidenceChainItem.Kind.valueOf(item.kind.name),
            recordedAt = item.recordedAt.atOffset(ZoneOffset.UTC),
            reference = item.reference,
            sequence = Math.toIntExact(item.sequence),
        )

    private companion object {
        const val MAX_ACK_ID = 100
    }
}
