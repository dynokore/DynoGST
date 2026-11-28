package com.dynokore.gst.masterdata.adapters.persistence

import com.dynokore.gst.masterdata.adapters.persistence.jooq.tables.references.RATE_IMPORT
import com.dynokore.gst.masterdata.adapters.persistence.jooq.tables.references.RATE_IMPORT_DRY_RUN
import com.dynokore.gst.masterdata.application.gapreport.RecordState
import com.dynokore.gst.masterdata.application.rate.RateChange
import com.dynokore.gst.masterdata.application.rate.RateDryRunRecord
import com.dynokore.gst.masterdata.application.rate.RateDryRunResult
import com.dynokore.gst.masterdata.application.rate.RateDryRunStore
import com.dynokore.gst.masterdata.application.rate.RateImportRecord
import com.dynokore.gst.masterdata.application.rate.RateImportStore
import com.dynokore.gst.masterdata.application.rate.RateRow
import com.dynokore.gst.masterdata.application.rate.RateRowRejection
import com.dynokore.gst.masterdata.application.rate.RejectedRateRow
import com.dynokore.platform.outboxandqueue.UuidV7
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Which reviewed dry run each rate import applied; every call runs inside the caller's transaction. */
interface RateImportDryRunLinks {
    fun link(
        importId: String,
        dryRunId: String,
    )

    /** The dry run the import applied; null for an import recorded before dry runs existed. */
    fun dryRunOf(importId: String): String?
}

/** No reviewed dry run permits this apply; thrown before the import record or any rate is written. */
class RateDryRunRequired : RuntimeException("no reviewed rate dry run permits this apply", null, false, false)

/**
 * The record store of one apply (INV-REQ-506). `ImportRates` calls [insertRunning] after the file rules accepted the
 * file and before it writes anything else, in a transaction of its own. With no [reviewedDryRunId] it refuses there,
 * so no record and no rate is written; with one, the record and its dry run id are written in that same transaction.
 * The caller passes an id only after `ReviewedRateDryRun` permitted exactly this request.
 */
class ReviewedRateImportStore(
    private val records: RateImportStore,
    private val links: RateImportDryRunLinks,
    private val reviewedDryRunId: String?,
) : RateImportStore by records {
    override fun insertRunning(
        importId: String,
        entity: String,
        actor: String,
        source: String,
        rangeFrom: LocalDate,
        rangeTo: LocalDate,
    ): RateImportRecord {
        val dryRunId = reviewedDryRunId ?: throw RateDryRunRequired()
        val record = records.insertRunning(importId, entity, actor, source, rangeFrom, rangeTo)
        links.link(importId, dryRunId)
        return record
    }
}

/**
 * TPL-11. The stored rate dry runs (API-17, INV-REQ-506). Rows and result are jsonb; every rate is stored as its
 * decimal text, so the apply compares the rows exactly as they were sent.
 */
class JooqRateDryRunStore(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val mapper: ObjectMapper,
    private val ids: UuidV7 = UuidV7(),
) : RateDryRunStore {
    private val json = RateDryRunJson(mapper)

    override fun insertRunning(
        dryRunId: String,
        tenant: TenantId,
        entity: String,
        actor: String,
        source: String,
        fileHash: String,
        rows: List<RateRow>,
    ): RateDryRunRecord {
        val started = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val at = started.atOffset(ZoneOffset.UTC)
        dsl
            .insertInto(RATE_IMPORT_DRY_RUN)
            .set(RATE_IMPORT_DRY_RUN.ID, ids.next(started))
            .set(RATE_IMPORT_DRY_RUN.TENANT_ID, tenant.value)
            .set(RATE_IMPORT_DRY_RUN.DRY_RUN_ID, dryRunId)
            .set(RATE_IMPORT_DRY_RUN.ENTITY_REF, entity)
            .set(RATE_IMPORT_DRY_RUN.ACTOR_REF, actor)
            .set(RATE_IMPORT_DRY_RUN.SOURCE, source)
            .set(RATE_IMPORT_DRY_RUN.FILE_HASH, fileHash)
            .set(RATE_IMPORT_DRY_RUN.ROW_COUNT, rows.size)
            .set(RATE_IMPORT_DRY_RUN.ROWS, jsonbOf(json.rowsJson(rows)))
            .set(RATE_IMPORT_DRY_RUN.STATE, RecordState.RUNNING.name)
            .set(RATE_IMPORT_DRY_RUN.STARTED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.CREATED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.UPDATED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.VERSION, 0L)
            .execute()
        return RateDryRunRecord(
            dryRunId,
            tenant,
            entity,
            actor,
            source,
            fileHash,
            rows.size,
            rows,
            RecordState.RUNNING,
            started,
            null,
            null,
            null,
        )
    }

    override fun finish(
        dryRunId: String,
        result: RateDryRunResult,
    ) {
        val at = clock.instant().atOffset(ZoneOffset.UTC)
        dsl
            .update(RATE_IMPORT_DRY_RUN)
            .set(RATE_IMPORT_DRY_RUN.STATE, RecordState.SUCCEEDED.name)
            .set(RATE_IMPORT_DRY_RUN.COMPLETED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.RESULT, jsonbOf(json.resultJson(result)))
            .set(RATE_IMPORT_DRY_RUN.UPDATED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.VERSION, RATE_IMPORT_DRY_RUN.VERSION.plus(1L))
            .where(
                RATE_IMPORT_DRY_RUN.DRY_RUN_ID.eq(dryRunId),
                RATE_IMPORT_DRY_RUN.STATE.eq(RecordState.RUNNING.name),
            ).execute()
    }

    override fun fail(dryRunId: String) {
        failWhere(RATE_IMPORT_DRY_RUN.DRY_RUN_ID.eq(dryRunId))
    }

    override fun failRunningBefore(before: Instant): Int =
        failWhere(RATE_IMPORT_DRY_RUN.STARTED_AT.lt(before.atOffset(ZoneOffset.UTC)))

    private fun failWhere(condition: Condition): Int {
        val at = clock.instant().atOffset(ZoneOffset.UTC)
        val envelope = Problems.render(ClosedErrorCode.INTERNAL_ERROR, UUID.randomUUID().toString()).body
        return dsl
            .update(RATE_IMPORT_DRY_RUN)
            .set(RATE_IMPORT_DRY_RUN.STATE, RecordState.FAILED.name)
            .set(RATE_IMPORT_DRY_RUN.COMPLETED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.ERROR, jsonbOf(envelope))
            .set(RATE_IMPORT_DRY_RUN.UPDATED_AT, at)
            .set(RATE_IMPORT_DRY_RUN.VERSION, RATE_IMPORT_DRY_RUN.VERSION.plus(1L))
            .where(condition, RATE_IMPORT_DRY_RUN.STATE.eq(RecordState.RUNNING.name))
            .execute()
    }

    override fun find(dryRunId: String): RateDryRunRecord? =
        dsl
            .selectFrom(RATE_IMPORT_DRY_RUN)
            .where(RATE_IMPORT_DRY_RUN.DRY_RUN_ID.eq(dryRunId))
            .fetchOne()
            ?.let { r ->
                RateDryRunRecord(
                    dryRunId = r.dryRunId.column("dry_run_id"),
                    tenant = TenantId(r.tenantId.column("tenant_id")),
                    entity = r.entityRef.column("entity_ref"),
                    actor = r.actorRef.column("actor_ref"),
                    source = r.source.column("source"),
                    fileHash = r.fileHash.column("file_hash"),
                    rowCount = r.rowCount.column("row_count"),
                    rows = json.rowsOf(mapper.readTree(r.rows.column("rows").data())),
                    state = RecordState.valueOf(r.state.column("state")),
                    startedAt = r.startedAt.column("started_at").toInstant(),
                    completedAt = r.completedAt?.toInstant(),
                    result = r.result?.let { json.resultOf(mapper.readTree(it.data())) },
                    error = r.error?.data(),
                )
            }

    private fun jsonbOf(value: String) = DSL.value(value).cast(SQLDataType.JSONB)
}

/** The jsonb text of the rows and the result of a rate dry run. */
private class RateDryRunJson(
    private val mapper: ObjectMapper,
) {
    fun rowsJson(rows: List<RateRow>): String {
        val array = mapper.createArrayNode()
        rows.forEach {
            val node = array.addObject()
            node.put("row", it.row)
            node.put("baseCurrency", it.baseCurrency)
            node.put("quoteCurrency", it.quoteCurrency)
            node.put("date", it.date.toString())
            node.put("rate", it.rate)
        }
        return array.toString()
    }

    fun rowsOf(node: JsonNode): List<RateRow> =
        node.values().map {
            RateRow(
                it.get("row").asInt(),
                it.get("baseCurrency").asString(),
                it.get("quoteCurrency").asString(),
                LocalDate.parse(it.get("date").asString()),
                it.get("rate").asString(),
            )
        }

    fun resultJson(result: RateDryRunResult): String {
        val root = mapper.createObjectNode()
        val rejected = root.putArray("rejected")
        result.rejected.forEach {
            val node = rejected.addObject()
            node.put("row", it.row)
            node.put("reason", it.reason.name)
            node.put("field", it.field)
        }
        val changes = root.putArray("changes")
        result.changes.forEach {
            val node = changes.addObject()
            node.put("baseCurrency", it.baseCurrency)
            node.put("quoteCurrency", it.quoteCurrency)
            node.put("date", it.date.toString())
            it.oldRate?.let { old -> node.put("oldRate", old.toPlainString()) }
            node.put("newRate", it.newRate.toPlainString())
        }
        return root.toString()
    }

    fun resultOf(node: JsonNode): RateDryRunResult =
        RateDryRunResult(
            rejected =
                node.get("rejected").values().map {
                    RejectedRateRow(
                        it.get("row").asInt(),
                        RateRowRejection.valueOf(it.get("reason").asString()),
                        it.get("field").asString(),
                    )
                },
            changes =
                node.get("changes").values().map {
                    RateChange(
                        it.get("baseCurrency").asString(),
                        it.get("quoteCurrency").asString(),
                        LocalDate.parse(it.get("date").asString()),
                        text(it, "oldRate")?.let(::BigDecimal),
                        BigDecimal(it.get("newRate").asString()),
                    )
                },
        )
}

/** TPL-11. The dry run id of each rate import record (`masterdata.rate_import.dry_run_id`). */
class JooqRateImportDryRunLinks(
    private val dsl: DSLContext,
) : RateImportDryRunLinks {
    override fun link(
        importId: String,
        dryRunId: String,
    ) {
        val linked =
            dsl
                .update(RATE_IMPORT)
                .set(RATE_IMPORT.DRY_RUN_ID, dryRunId)
                .where(RATE_IMPORT.IMPORT_ID.eq(importId), RATE_IMPORT.DRY_RUN_ID.isNull)
                .execute()
        check(linked == 1) { "no rate import record $importId took its dry run id" }
    }

    override fun dryRunOf(importId: String): String? =
        dsl
            .select(RATE_IMPORT.DRY_RUN_ID)
            .from(RATE_IMPORT)
            .where(RATE_IMPORT.IMPORT_ID.eq(importId))
            .fetchOne()
            ?.value1()
}
