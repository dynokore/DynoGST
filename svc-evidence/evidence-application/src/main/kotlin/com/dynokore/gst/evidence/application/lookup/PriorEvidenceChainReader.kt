package com.dynokore.gst.evidence.application.lookup

import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant
import java.util.UUID

/** The fields of one record of evidence imported from a prior solution that its chain is built from (INV-REQ-954). */
data class ImportedChain(
    val entityRef: String,
    val periodRef: String,
    val documentNumber: String,
    val acknowledgementRef: String,
    val priorDocUuid: UUID?,
    val importedAt: Instant,
)

/**
 * Reads the imported record of the tenant that holds the acknowledgement reference [ackId], or null when there is
 * none. The import refuses a second record with the same reference, so there is at most one.
 */
fun interface PriorEvidenceChainReader {
    fun read(
        tenant: TenantId,
        ackId: String,
    ): ImportedChain?
}
