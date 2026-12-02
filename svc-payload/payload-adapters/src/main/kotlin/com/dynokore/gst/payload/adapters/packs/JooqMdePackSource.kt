package com.dynokore.gst.payload.adapters.packs

import com.dynokore.gst.payload.adapters.persistence.jooq.tables.MdePackReplica
import com.dynokore.gst.payload.application.ActiveMdePack
import com.dynokore.gst.payload.application.MdePackSource
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext

/**
 * The active MDE pack from `payload.mde_pack_replica` (INV-AC-23580), jOOQ only. The table is of tenancy class
 * REFERENCE (INV-T-30671): the row is the platform tenant's and every tenant reads it. Only the row with `active =
 * true` is read; none gives null (fail closed). The binding rows are not parsed
 * here: they stay empty until the slice that reads the contents.
 */
class JooqMdePackSource(
    private val dsl: DSLContext,
) : MdePackSource {
    private val table = MdePackReplica.MDE_PACK_REPLICA

    override fun active(): ActiveMdePack? =
        dsl
            .selectFrom(table)
            .where(table.TENANT_ID.eq(TenantId.PLATFORM.value).and(table.ACTIVE.isTrue))
            .fetchOne()
            ?.let {
                ActiveMdePack(
                    identifier = checkNotNull(it.packIdentifier),
                    version = checkNotNull(it.packVersion),
                    contents = checkNotNull(it.contents).data(),
                    rows = emptyList(),
                )
            }
}
