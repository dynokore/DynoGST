package com.dynokore.gst.evidence.adapters.persistence

import com.dynokore.gst.evidence.adapters.persistence.jooq.tables.PriorEvidence.Companion.PRIOR_EVIDENCE
import com.dynokore.gst.evidence.application.lookup.ImportedChain
import com.dynokore.gst.evidence.application.lookup.PriorEvidenceChainReader
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext

/**
 * Reads the imported record of `evidence.prior_evidence` that holds an acknowledgement reference (INV-REQ-954), over
 * the caller's tenant-bound [DSLContext] (jOOQ only). The statement names `tenant_id` besides the row level security
 * the runtime binds, and compares the reference by exact equality over `prior_evidence_ack_idx`. A read failure is
 * thrown, never answered as null (fail closed): null means there is no such record.
 */
class JooqPriorEvidenceChainReader(
    private val dsl: DSLContext,
) : PriorEvidenceChainReader {
    override fun read(
        tenant: TenantId,
        ackId: String,
    ): ImportedChain? =
        dsl
            .select(
                PRIOR_EVIDENCE.ENTITY_REF,
                PRIOR_EVIDENCE.PERIOD_REF,
                PRIOR_EVIDENCE.DOCUMENT_NUMBER,
                PRIOR_EVIDENCE.ACKNOWLEDGEMENT_REF,
                PRIOR_EVIDENCE.PRIOR_DOC_UUID,
                PRIOR_EVIDENCE.IMPORTED_AT,
            ).from(PRIOR_EVIDENCE)
            .where(
                PRIOR_EVIDENCE.TENANT_ID.eq(tenant.value),
                PRIOR_EVIDENCE.ACKNOWLEDGEMENT_REF.eq(ackId),
            ).fetchOne {
                ImportedChain(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                    checkNotNull(it.value4()),
                    it.value5(),
                    checkNotNull(it.value6()).toInstant(),
                )
            }
}
