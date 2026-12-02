package com.dynokore.gst.canonical.adapters.persistence

import com.dynokore.gst.canonical.adapters.events.FilingFrequencyChange
import com.dynokore.gst.canonical.adapters.persistence.jooq.tables.references.DOCUMENT
import com.dynokore.gst.canonical.adapters.persistence.jooq.tables.references.PREPARED_REASSIGNMENT
import com.dynokore.gst.canonical.adapters.persistence.jooq.tables.references.SUBMISSION_ACKNOWLEDGEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID

/**
 * TPL-11. jOOQ only (INV-REQ-706). The prepared period reassignment of one FilingFrequencyChanged event. The DSLContext
 * is the one of the open `canonical` transaction bound to the tenant, so the row commits or rolls back with the inbox
 * row. Nothing here writes a document row.
 */
class JooqPreparedReassignments(
    private val dsl: DSLContext,
) {
    /** Inserts one PREPARED row with a new random reassignment id and returns that id. */
    fun prepare(
        change: FilingFrequencyChange,
        preparedAt: OffsetDateTime,
    ): UUID {
        val id = UUID.randomUUID()
        val reasons: Array<String?> =
            if (change.transitionalPeriod) arrayOf("PER-004", "PER-005") else arrayOf("PER-004")
        dsl
            .insertInto(PREPARED_REASSIGNMENT)
            .set(PREPARED_REASSIGNMENT.TENANT_ID, change.tenantId)
            .set(PREPARED_REASSIGNMENT.REASSIGNMENT_ID, id)
            .set(PREPARED_REASSIGNMENT.ENTITY_REF, change.entityRef)
            .set(PREPARED_REASSIGNMENT.SPAN_START, change.spanStart)
            .set(PREPARED_REASSIGNMENT.SPAN_END, change.spanEnd)
            .set(PREPARED_REASSIGNMENT.PERIOD_RECORDS_VERSION, change.periodRecordsVersion)
            .set<Array<String?>?>(PREPARED_REASSIGNMENT.REASON_CODES, reasons)
            .set(PREPARED_REASSIGNMENT.AFFECTED_COUNT, affectedCount(change))
            .set(PREPARED_REASSIGNMENT.REASSIGNMENT_STATUS, PREPARED)
            .set(PREPARED_REASSIGNMENT.PREPARED_AT, preparedAt)
            .execute()
        return id
    }

    /** Documents of the entity in the span (both days included, any state) with no acknowledgement of any version. */
    private fun affectedCount(change: FilingFrequencyChange): Int {
        val entityId = JooqEntityIdentities(dsl).entityIdOf(change.tenantId, change.entityRef) ?: return 0
        return dsl
            .selectCount()
            .from(DOCUMENT)
            .where(DOCUMENT.TENANT_ID.eq(change.tenantId))
            .and(DOCUMENT.ENTITY_ID.eq(entityId))
            .and(DOCUMENT.TRANSACTION_DATE.ge(change.spanStart))
            .and(DOCUMENT.TRANSACTION_DATE.le(change.spanEnd))
            .andNotExists(
                DSL
                    .selectOne()
                    .from(SUBMISSION_ACKNOWLEDGEMENT)
                    .where(SUBMISSION_ACKNOWLEDGEMENT.TENANT_ID.eq(change.tenantId))
                    .and(SUBMISSION_ACKNOWLEDGEMENT.DOC_UUID.eq(DOCUMENT.DOC_UUID)),
            ).fetchSingle(0, Int::class.java) ?: 0
    }

    companion object {
        const val PREPARED = "PREPARED"
    }
}
