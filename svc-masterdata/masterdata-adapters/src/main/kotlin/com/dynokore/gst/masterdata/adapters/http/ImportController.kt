package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.application.gapreport.RecordState
import com.dynokore.gst.masterdata.application.imports.DryRunCounterpartyImport
import com.dynokore.gst.masterdata.application.imports.DryRunRecord
import com.dynokore.gst.masterdata.application.imports.ImportCommand
import com.dynokore.gst.masterdata.application.imports.ImportCounterparties
import com.dynokore.gst.masterdata.application.imports.ImportDryRunRefused
import com.dynokore.gst.masterdata.application.imports.ImportProvenance
import com.dynokore.gst.masterdata.application.imports.ImportRecordData
import com.dynokore.gst.masterdata.application.imports.ImportRun
import com.dynokore.gst.masterdata.application.imports.ReadDryRun
import com.dynokore.gst.masterdata.application.imports.ReadImportRecord
import com.dynokore.gst.masterdata.application.permission.MasterdataPermissions
import com.dynokore.gst.masterdata.application.permission.TenantPermission
import com.dynokore.gst.masterdata.contract.api.ImportApi
import com.dynokore.gst.masterdata.contract.model.ApprovedScheme
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunRejectedRow
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunRequest
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunResult
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunResultDuplicatesInner
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunResultPreview
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunResultPreviewChangesInner
import com.dynokore.gst.masterdata.contract.model.CounterpartyDryRunStatus
import com.dynokore.gst.masterdata.contract.model.EnterRateRequest
import com.dynokore.gst.masterdata.contract.model.ErrorEnvelope
import com.dynokore.gst.masterdata.contract.model.ExchangeRate
import com.dynokore.gst.masterdata.contract.model.ImportCounterpartiesRequest
import com.dynokore.gst.masterdata.contract.model.ImportRatesRequest
import com.dynokore.gst.masterdata.contract.model.ImportRecord
import com.dynokore.gst.masterdata.contract.model.ImportResult
import com.dynokore.gst.masterdata.contract.model.OperationState
import com.dynokore.gst.masterdata.contract.model.RateDryRunResult
import com.dynokore.gst.masterdata.contract.model.RateDryRunStatus
import com.dynokore.gst.masterdata.contract.model.RejectedRow
import com.dynokore.gst.masterdata.domain.counterparty.ImportAnalysis
import com.dynokore.gst.masterdata.domain.counterparty.ImportRow
import com.dynokore.gst.masterdata.domain.counterparty.SchemeInput
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.MasterdataErrorCode
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.ObjectMapper
import java.time.ZoneOffset
import java.util.UUID

/**
 * `dryRunRateImport` and `getRateImportDryRun` (INV-T-28563, [RateDryRuns]), `importRates` ([RateImport]),
 * `dryRunCounterpartyImport`, `getCounterpartyImportDryRun`, `importCounterparties` and `getImportRecord`
 * (INV-T-4944, INV-REQ-830, INV-REQ-833). The permission `counterparty-import.run` is the first statement of each
 * operation (INV-Q-17215 A). The actor of an import is the token's principal, never a request field. A long command
 * that outlasts `x-timeout` answers 202 with `Location` and `Retry-After` and the RUNNING record (API-17).
 */
@Suppress("LongParameterList", "TooManyFunctions") // one handler per operation of the generated interface
@RestController
// open: the generated API interface is @Validated, so Spring proxies the controller
open class ImportController(
    private val dryRun: DryRunCounterpartyImport,
    private val readDryRun: ReadDryRun,
    private val import: ImportCounterparties,
    private val readImport: ReadImportRecord,
    private val permission: TenantPermission,
    private val tenants: TenantContext,
    private val mapper: ObjectMapper,
    private val rates: ManualRateEntry,
    private val rateImport: RateImport,
    private val rateDryRuns: RateDryRuns,
    private val audit: ImportOperationAudit,
    private val tx: TransactionRunner,
) : ImportApi {
    override fun dryRunRateImport(
        idempotencyKey: UUID,
        importRatesRequest: ImportRatesRequest,
    ): ResponseEntity<RateDryRunResult> = rateDryRuns.start(importRatesRequest)

    override fun getRateImportDryRun(dryRunId: String): ResponseEntity<RateDryRunStatus> = rateDryRuns.read(dryRunId)

    override fun importRates(
        idempotencyKey: UUID,
        importRatesRequest: ImportRatesRequest,
    ): ResponseEntity<ImportResult> = rateImport.handle(importRatesRequest, idempotencyKey)

    override fun enterRate(
        idempotencyKey: UUID,
        enterRateRequest: EnterRateRequest,
    ): ResponseEntity<ExchangeRate> = rates.handle(enterRateRequest, idempotencyKey)

    override fun dryRunCounterpartyImport(
        idempotencyKey: UUID,
        counterpartyDryRunRequest: CounterpartyDryRunRequest,
    ): ResponseEntity<CounterpartyDryRunResult> {
        allowed()
        val request = counterpartyDryRunRequest
        val rows = request.rows ?: CounterpartyChangeMapping.invalid("rows is required")
        if (rows.size > MAX_ROWS) throw ApiRefusal(ClosedErrorCode.REQUEST_TOO_LARGE)
        if (request.rowCount != rows.size) CounterpartyChangeMapping.invalid("rowCount does not match rows")
        val actor = tenants.currentActor().orEmpty()
        val answer =
            dryRun.handle(
                actor,
                request.fileHash,
                rows.map {
                    ImportRow(
                        it.counterpartyRef,
                        it.uen,
                        it.legalName,
                        it.addressLine1,
                        it.postalCode,
                        importSchemes(it.approvedSchemes),
                    )
                },
            )
        val status = dryRunStatus(answer.record)
        if (answer.finished) return ResponseEntity.ok(checkNotNull(status.result))
        throw LongCommandAccepted(
            status,
            "/internal/v1/masterdata/counterparties/import/dry-runs/${answer.record.dryRunId}",
            RETRY_AFTER_SECONDS,
        )
    }

    /**
     * The items of one row. The limits of `SchemeStatus` (scheme 1 to 20 characters) and of the evidence reference
     * (256) are checked here, so a row the apply would refuse is refused at the dry run (OWASP ASVS V5).
     */
    private fun importSchemes(items: List<ApprovedScheme>?): List<SchemeInput>? {
        if (items != null) {
            if (items.size > MAX_SCHEMES) CounterpartyChangeMapping.invalid("a row holds at most $MAX_SCHEMES schemes")
            items.forEach {
                if (it.scheme.isBlank() || it.scheme.length > MAX_SCHEME_LENGTH) {
                    CounterpartyChangeMapping.invalid("a scheme is 1 to $MAX_SCHEME_LENGTH characters")
                }
                if ((it.evidenceRef?.length ?: 0) > MAX_EVIDENCE_LENGTH) {
                    CounterpartyChangeMapping.invalid("an evidenceRef is at most $MAX_EVIDENCE_LENGTH characters")
                }
            }
        }
        return CounterpartyChangeMapping.schemes(items)
    }

    override fun getCounterpartyImportDryRun(dryRunId: String): ResponseEntity<CounterpartyDryRunStatus> {
        val actor = allowed()
        // only the starter reads it (API-17): another principal's dry run is answered as an unknown id is
        val record =
            readDryRun.handle(dryRunId)?.takeIf { it.actor == actor } ?: throw ApiRefusal(ClosedErrorCode.NOT_FOUND)
        return ResponseEntity.ok(dryRunStatus(record))
    }

    @Suppress("ThrowsCount") // each throw is one distinct API refusal or answer
    override fun importCounterparties(
        idempotencyKey: UUID,
        importCounterpartiesRequest: ImportCounterpartiesRequest,
    ): ResponseEntity<ImportResult> {
        val actor = allowed()
        val request = importCounterpartiesRequest
        val entity =
            request.entityRef?.trim()?.takeIf { it.isNotEmpty() }
                ?: CounterpartyChangeMapping.invalid("entityRef is required")
        val provided =
            request.providedBy?.let { ImportProvenance.valueOf(it.name) }
                ?: CounterpartyChangeMapping.invalid("providedBy is required")
        // read on the request thread: the load runs on the long-command executor
        val trace = ImportAuditTrace.current()
        val command = ImportCommand(entity, actor, request.dryRunId, request.fileHash, provided)
        val answer = applyImport(command, idempotencyKey, trace)
        val record = answer.record
        if (answer.repeat && record.state != RecordState.FAILED) {
            repeated(actor, entity, record.importId, idempotencyKey, trace)
        }
        return when (record.state) {
            RecordState.SUCCEEDED -> {
                ResponseEntity.status(HttpStatus.CREATED).body(
                    ImportResult(record.importId, checkNotNull(record.appliedCount), checkNotNull(record.failedCount)),
                )
            }

            RecordState.FAILED -> {
                throw storedFailure(checkNotNull(record.error))
            }

            RecordState.RUNNING -> {
                throw LongCommandAccepted(
                    importRecord(record),
                    "/internal/v1/masterdata/imports/${record.importId}",
                    RETRY_AFTER_SECONDS,
                )
            }
        }
    }

    private fun applyImport(
        command: ImportCommand,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
    ): ImportRun =
        try {
            import.handle(command) { importId, appended ->
                audit.counterpartiesImported(
                    command.actor,
                    command.entity,
                    importId,
                    idempotencyKey,
                    trace,
                    appended,
                )
            }
        } catch (_: ImportDryRunRefused) {
            throw MasterdataRefusal(MasterdataErrorCode.IMPORT_DRY_RUN_REFUSED)
        } catch (
            @Suppress("TooGenericExceptionCaught") _: Exception,
        ) {
            // the record is FAILED and nothing was written; the caller gets the API-20 envelope, no detail (API-22)
            throw ApiRefusal(ClosedErrorCode.INTERNAL_ERROR)
        }

    /** A repeat changes nothing; its one entry commits before the answer and its failure fails the call. */
    private fun repeated(
        actor: String,
        entity: String,
        importId: String,
        idempotencyKey: UUID,
        trace: ImportAuditTrace,
    ) = tx.inTransaction { audit.counterpartiesRepeated(actor, entity, importId, idempotencyKey, trace) }

    override fun getImportRecord(importId: String): ResponseEntity<ImportRecord> {
        // a rate import of the caller first (its own permission); otherwise the counterparty path runs unchanged
        rateImport.readRecord(importId)?.let { return it }
        val actor = allowed()
        val record = readImport.handle(importId, actor) ?: throw ApiRefusal(ClosedErrorCode.NOT_FOUND)
        return ResponseEntity.ok(importRecord(record))
    }

    /** The envelope stored with a FAILED record; a code the closed set does not know answers INTERNAL_ERROR. */
    private fun storedFailure(envelope: String): StoredFailure {
        val code = mapper.readTree(envelope).path("code").asString("")
        val known = ClosedErrorCode.entries.firstOrNull { it.code == code } ?: ClosedErrorCode.INTERNAL_ERROR
        return StoredFailure(known, envelope)
    }

    private fun allowed(): String {
        val actor = tenants.currentActor().orEmpty()
        if (!permission.holds(actor, MasterdataPermissions.COUNTERPARTY_IMPORT_RUN)) {
            throw ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
        }
        return actor
    }

    private fun dryRunStatus(record: DryRunRecord): CounterpartyDryRunStatus =
        CounterpartyDryRunStatus(
            dryRunId = record.dryRunId,
            state = OperationState.valueOf(record.state.name),
            startedAt = record.startedAt.atOffset(ZoneOffset.UTC),
            completedAt = record.completedAt?.atOffset(ZoneOffset.UTC),
            result = record.result?.takeIf { record.state == RecordState.SUCCEEDED }?.let { dryRunResult(record, it) },
            error = record.error?.let { mapper.readValue(it, ErrorEnvelope::class.java) },
        )

    private fun dryRunResult(
        record: DryRunRecord,
        a: ImportAnalysis,
    ) = CounterpartyDryRunResult(
        dryRunId = record.dryRunId,
        fileHash = record.fileHash,
        rowCount = record.rowCount,
        validCount = a.validCount,
        rejectedRows = a.rejected.map { CounterpartyDryRunRejectedRow(it.row, it.code, it.message, it.field) },
        duplicates =
            a.duplicates.map {
                CounterpartyDryRunResultDuplicatesInner(
                    it.uen,
                    it.rows,
                    it.existingCounterpartyRef,
                )
            },
        preview =
            CounterpartyDryRunResultPreview(
                a.createCount,
                a.updateCount,
                a.unchangedCount,
                a.changes.map {
                    CounterpartyDryRunResultPreviewChangesInner(
                        uen = it.uen,
                        field = it.field,
                        newValue = it.newValue,
                        counterpartyRef = it.counterpartyRef,
                        oldValue = it.oldValue,
                    )
                },
            ),
    )

    private fun importRecord(record: ImportRecordData): ImportRecord =
        ImportRecord(
            importId = record.importId,
            importKind = ImportRecord.ImportKind.COUNTERPARTIES,
            state = OperationState.valueOf(record.state.name),
            startedAt = record.startedAt.atOffset(ZoneOffset.UTC),
            actorRef = record.actor,
            completedAt = record.completedAt?.atOffset(ZoneOffset.UTC),
            fileHash = record.fileHash,
            dryRunId = record.dryRunId,
            result =
                if (record.state == RecordState.SUCCEEDED) {
                    ImportResult(record.importId, checkNotNull(record.appliedCount), checkNotNull(record.failedCount))
                } else {
                    null
                },
            rejectedRows = record.rejectedRows?.map { RejectedRow(it.row, it.code, it.message, it.field) },
            error = record.error?.let { mapper.readValue(it, ErrorEnvelope::class.java) },
        )

    private companion object {
        const val MAX_ROWS = 5000
        const val MAX_SCHEMES = 10
        const val MAX_SCHEME_LENGTH = 20
        const val MAX_EVIDENCE_LENGTH = 256
        const val RETRY_AFTER_SECONDS = 2L
    }
}
