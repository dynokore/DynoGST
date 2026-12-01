package com.dynokore.gst.submission.adapters.persistence

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.AmendmentHold
import com.dynokore.gst.submission.application.amendment.AmendmentHolds
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * [AmendmentHolds] over `submission.amendment_hold` (INV-REQ-577), in the caller's open tenant transaction. The table
 * is insert-only for the runtime role; a repeat of the key is an error, not a silent no-op.
 */
class JooqAmendmentHoldStore(
    private val dsl: DSLContext,
) : AmendmentHolds {
    private val h = AmendmentHold.AMENDMENT_HOLD

    @Suppress("LongParameterList")
    override fun insert(
        tenant: TenantId,
        docUuid: String,
        version: Int,
        holdId: UUID,
        entityRef: String,
        code: String,
        raisedAt: Instant,
    ) {
        dsl
            .insertInto(h)
            .set(h.TENANT_ID, tenant.value)
            .set(h.DOC_UUID, docUuid)
            .set(h.VERSION, version)
            .set(h.HOLD_ID, holdId)
            .set(h.ENTITY_REF, entityRef)
            .set(h.CODE, code)
            .set(h.RAISED_AT, raisedAt.atOffset(ZoneOffset.UTC))
            .execute()
    }
}
