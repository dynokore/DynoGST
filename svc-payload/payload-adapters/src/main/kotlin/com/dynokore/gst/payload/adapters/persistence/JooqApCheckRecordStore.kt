package com.dynokore.gst.payload.adapters.persistence

import com.dynokore.gst.payload.application.apcheck.ApCheckRecordStore
import com.dynokore.gst.payload.domain.ApCheckRecord
import org.jooq.DSLContext
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.gst.payload.adapters.persistence.jooq.tables.ApCheckRecord as ApCheckRecordTable

/**
 * The AP-check record store over `payload.ap_check_record`. It opens no transaction: the rows commit with the use
 * case of the caller. Every read filters by the bound tenant ([boundTenant]), the entity and, for [find], the
 * connection, by equality; forced row security filters again.
 */
class JooqApCheckRecordStore(
    private val dsl: DSLContext,
    private val boundTenant: () -> UUID,
) : ApCheckRecordStore {
    private val table = ApCheckRecordTable.AP_CHECK_RECORD

    override fun insertIfAbsent(
        entityRef: String,
        record: ApCheckRecord,
    ): Boolean =
        dsl
            .insertInto(table)
            .set(table.TENANT_ID, boundTenant())
            .set(table.ENTITY_REF, entityRef)
            .set(table.CONNECTION_REF, record.connectionRef)
            .set(table.RECORDED_BY, record.actorUserId)
            .set(table.RECORDED_AT, record.recordedAt.atOffset(ZoneOffset.UTC))
            .onConflict(table.TENANT_ID, table.ENTITY_REF, table.CONNECTION_REF)
            .doNothing()
            .execute() == 1

    override fun find(
        entityRef: String,
        connectionRef: String,
    ): ApCheckRecord? =
        dsl
            .selectFrom(table)
            .where(
                table.TENANT_ID
                    .eq(boundTenant())
                    .and(table.ENTITY_REF.eq(entityRef))
                    .and(table.CONNECTION_REF.eq(connectionRef)),
            ).fetchOne()
            ?.let {
                ApCheckRecord(
                    checkNotNull(it.connectionRef),
                    checkNotNull(it.recordedBy),
                    checkNotNull(it.recordedAt).toInstant(),
                )
            }

    override fun existsForEntity(entityRef: String): Boolean =
        dsl.fetchExists(
            table,
            table.TENANT_ID.eq(boundTenant()).and(table.ENTITY_REF.eq(entityRef)),
        )
}
