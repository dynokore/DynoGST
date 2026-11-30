package com.dynokore.gst.payload.application.build

import java.util.UUID

/**
 * The inputs a payload was built with (INV-AC-30261, INV-REQ-591: every input is recorded; build provenance in an
 * append-only record). The tenant is not a member: the adapter takes the bound tenant.
 */
data class BuiltPayloadRecord(
    val docUuid: UUID,
    val version: Int,
    val specificationFamily: String,
    val specificationRelease: String,
    val mdePackIdentifier: String,
    val mdePackVersion: String,
    val schematronPackVersion: String?,
    val builtSha256: String,
)

/** Writes the record of a built payload once, in the caller's transaction; a second record of the same key fails. */
fun interface BuiltPayloadRecorder {
    fun record(record: BuiltPayloadRecord)
}

fun interface BuiltPayloadRecordReader {
    /** The record of the version, or null when there is none. */
    fun read(
        docUuid: UUID,
        version: Int,
    ): BuiltPayloadRecord?
}
