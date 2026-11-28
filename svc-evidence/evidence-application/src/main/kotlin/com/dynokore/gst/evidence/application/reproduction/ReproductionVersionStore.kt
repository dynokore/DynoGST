package com.dynokore.gst.evidence.application.reproduction

import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant
import java.util.UUID

/** The versions that the reproduction of a submission states (INV-REQ-1345), each recorded at its source event. */
enum class ReproductionVersionKind {
    MAPPING,
    SCOPE,
    SCHEMATRON,
}

/** The append-only record of the versions applied to a document version (INV-AC-29346). */
fun interface ReproductionVersionStore {
    /**
     * Records [packVersion] as the [kind] version of ([docUuid], [version]); a repeat of the same document version,
     * kind and [payloadSha256] stores nothing. [payloadSha256] is empty for MAPPING and SCOPE; for SCHEMATRON it is
     * the digest of the payload, because one document version can be reported with other payload bytes.
     */
    @Suppress("LongParameterList") // one row of the table, every column its own fact
    fun insert(
        tenant: TenantId,
        eventId: String,
        docUuid: UUID,
        version: Int,
        kind: ReproductionVersionKind,
        packVersion: String,
        payloadSha256: String,
        recordedAt: Instant,
    )
}
