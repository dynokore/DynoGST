package com.dynokore.gst.payload.application.build

import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * The projector bound to the inputs a payload was built with (INV-REQ-591: every input is recorded). It answers null
 * when what the [record] names can no longer be read.
 */
fun interface RecordedProjectorSource {
    fun projectorFor(record: BuiltPayloadRecord): PayloadProjector?
}

/** The result of [RegeneratePayload]. */
sealed interface Regeneration {
    /** The regenerated [bytes], the [record] they were regenerated under, and whether they equal the built bytes. */
    class Regenerated(
        val bytes: ByteArray,
        val record: BuiltPayloadRecord,
        val identicalToBuilt: Boolean,
    ) : Regeneration

    /** The projection of the recorded inputs is blocked; [validationTrace] is its trace. */
    data class Blocked(
        val validationTrace: String,
    ) : Regeneration

    /** The input, the type decision, the record or the projector of the version is absent; nothing was projected. */
    data object NotAvailable : Regeneration
}

/**
 * Regenerates the payload of one version under the recorded inputs of its build (INV-REQ-591, INV-AC-26170). It
 * writes and publishes nothing; a [BuildNotReady] of the projector propagates.
 */
class RegeneratePayload(
    private val inputs: BuildInputsReader,
    private val types: TypeDecisionReader,
    private val records: BuiltPayloadRecordReader,
    private val projectors: RecordedProjectorSource,
) {
    fun run(
        docUuid: UUID,
        version: Int,
    ): Regeneration {
        val input = inputs.read(docUuid, version)
        val decision = types.typeOf(docUuid, version)
        val record = records.read(docUuid, version)
        val projector = record?.let(projectors::projectorFor)
        return when {
            input == null || decision == null -> Regeneration.NotAvailable
            record == null || projector == null -> Regeneration.NotAvailable
            else -> regenerate(projector, input, decision, record)
        }
    }

    private fun regenerate(
        projector: PayloadProjector,
        input: BuildInput,
        decision: String,
        record: BuiltPayloadRecord,
    ): Regeneration =
        when (val projection = projector.project(input, decision)) {
            is Projection.Blocked -> {
                Regeneration.Blocked(projection.validationTrace)
            }

            is Projection.Built -> {
                Regeneration.Regenerated(
                    projection.bytes,
                    record,
                    sha256(projection.bytes) == record.builtSha256,
                )
            }
        }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
