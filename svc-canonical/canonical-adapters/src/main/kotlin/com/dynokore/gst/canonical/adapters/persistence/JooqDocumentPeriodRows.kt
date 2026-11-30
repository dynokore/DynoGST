package com.dynokore.gst.canonical.adapters.persistence

import com.dynokore.gst.canonical.adapters.persistence.jooq.tables.references.DOCUMENT
import com.dynokore.gst.canonical.application.document.DocumentPeriodRows
import com.dynokore.gst.canonical.application.document.DocumentRowPeriod
import com.dynokore.platform.tenancykernel.TenantContext
import org.jooq.DSLContext
import java.util.UUID

/**
 * TPL-11. jOOQ only. The DSLContext is the one of the open `canonical` transaction; the tenant condition is explicit
 * and forced row-level security stays behind it. It reads the period columns of the document row and nothing of
 * `canonical.period_span`.
 */
class JooqDocumentPeriodRows(
    private val dsl: DSLContext,
    private val tenants: TenantContext,
) : DocumentPeriodRows {
    override fun lockPeriod(docUuid: UUID): DocumentRowPeriod? =
        dsl
            .select(DOCUMENT.PRESCRIBED_PERIOD_REF, DOCUMENT.PRESCRIBED_PERIOD_ID)
            .from(DOCUMENT)
            .where(DOCUMENT.TENANT_ID.eq(tenants.current().value))
            .and(DOCUMENT.DOC_UUID.eq(docUuid))
            .forUpdate()
            .fetchOne()
            ?.let { DocumentRowPeriod(it.get(DOCUMENT.PRESCRIBED_PERIOD_REF), it.get(DOCUMENT.PRESCRIBED_PERIOD_ID)) }

    override fun movePeriod(
        docUuid: UUID,
        prescribedPeriodRef: String,
        prescribedPeriodId: UUID?,
    ) {
        val updated =
            dsl
                .update(DOCUMENT)
                .set(DOCUMENT.PRESCRIBED_PERIOD_REF, prescribedPeriodRef)
                .set(DOCUMENT.PRESCRIBED_PERIOD_ID, prescribedPeriodId)
                .where(DOCUMENT.TENANT_ID.eq(tenants.current().value))
                .and(DOCUMENT.DOC_UUID.eq(docUuid))
                .execute()
        check(updated == 1) { "the period of document $docUuid was not moved: $updated rows" }
    }
}
