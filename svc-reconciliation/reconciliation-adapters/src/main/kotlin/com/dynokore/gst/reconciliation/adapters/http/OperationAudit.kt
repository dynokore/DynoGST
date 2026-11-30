package com.dynokore.gst.reconciliation.adapters.http

import com.dynokore.gst.reconciliation.application.returns.UploadResult
import com.dynokore.gst.reconciliation.application.workpaper.AnnotationResult
import com.dynokore.gst.reconciliation.application.workpaper.AttestationResult
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.tenancykernel.TenantId
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/*
 * The audit entries of `uploadGstReturn`, `annotateVariance` and `attestWorkPaper` (INV-T-30199, INV-REQ-2588,
 * INV-AC-30198; NIST SP 800-53 AU-3). A success has exactly one entry; every other result has none. The actor is the
 * acting user ID, never a role (INV-Q-10647). The reason is the repeatKey of the operation in the contract. The prior
 * state of a replay is null, since it changes nothing; that of a new change is an object with the one member
 * `previous`. The JSON is built by the JSON library, never by joining caller text.
 */

private val MAPPER: JsonMapper = JsonMapper.builder().build()

/** The run id in lower-case canonical form. */
fun auditRunId(runId: UUID): String = runId.toString().lowercase()

/** The audit scope of an uploaded return: `entity:<entityRef>/period:<periodRef>/version:<version>`. */
fun uploadAuditScope(
    entityRef: String,
    periodRef: String,
    version: Int,
): String = "entity:$entityRef/period:$periodRef/version:$version"

/** The audit scope of an annotation: `run:<run id>/box:<box>`. */
fun annotationAuditScope(
    runId: UUID,
    box: String,
): String = "run:" + auditRunId(runId) + "/box:" + box

/** The audit scope of an attestation: `run:<run id>`. */
fun attestationAuditScope(runId: UUID): String = "run:" + auditRunId(runId)

/** The entry of an upload, or null for a refused one. */
fun uploadAuditEntry(
    actor: String,
    entityRef: String,
    periodRef: String,
    result: UploadResult,
): AuditEntry? {
    val (version, priorState) =
        when (result) {
            is UploadResult.Created -> {
                val previous =
                    result.previous?.let {
                        MAPPER
                            .createObjectNode()
                            .put("version", it.recorded.version)
                            .put("formType", it.recorded.form.value)
                    }
                result.stored.recorded.version to priorStateOf(previous)
            }

            is UploadResult.Replayed -> {
                result.stored.recorded.version to null
            }

            is UploadResult.Refused -> {
                return null
            }
        }
    return AuditEntry(
        actor,
        "uploadGstReturn",
        uploadAuditScope(entityRef, periodRef, version),
        "$entityRef/$periodRef/$version",
        priorState,
    )
}

/** The entry of an annotation, or null when it was refused or its run or Box was not found. */
fun annotationAuditEntry(
    actor: String,
    runId: UUID,
    box: String,
    result: AnnotationResult,
): AuditEntry? {
    val priorState =
        when (result) {
            is AnnotationResult.Accepted -> {
                val previous =
                    result.previous?.annotation?.let { earlier ->
                        val node = MAPPER.createObjectNode().put("varianceClass", earlier.varianceClass?.value)
                        val references = node.putArray("references")
                        earlier.references.forEach { references.add(it) }
                        node
                    }
                priorStateOf(previous)
            }

            is AnnotationResult.Replayed -> {
                null
            }

            is AnnotationResult.Refused, AnnotationResult.RunNotFound, AnnotationResult.BoxNotFound -> {
                return null
            }
        }
    return AuditEntry(
        actor,
        "annotateVariance",
        annotationAuditScope(runId, box),
        auditRunId(runId) + "/" + box,
        priorState,
    )
}

/** The entry of an attestation, or null when it was refused or its run was not found. */
fun attestationAuditEntry(
    actor: String,
    runId: UUID,
    result: AttestationResult,
): AuditEntry? {
    val priorState =
        when (result) {
            is AttestationResult.Attested -> priorStateOf(null)
            is AttestationResult.Replayed -> null
            is AttestationResult.Refused, AttestationResult.RunNotFound -> return null
        }
    return AuditEntry(actor, "attestWorkPaper", attestationAuditScope(runId), auditRunId(runId), priorState)
}

/** The event context of an entry of this service: the entity of the return or of the run. */
fun auditContext(
    tenant: TenantId,
    entityRef: String,
    aggregateKey: String,
): EventContext {
    val correlation = CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()
    val causation = CorrelationContext.currentCausationId()?.value ?: correlation
    return EventContext(
        tenant = tenant,
        entity = EntityRef(entityRef),
        docUuid = null,
        transactionDate = null,
        aggregateKey = aggregateKey,
        aggregateVersion = null,
        correlation = CorrelationId(correlation),
        causation = CausationId(causation),
    )
}

private fun priorStateOf(previous: ObjectNode?): String {
    val state = MAPPER.createObjectNode()
    if (previous == null) state.putNull("previous") else state.set("previous", previous)
    return MAPPER.writeValueAsString(state)
}
