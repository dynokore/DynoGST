package com.dynokore.gst.reconciliation.adapters.persistence

import com.dynokore.gst.reconciliation.adapters.persistence.jooq.tables.references.DOCUMENT_ACKNOWLEDGEMENT
import com.dynokore.gst.reconciliation.adapters.persistence.jooq.tables.references.DOCUMENT_LINE
import com.dynokore.gst.reconciliation.adapters.persistence.jooq.tables.references.DOCUMENT_PERIOD
import com.dynokore.gst.reconciliation.adapters.persistence.jooq.tables.references.DOCUMENT_VERSION
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.gst.reconciliation.application.run.StoredPairDocument
import com.dynokore.gst.reconciliation.application.run.StoredPairLine
import com.dynokore.gst.reconciliation.application.run.StoredPairRecord
import com.dynokore.gst.reconciliation.application.run.StoredPairVersion
import com.dynokore.gst.reconciliation.domain.boxes.Direction
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.Record1
import org.jooq.Select
import org.jooq.Table
import org.jooq.impl.DSL
import java.util.UUID

/**
 * [PairingRecordsReader] over the run read model (INV-T-29696, INV-REQ-740). One statement reads the page of Doc UUIDs
 * and every version and line of their records, so the page is one snapshot. The tenant is named in every WHERE beside
 * the forced row-level security (CS-19). A record is (Doc UUID, entityRef, direction) of a document whose current
 * period for that entity is the one asked for. PostgreSQL orders a uuid by its bytes, which is the order of its
 * canonical lower-case text. The caller binds the tenant and opens the transaction.
 */
class JooqIntraTenantPairs(
    private val dsl: DSLContext,
) : PairingRecordsReader {
    override fun documents(
        tenant: String,
        entityRef: String,
        periodRef: String,
        fromDocUuid: String?,
        count: Int,
    ): List<StoredPairDocument> =
        select(UUID.fromString(tenant), entityRef, periodRef, fromDocUuid?.let(UUID::fromString), count)
            .groupBy { checkNotNull(it.get(DOCUMENT_VERSION.DOC_UUID)) }
            .map { (docUuid, rows) -> StoredPairDocument(docUuid.toString(), recordsOf(rows)) }

    private fun select(
        tenantId: UUID,
        entityRef: String,
        periodRef: String,
        from: UUID?,
        count: Int,
    ): List<Record> {
        val version = DOCUMENT_VERSION
        val line = DOCUMENT_LINE
        return dsl
            .select(
                version.DOC_UUID,
                version.ENTITY_REF,
                version.DIRECTION,
                version.VERSION,
                version.SELLER_UEN,
                version.BUYER_UEN,
                line.LINE_NUMBER,
                line.TAX_CODE,
                line.LINE_AMOUNT,
                line.TAX_AMOUNT,
                DOCUMENT_ACKNOWLEDGEMENT.ACKNOWLEDGEMENT_ID,
            ).from(joined())
            .where(DOCUMENT_PERIOD.TENANT_ID.eq(tenantId))
            .and(DOCUMENT_PERIOD.PERIOD_REF.eq(periodRef))
            .and(DOCUMENT_PERIOD.DOC_UUID.`in`(page(tenantId, entityRef, periodRef, from, count)))
            .orderBy(version.DOC_UUID, version.ENTITY_REF, version.DIRECTION, version.VERSION, line.LINE_NUMBER)
            .fetch()
    }

    /** Each current period with its versions, their lines and their acknowledgement. */
    private fun joined(): Table<Record> {
        val version = DOCUMENT_VERSION
        val line = DOCUMENT_LINE
        val ack = DOCUMENT_ACKNOWLEDGEMENT
        return DOCUMENT_PERIOD
            .join(version)
            .on(version.TENANT_ID.eq(DOCUMENT_PERIOD.TENANT_ID))
            .and(version.DOC_UUID.eq(DOCUMENT_PERIOD.DOC_UUID))
            .and(version.ENTITY_REF.eq(DOCUMENT_PERIOD.ENTITY_REF))
            .leftJoin(line)
            .on(line.TENANT_ID.eq(version.TENANT_ID))
            .and(line.DOC_UUID.eq(version.DOC_UUID))
            .and(line.ENTITY_REF.eq(version.ENTITY_REF))
            .and(line.DIRECTION.eq(version.DIRECTION))
            .and(line.VERSION.eq(version.VERSION))
            .leftJoin(ack)
            .on(ack.TENANT_ID.eq(version.TENANT_ID))
            .and(ack.DOC_UUID.eq(version.DOC_UUID))
            .and(ack.ENTITY_REF.eq(version.ENTITY_REF))
            .and(ack.DIRECTION.eq(version.DIRECTION))
            .and(ack.VERSION.eq(version.VERSION))
    }

    /**
     * The Doc UUIDs of the page: a document qualifies when the requested entity holds a stored version of it in the
     * period.
     */
    private fun page(
        tenantId: UUID,
        entityRef: String,
        periodRef: String,
        from: UUID?,
        count: Int,
    ): Select<Record1<UUID?>> {
        val version = DOCUMENT_VERSION
        val own = DOCUMENT_PERIOD.`as`("own_period")
        return DSL
            .select(own.DOC_UUID)
            .from(own)
            .where(own.TENANT_ID.eq(tenantId))
            .and(own.ENTITY_REF.eq(entityRef))
            .and(own.PERIOD_REF.eq(periodRef))
            .and(from?.let { own.DOC_UUID.ge(it) } ?: DSL.noCondition())
            .andExists(
                DSL
                    .selectOne()
                    .from(version)
                    .where(version.TENANT_ID.eq(own.TENANT_ID))
                    .and(version.DOC_UUID.eq(own.DOC_UUID))
                    .and(version.ENTITY_REF.eq(own.ENTITY_REF)),
            ).orderBy(own.DOC_UUID)
            .limit(count)
    }

    private fun recordsOf(rows: List<Record>): List<StoredPairRecord> =
        rows
            .groupBy {
                checkNotNull(it.get(DOCUMENT_VERSION.ENTITY_REF)) to checkNotNull(it.get(DOCUMENT_VERSION.DIRECTION))
            }.map { (key, ofRecord) ->
                StoredPairRecord(key.first, Direction.valueOf(key.second), versionsOf(ofRecord))
            }

    private fun versionsOf(rows: List<Record>): List<StoredPairVersion> =
        rows
            .groupBy { checkNotNull(it.get(DOCUMENT_VERSION.VERSION)) }
            .map { (number, ofVersion) ->
                val first = ofVersion.first()
                StoredPairVersion(
                    version = number,
                    acknowledged = first.get(DOCUMENT_ACKNOWLEDGEMENT.ACKNOWLEDGEMENT_ID) != null,
                    sellerUen = first.get(DOCUMENT_VERSION.SELLER_UEN),
                    buyerUen = first.get(DOCUMENT_VERSION.BUYER_UEN),
                    lines = ofVersion.mapNotNull(::lineOf),
                )
            }

    private fun lineOf(row: Record): StoredPairLine? =
        row.get(DOCUMENT_LINE.LINE_NUMBER)?.let {
            StoredPairLine(
                lineNumber = it,
                taxCode = row.get(DOCUMENT_LINE.TAX_CODE),
                netAmount = row.get(DOCUMENT_LINE.LINE_AMOUNT),
                taxAmount = row.get(DOCUMENT_LINE.TAX_AMOUNT),
            )
        }
}
