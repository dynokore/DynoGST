package com.dynokore.gst.evidence.adapters.persistence

import com.dynokore.gst.evidence.adapters.persistence.jooq.tables.ReproductionVersion.Companion.REPRODUCTION_VERSION
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionStore
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import java.time.Instant
import java.util.UUID

/** `reproduction_version` over the service's tenant-bound [DSLContext] (jOOQ only, STK §3). */
class JooqReproductionVersionStore(
    private val dsl: DSLContext,
) : ReproductionVersionStore {
    override fun insert(
        tenant: TenantId,
        eventId: String,
        docUuid: UUID,
        version: Int,
        kind: ReproductionVersionKind,
        packVersion: String,
        payloadSha256: String,
        recordedAt: Instant,
    ) {
        dsl
            .insertInto(REPRODUCTION_VERSION)
            .set(REPRODUCTION_VERSION.TENANT_ID, tenant.value)
            .set(REPRODUCTION_VERSION.DOC_UUID, docUuid)
            .set(REPRODUCTION_VERSION.VERSION, version)
            .set(REPRODUCTION_VERSION.KIND, kind.name)
            .set(REPRODUCTION_VERSION.PACK_VERSION, packVersion)
            .set(REPRODUCTION_VERSION.PAYLOAD_SHA256, payloadSha256)
            .set(REPRODUCTION_VERSION.SOURCE_EVENT_ID, eventId)
            .set(REPRODUCTION_VERSION.RECORDED_AT, recordedAt.utc())
            .onConflictDoNothing()
            .execute()
    }
}
