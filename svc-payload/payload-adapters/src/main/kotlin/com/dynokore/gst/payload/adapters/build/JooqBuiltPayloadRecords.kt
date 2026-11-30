package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.application.build.BuiltPayloadRecord
import com.dynokore.gst.payload.application.build.BuiltPayloadRecordReader
import com.dynokore.gst.payload.application.build.BuiltPayloadRecorder
import org.jooq.DSLContext
import java.util.UUID
import com.dynokore.gst.payload.adapters.persistence.jooq.tables.BuiltPayloadRecord as BuiltPayloadRecordTable

/**
 * The insert-only record of built payloads over `payload.built_payload_record` (INV-AC-30261). It opens no
 * transaction: the insert commits or rolls back with the caller's. A second insert of a key fails on the primary key.
 */
class JooqBuiltPayloadRecords(
    private val dsl: DSLContext,
    private val boundTenant: () -> UUID,
) : BuiltPayloadRecorder,
    BuiltPayloadRecordReader {
    private val table = BuiltPayloadRecordTable.BUILT_PAYLOAD_RECORD

    override fun record(record: BuiltPayloadRecord) {
        dsl
            .insertInto(table)
            .set(table.TENANT_ID, boundTenant())
            .set(table.DOC_UUID, record.docUuid)
            .set(table.VERSION, record.version)
            .set(table.SPECIFICATION_FAMILY, record.specificationFamily)
            .set(table.SPECIFICATION_RELEASE, record.specificationRelease)
            .set(table.MDE_PACK_IDENTIFIER, record.mdePackIdentifier)
            .set(table.MDE_PACK_VERSION, record.mdePackVersion)
            .set(table.SCHEMATRON_PACK_VERSION, record.schematronPackVersion)
            .set(table.BUILT_SHA256, record.builtSha256)
            .execute()
    }

    override fun read(
        docUuid: UUID,
        version: Int,
    ): BuiltPayloadRecord? =
        dsl
            .selectFrom(table)
            .where(
                table.TENANT_ID
                    .eq(boundTenant())
                    .and(table.DOC_UUID.eq(docUuid))
                    .and(table.VERSION.eq(version)),
            ).fetchOne()
            ?.let {
                BuiltPayloadRecord(
                    docUuid = checkNotNull(it.docUuid),
                    version = checkNotNull(it.version),
                    specificationFamily = checkNotNull(it.specificationFamily),
                    specificationRelease = checkNotNull(it.specificationRelease),
                    mdePackIdentifier = checkNotNull(it.mdePackIdentifier),
                    mdePackVersion = checkNotNull(it.mdePackVersion),
                    schematronPackVersion = it.schematronPackVersion,
                    builtSha256 = checkNotNull(it.builtSha256),
                )
            }
}
