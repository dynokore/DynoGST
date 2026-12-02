package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.adapters.permission.OperationPermissionKeys
import com.dynokore.gst.masterdata.adapters.persistence.RateDryRunRequired
import com.dynokore.gst.masterdata.adapters.persistence.RateImportDryRunLinks
import com.dynokore.gst.masterdata.application.gapreport.RecordState
import com.dynokore.gst.masterdata.application.permission.TenantPermission
import com.dynokore.gst.masterdata.application.rate.DryRunRateImport
import com.dynokore.gst.masterdata.application.rate.DryRunRateImportCommand
import com.dynokore.gst.masterdata.application.rate.DryRunRateImportOutcome
import com.dynokore.gst.masterdata.application.rate.ImportRates
import com.dynokore.gst.masterdata.application.rate.ImportRatesCommand
import com.dynokore.gst.masterdata.application.rate.ImportRatesOutcome
import com.dynokore.gst.masterdata.application.rate.RateDryRunRecord
import com.dynokore.gst.masterdata.application.rate.RateDryRunStore
import com.dynokore.gst.masterdata.application.rate.RateImportRecord
import com.dynokore.gst.masterdata.application.rate.RateRow
import com.dynokore.gst.masterdata.application.rate.ReadRateImportRecord
import com.dynokore.gst.masterdata.application.rate.RejectedRateRow
import com.dynokore.gst.masterdata.application.rate.ReviewedRateDryRun
import com.dynokore.gst.masterdata.contract.model.ErrorEnvelope
import com.dynokore.gst.masterdata.contract.model.ImportRatesRequest
import com.dynokore.gst.masterdata.contract.model.ImportRecord
import com.dynokore.gst.masterdata.contract.model.ImportRecordDateRange
import com.dynokore.gst.masterdata.contract.model.ImportResult
import com.dynokore.gst.masterdata.contract.model.OperationState
import com.dynokore.gst.masterdata.contract.model.RateDryRunResult
import com.dynokore.gst.masterdata.contract.model.RateDryRunResultPreview
import com.dynokore.gst.masterdata.contract.model.RateDryRunResultPreviewChangesInner
import com.dynokore.gst.masterdata.contract.model.RateDryRunStatus
import com.dynokore.gst.masterdata.contract.model.RejectedRow
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import tools.jackson.databind.ObjectMapper
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.gst.masterdata.application.rate.RateDryRunResult as DomainDryRunResult

/**
 * `importRates` and the rate path of `getImportRecord` (INV-T-18775, INV-REQ-506, INV-REQ-833). The permission
 * `exchange-rate.import` is decided first through the replica (403 SRT-004, nothing changes); then the entity is
 * required (`entityRef` present and not blank, else 400 SRT-001); the use case decides the election and the approval
 * on every row date. The command carries `rangeFrom` = `dateRange.from` and no basis. A finished load answers 201
 * with the `ImportResult`; a load held beyond the wait answers 202 with the RUNNING `ImportRecord`; an exception of
 * the work is answered with the API-20 internal error envelope and the record is FAILED.
 *
 * An apply needs a reviewed dry run (INV-T-28563, INV-REQ-506): a file the file rules accept is refused 422 MDM-019,
 * before any record or rate is written, unless [reviewed] permits its `dryRunId` ([ReviewedRateImportStore]). A file
 * the file rules refuse keeps their own code (MDM-012, MDM-013, SRT-001); no dry run of it can succeed.
 */
@Suppress("LongParameterList") // the ports of one controller
class RateImport(
    private val imports: ReviewedImports,
    private val reviewed: ReviewedRateDryRun,
    private val links: RateImportDryRunLinks,
    private val tx: TransactionRunner,
    private val reader: ReadRateImportRecord,
    private val permission: TenantPermission,
    private val tenants: TenantContext,
    private val mapper: ObjectMapper,
    private val audit: RateImportAudit,
) {
    /**
     * The `ImportRecord` of a rate import of the caller, or null when the caller has no such record (the counterparty
     * path then runs). The caller must hold `exchange-rate.import` (403 SRT-004).
     */
    fun readRecord(importId: String): ResponseEntity<ImportRecord>? {
        val actor = tenants.currentActor().orEmpty()
        val record = reader.handle(importId, actor) ?: return null
        if (!permission.holds(actor, OperationPermissionKeys.EXCHANGE_RATE_IMPORT)) {
            throw ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
        }
        return ResponseEntity.ok(importRecord(record, tx.inTransaction { links.dryRunOf(importId) }))
    }

    @Suppress("ThrowsCount") // permission, entity, dry run, then the work's failure: each a distinct API refusal
    fun handle(
        request: ImportRatesRequest,
        idempotencyKey: UUID,
    ): ResponseEntity<ImportResult> {
        val actor = permission.importer(tenants)
        val command = rateFileCommand(request, actor, entityOf(request))
        val reviewedId = request.dryRunId?.takeIf { reviewed.permits(it, command) }
        // read on the request thread: the load runs on the long-command executor
        val trace = ImportAuditTrace.current()
        val outcome =
            try {
                imports.recordingOnly(reviewedId).handle(command) { stored ->
                    audit.imported(actor, command.entity, command.importId, idempotencyKey, trace, stored)
                }
            } catch (_: RateDryRunRequired) {
                throw RateWireCodes.dryRunRequired()
            } catch (
                @Suppress("TooGenericExceptionCaught") _: Exception,
            ) {
                // the record is FAILED; the caller gets the API-20 envelope, no detail (API-22)
                throw ApiRefusal(ClosedErrorCode.INTERNAL_ERROR)
            }
        return answer(command.importId, reviewedId, outcome)
    }

    @Suppress("ThrowsCount") // each outcome is one distinct API answer or refusal
    private fun answer(
        importId: String,
        dryRunId: String?,
        outcome: ImportRatesOutcome,
    ): ResponseEntity<ImportResult> {
        RateWireCodes.refusal(outcome)?.let { throw it }
        return when (outcome) {
            is ImportRatesOutcome.Loaded -> {
                ResponseEntity.status(HttpStatus.CREATED).body(
                    ImportResult(importId, outcome.stored, outcome.rejected.size),
                )
            }

            // refused above by RateWireCodes.refusal; listed so that a new member fails to compile here
            is ImportRatesOutcome.Running -> {
                throw LongCommandAccepted(
                    importRecord(outcome.record, dryRunId),
                    "/internal/v1/masterdata/imports/${outcome.record.importId}",
                    RETRY_AFTER_SECONDS,
                )
            }

            ImportRatesOutcome.SourceNotElected,
            ImportRatesOutcome.SourceNotApproved,
            ImportRatesOutcome.RowCountMismatch,
            -> {
                error("refusal outcome without a wire code")
            }
        }
    }

    private fun importRecord(
        record: RateImportRecord,
        dryRunId: String?,
    ): ImportRecord =
        ImportRecord(
            dryRunId = dryRunId,
            importId = record.importId,
            importKind = ImportRecord.ImportKind.RATES,
            state = OperationState.valueOf(record.state.name),
            startedAt = record.startedAt.atOffset(ZoneOffset.UTC),
            actorRef = record.actor,
            completedAt = record.completedAt?.atOffset(ZoneOffset.UTC),
            source = record.source,
            dateRange = ImportRecordDateRange(record.rangeFrom, record.rangeTo),
            result =
                if (record.state == RecordState.SUCCEEDED) {
                    ImportResult(record.importId, checkNotNull(record.appliedCount), checkNotNull(record.failedCount))
                } else {
                    null
                },
            rejectedRows = record.rejectedRows?.map(::rejectedRow),
            error = record.error?.let { mapper.readValue(it, ErrorEnvelope::class.java) },
        )

    private companion object {
        const val RETRY_AFTER_SECONDS = 2L
    }
}

/** The apply use case of one request: it records, and so applies, only under [reviewedDryRunId] (null: it refuses). */
fun interface ReviewedImports {
    fun recordingOnly(reviewedDryRunId: String?): ImportRates
}

/**
 * `dryRunRateImport` and `getRateImportDryRun` (INV-T-28563, INV-REQ-506, API-17). Both decide
 * `exchange-rate.import` first (403 SRT-004). The dry run then requires the entity as `importRates` does and applies
 * the same file rules; it stores no rate and publishes no event. The read answers only the principal that started the
 * dry run: another actor's, another tenant's (row-level security) and an unknown id are all 404, as for the
 * counterparty dry run. The read has no `entityRef` in the contract.
 */
@Suppress("LongParameterList") // the ports of two operations
class RateDryRuns(
    private val dryRun: DryRunRateImport,
    private val store: RateDryRunStore,
    private val tx: TransactionRunner,
    private val permission: TenantPermission,
    private val tenants: TenantContext,
    private val mapper: ObjectMapper,
) {
    @Suppress("ThrowsCount") // each outcome is one distinct API answer or refusal
    fun start(request: ImportRatesRequest): ResponseEntity<RateDryRunResult> {
        val actor = permission.importer(tenants)
        val file = rateFileCommand(request, actor, entityOf(request))
        val outcome =
            try {
                dryRun.handle(
                    DryRunRateImportCommand(
                        entity = file.entity,
                        actor = file.actor,
                        source = file.source,
                        rangeFrom = file.rangeFrom,
                        fileHash = file.fileHash,
                        rowCount = file.rowCount,
                        rows = file.rows,
                    ),
                )
            } catch (
                @Suppress("TooGenericExceptionCaught") _: Exception,
            ) {
                // the record is FAILED; the caller gets the API-20 envelope, no detail (API-22)
                throw ApiRefusal(ClosedErrorCode.INTERNAL_ERROR)
            }
        return when (outcome) {
            is DryRunRateImportOutcome.Recorded -> {
                recorded(outcome)
            }

            DryRunRateImportOutcome.SourceNotElected -> {
                refuse(ImportRatesOutcome.SourceNotElected)
            }

            DryRunRateImportOutcome.SourceNotApproved -> {
                refuse(ImportRatesOutcome.SourceNotApproved)
            }

            DryRunRateImportOutcome.RowCountMismatch -> {
                refuse(ImportRatesOutcome.RowCountMismatch)
            }
        }
    }

    fun read(dryRunId: String): ResponseEntity<RateDryRunStatus> {
        val actor = permission.importer(tenants)
        val record =
            tx.inTransaction { store.find(dryRunId) }?.takeIf { it.actor == actor }
                ?: throw ApiRefusal(ClosedErrorCode.NOT_FOUND)
        return ResponseEntity.ok(status(record))
    }

    private fun recorded(outcome: DryRunRateImportOutcome.Recorded): ResponseEntity<RateDryRunResult> {
        val status = status(outcome.record)
        if (outcome.finished) return ResponseEntity.ok(checkNotNull(status.result))
        throw LongCommandAccepted(
            status,
            "/internal/v1/masterdata/exchange-rates/import/dry-runs/${outcome.record.dryRunId}",
            RETRY_AFTER_SECONDS,
        )
    }

    /** The dry run and the apply refuse a file with the same code: the one mapping of [RateWireCodes.refusal]. */
    private fun refuse(outcome: ImportRatesOutcome): Nothing = throw checkNotNull(RateWireCodes.refusal(outcome))

    private fun status(record: RateDryRunRecord): RateDryRunStatus =
        RateDryRunStatus(
            dryRunId = record.dryRunId,
            state = OperationState.valueOf(record.state.name),
            startedAt = record.startedAt.atOffset(ZoneOffset.UTC),
            completedAt = record.completedAt?.atOffset(ZoneOffset.UTC),
            result = record.result?.takeIf { record.state == RecordState.SUCCEEDED }?.let { result(record, it) },
            error = record.error?.let { mapper.readValue(it, ErrorEnvelope::class.java) },
        )

    private fun result(
        record: RateDryRunRecord,
        result: DomainDryRunResult,
    ) = RateDryRunResult(
        dryRunId = record.dryRunId,
        fileHash = record.fileHash,
        rowCount = record.rowCount,
        validCount = result.validCount,
        rejectedRows = result.rejected.map(::rejectedRow),
        preview =
            RateDryRunResultPreview(
                createCount = result.createCount,
                supersedeCount = result.supersedeCount,
                changes =
                    result.changes.map {
                        RateDryRunResultPreviewChangesInner(
                            currency = it.baseCurrency,
                            date = it.date,
                            newRate = it.newRate,
                            oldRate = it.oldRate,
                        )
                    },
            ),
    )

    private companion object {
        const val RETRY_AFTER_SECONDS = 2L
    }
}

private const val QUOTE_CURRENCY = "SGD"

/** The permission of the three rate-file operations, decided first (403 SRT-004); returns the acting user id. */
private fun TenantPermission.importer(tenants: TenantContext): String {
    val actor = tenants.currentActor().orEmpty()
    if (!holds(actor, OperationPermissionKeys.EXCHANGE_RATE_IMPORT)) {
        throw ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
    }
    return actor
}

/** The entity rule of `importRates` and its dry run: `entityRef` present and not blank, else 400 SRT-001. */
private fun entityOf(request: ImportRatesRequest): String =
    request.entityRef?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "entityRef is required")

/** One mapping of the request for the dry run and the apply, so that equal requests give equal files. */
private fun rateFileCommand(
    request: ImportRatesRequest,
    actor: String,
    entityRef: String,
): ImportRatesCommand {
    val rows =
        request.rows.orEmpty().mapIndexed { index, row ->
            RateRow(index + 1, row.currency, QUOTE_CURRENCY, row.date, row.rate.toPlainString())
        }
    return ImportRatesCommand(
        entity = entityRef,
        actor = actor,
        source = request.source,
        rangeFrom = request.dateRange.from,
        rangeTo = request.dateRange.to,
        importId = "IMP-" + UUID.randomUUID(),
        fileHash = request.fileHash.orEmpty(),
        rowCount = request.rowCount ?: rows.size,
        rows = rows,
    )
}

private fun rejectedRow(row: RejectedRateRow): RejectedRow {
    val code = RateWireCodes.rowCode(row.reason)
    return RejectedRow(row.row, code.code, code.condition, row.field)
}
