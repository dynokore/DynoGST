package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.renditionevidence.AttestationRecord
import com.dynokore.gst.consoleBff.application.renditionevidence.EvidencePage
import com.dynokore.gst.consoleBff.application.renditionevidence.GetEntityRenditionEvidenceWithSamples
import com.dynokore.gst.consoleBff.application.renditionevidence.GetRenditionSampleContent
import com.dynokore.gst.consoleBff.application.renditionevidence.RenditionSampleEvidenceResult
import com.dynokore.gst.consoleBff.application.renditionevidence.SampleCheckEntry
import com.dynokore.gst.consoleBff.application.renditionevidence.SampleContentResult
import com.dynokore.gst.consoleBff.application.renditionevidence.SampleMeta
import com.dynokore.gst.consoleBff.application.renditionevidence.Verification
import com.dynokore.gst.consoleBff.contract.api.EvidenceApi
import com.dynokore.gst.consoleBff.contract.model.EntityRenditionEvidence
import com.dynokore.gst.consoleBff.contract.model.RenditionAttestationRecord
import com.dynokore.gst.consoleBff.contract.model.RenditionAttestationRecordPage
import com.dynokore.gst.consoleBff.contract.model.RenditionSampleContent
import com.dynokore.gst.consoleBff.contract.model.RenditionStanding
import com.dynokore.gst.consoleBff.contract.model.SampleCheckArtefact
import com.dynokore.gst.consoleBff.contract.model.SampleCheckArtefactPage
import com.dynokore.gst.consoleBff.contract.model.SampleCheckRecord
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.http.StoredResponse
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.method.annotation.HandlerMethodValidationException
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/**
 * GET /bff/entities/{entityRef}/rendition-evidence and GET
 * /bff/entities/{entityRef}/rendition-sample-checks/{checkId}/content (INV-REQ-1036): the two pages of
 * [GetEntityRenditionEvidenceWithSamples], which carry no sample byte, and the verified bytes of one sample check
 * of [GetRenditionSampleContent].
 * The read filter decides `rendition-evidence.view` on the entity of the path before this class runs (INV-Q-10027);
 * nothing is decided again here and no role is read. An owner's refusal is relayed with its envelope, an unavailable
 * owner is the closed 503, and a record the contract cannot carry is answered like an unavailable owner (OWASP ASVS
 * V4.1.1: fail closed, no value is guessed and no record is dropped). A record that is not the one asked for is the
 * closed 500, and every such failure is logged with its reference and rule, never with bytes, whatever is answered
 * (NIST SP 800-53 SI-7(8)). The other operations of [EvidenceApi] keep the generated 501.
 */
@RestController
open class RenditionEvidenceController(
    private val getEntityRenditionEvidence: GetEntityRenditionEvidenceWithSamples,
    private val getRenditionSampleContent: GetRenditionSampleContent,
    private val problems: OverridesProblemMapper,
) : EvidenceApi {
    override fun getEntityRenditionEvidence(
        entityRef: String,
        limit: Int,
        attestationsCursor: String?,
        sampleChecksCursor: String?,
    ): ResponseEntity<EntityRenditionEvidence> =
        when {
            !identified() -> {
                refused(problems.unauthenticated(correlation()))
            }

            // the generated validation bounds the maximum only
            limit !in 1..MAX_LIMIT -> {
                refused(problems.contractViolation("limit is out of bounds", correlation()))
            }

            else -> {
                answer(getEntityRenditionEvidence.get(entityRef, limit, attestationsCursor, sampleChecksCursor))
            }
        }

    override fun getRenditionSampleContent(
        entityRef: String,
        checkId: String,
    ): ResponseEntity<RenditionSampleContent> =
        if (identified()) {
            answer(getRenditionSampleContent.execute(entityRef, checkId))
        } else {
            refused(problems.unauthenticated(correlation()))
        }

    private fun answer(result: RenditionSampleEvidenceResult): ResponseEntity<EntityRenditionEvidence> {
        // before the answer is chosen: a detected failure is logged whatever is answered
        result.integrityFailures.forEach(::logIntegrityFailure)
        return when (result) {
            is RenditionSampleEvidenceResult.Composed -> composed(result)
            is RenditionSampleEvidenceResult.Forbidden -> refused(problems.relayed(result.refusal, correlation()))
            is RenditionSampleEvidenceResult.NotFound -> refused(problems.relayed(result.refusal, correlation()))
            is RenditionSampleEvidenceResult.Invalid -> refused(problems.relayed(result.refusal, correlation()))
            is RenditionSampleEvidenceResult.Unavailable -> refused(problems.unavailable(correlation()))
            is RenditionSampleEvidenceResult.IntegrityFailure -> refused(internalError(correlation()))
        }
    }

    private fun answer(result: SampleContentResult): ResponseEntity<RenditionSampleContent> =
        when (result) {
            is SampleContentResult.Content -> {
                ResponseEntity.ok(
                    RenditionSampleContent(
                        checkId = result.checkId,
                        sampleSha256 = result.sampleSha256,
                        sampleContent = Base64.getEncoder().encodeToString(result.sampleContent),
                    ),
                )
            }

            is SampleContentResult.Forbidden -> {
                refused(problems.relayed(result.refusal, correlation()))
            }

            is SampleContentResult.NotFound -> {
                refused(problems.relayed(result.refusal, correlation()))
            }

            is SampleContentResult.Invalid -> {
                refused(problems.relayed(result.refusal, correlation()))
            }

            is SampleContentResult.Unavailable -> {
                refused(problems.unavailable(correlation()))
            }

            is SampleContentResult.IntegrityFailure -> {
                logIntegrityFailure(result.failure)
                refused(internalError(correlation()))
            }
        }

    /**
     * A parameter the contract bounds (entityRef over 40 characters) fails the generated validation. The handlers read
     * no property: they are final, so on the validation proxy of this class they would find none.
     */
    @ExceptionHandler(HandlerMethodValidationException::class)
    fun invalidParameter(): ResponseEntity<String> =
        write(Problems.contractViolation("a request parameter is out of bounds", correlation()))

    /** jakarta's ConstraintViolationException is matched by class name (no compile dependency on it). */
    @ExceptionHandler(RuntimeException::class)
    fun constraintViolation(failure: RuntimeException): ResponseEntity<String> {
        if (failure.javaClass.name != CONSTRAINT_VIOLATION) throw failure
        return invalidParameter()
    }

    private fun composed(result: RenditionSampleEvidenceResult.Composed): ResponseEntity<EntityRenditionEvidence> {
        val attestations = attestationPage(result.attestations)
        val sampleChecks = sampleCheckPage(result.sampleChecks)
        return if (attestations == null || sampleChecks == null) {
            refused(problems.unavailable(correlation()))
        } else {
            // the standing is the one the use case hands over; the property is absent when it gives none
            val standing = result.standingOpen?.let { RenditionStanding(it) }
            ResponseEntity.ok(EntityRenditionEvidence(attestations, sampleChecks, standing))
        }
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
        /** The `maximum` of the limit parameter in the pinned contract. */
        const val MAX_LIMIT = 500
        const val CONSTRAINT_VIOLATION = "jakarta.validation.ConstraintViolationException"
    }
}

private val LOG: Logger = LoggerFactory.getLogger(RenditionEvidenceController::class.java)

/** True when the session filter set both the principal and the tenant of the request being served. */
private fun identified(): Boolean {
    val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
    val principal = request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) as? String
    val tenant = request.getAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE) as? String
    return principal != null && tenant != null
}

/** The reference and the rule only; a [Verification.Failed] holds no byte. */
private fun logIntegrityFailure(failure: Verification.Failed) {
    LOG.error("Sample check integrity failure: reference={} rule={}", failure.reference, failure.rule)
}

/** The closed INTERNAL_ERROR problem (SRT-010), with no member of the record. */
private fun internalError(correlationId: String): StoredResponse =
    Problems
        .render(ClosedErrorCode.INTERNAL_ERROR, correlationId)
        .let { StoredResponse(it.status, it.body) }

/** Null when a renderer is no value of the contract: no partial page. */
private fun attestationPage(page: EvidencePage<AttestationRecord>): RenditionAttestationRecordPage? {
    val items = page.items.mapNotNull(::attestation)
    return if (items.size == page.items.size) RenditionAttestationRecordPage(items, page.nextCursor) else null
}

private fun attestation(record: AttestationRecord): RenditionAttestationRecord? =
    RenditionAttestationRecord.Renderer.entries
        .firstOrNull { it.value == record.renderer }
        ?.let {
            RenditionAttestationRecord(
                documentClass = record.documentClass,
                renderer = it,
                attestedBy = record.attestedBy,
                attestedAt = record.attestedAt.atOffset(ZoneOffset.UTC),
                sequence = record.sequence,
            )
        }

/** Null when an artefact type or a sample value is no value of the contract: no partial page. */
private fun sampleCheckPage(page: EvidencePage<SampleCheckEntry>): SampleCheckArtefactPage? {
    val items = page.items.mapNotNull(::sampleCheck)
    return if (items.size == page.items.size) SampleCheckArtefactPage(items, page.nextCursor) else null
}

private fun sampleCheck(entry: SampleCheckEntry): SampleCheckArtefact? {
    val record = entry.artefact
    val type = SampleCheckArtefact.ArtefactType.entries.firstOrNull { it.value == record.artefactType }
    val sample = entry.sample?.let(::sampleRecord)
    // a sample the contract cannot carry is never left out of its item
    return if (type == null || (entry.sample != null && sample == null)) {
        null
    } else {
        SampleCheckArtefact(
            artefactType = type,
            reference = record.reference,
            hash = record.hash,
            recordedAt = record.recordedAt.atOffset(ZoneOffset.UTC),
            sample = sample,
        )
    }
}

/** Null when the submission type, the result or a present finding code is no value of the contract (exact text). */
private fun sampleRecord(meta: SampleMeta): SampleCheckRecord? {
    val submissionType = SampleCheckRecord.SubmissionType.entries.firstOrNull { it.value == meta.submissionType }
    val result = SampleCheckRecord.Result.entries.firstOrNull { it.value == meta.result }
    val findingCode = SampleCheckRecord.FindingCode.entries.firstOrNull { it.value == meta.findingCode }
    val unreadable = meta.findingCode != null && findingCode == null
    return if (submissionType == null || result == null || unreadable) {
        null
    } else {
        SampleCheckRecord(
            checkId = meta.checkId,
            entityRef = meta.entityRef,
            scenario = meta.scenario,
            submissionType = submissionType,
            sampleSha256 = meta.sampleSha256,
            result = result,
            textFound = meta.textFound,
            missingWording = meta.missingWording,
            checkedAt = meta.checkedAt.atOffset(ZoneOffset.UTC),
            checkedBy = meta.checkedBy,
            findingCode = findingCode,
        )
    }
}
