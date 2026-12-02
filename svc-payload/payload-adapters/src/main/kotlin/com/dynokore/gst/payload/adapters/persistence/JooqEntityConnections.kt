package com.dynokore.gst.payload.adapters.persistence

import com.dynokore.gst.payload.adapters.persistence.jooq.tables.ApConnectionEntity
import com.dynokore.gst.payload.adapters.persistence.jooq.tables.ApConnectionVersion
import com.dynokore.gst.payload.application.apcheck.EntityConnections
import org.jooq.DSLContext
import java.util.UUID

/**
 * The replica over `payload.ap_connection_version` and `payload.ap_connection_entity`. It opens no transaction: the
 * writes commit with the caller. Every read and write filters by the bound tenant by equality.
 */
class JooqEntityConnections(
    private val dsl: DSLContext,
    private val boundTenant: () -> UUID,
) : EntityConnections {
    private val versions = ApConnectionVersion.AP_CONNECTION_VERSION
    private val entities = ApConnectionEntity.AP_CONNECTION_ENTITY

    override fun connectionsOf(entityRef: String): Set<String> =
        dsl
            .select(entities.CONNECTION_REF)
            .from(entities)
            .where(entities.TENANT_ID.eq(boundTenant()).and(entities.ENTITY_REF.eq(entityRef)))
            .fetch(entities.CONNECTION_REF)
            .filterNotNull()
            .toSet()

    /**
     * True when [version] is higher than the stored one (or none is stored): one statement inserts or raises the
     * version row, so two concurrent events cannot both win; only then the entity rows of the connection are replaced.
     */
    fun apply(
        connectionRef: String,
        version: Int,
        entityRefs: Set<String>,
    ): Boolean {
        val tenant = boundTenant()
        val won =
            dsl
                .insertInto(versions)
                .set(versions.TENANT_ID, tenant)
                .set(versions.CONNECTION_REF, connectionRef)
                .set(versions.VERSION, version)
                .onConflict(versions.TENANT_ID, versions.CONNECTION_REF)
                .doUpdate()
                .set(versions.VERSION, version)
                .where(versions.VERSION.lt(version))
                .execute() == 1
        if (!won) return false
        dsl
            .deleteFrom(entities)
            .where(entities.TENANT_ID.eq(tenant).and(entities.CONNECTION_REF.eq(connectionRef)))
            .execute()
        if (entityRefs.isNotEmpty()) {
            dsl
                .batch(
                    entityRefs.map {
                        dsl
                            .insertInto(entities)
                            .set(entities.TENANT_ID, tenant)
                            .set(entities.CONNECTION_REF, connectionRef)
                            .set(entities.ENTITY_REF, it)
                    },
                ).execute()
        }
        return true
    }
}
