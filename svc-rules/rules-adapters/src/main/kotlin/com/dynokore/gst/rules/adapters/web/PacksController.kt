package com.dynokore.gst.rules.adapters.web

import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.rules.adapters.packs.EngineVersion
import com.dynokore.gst.rules.adapters.persistence.ArmedPackLookup
import com.dynokore.gst.rules.adapters.persistence.IMPORT_REJECTED_CODE
import com.dynokore.gst.rules.adapters.persistence.JooqMappingImportRecordStore
import com.dynokore.gst.rules.adapters.persistence.JooqMappingPackStore
import com.dynokore.gst.rules.adapters.persistence.JooqPackCorrectionStore
import com.dynokore.gst.rules.adapters.persistence.JooqPackOperationAudit
import com.dynokore.gst.rules.adapters.persistence.JooqRateSourceAcceptanceStore
import com.dynokore.gst.rules.adapters.persistence.MappingImportRecordRow
import com.dynokore.gst.rules.adapters.persistence.PackCallBinding
import com.dynokore.gst.rules.adapters.web.MappingPackMapping.activationOf
import com.dynokore.gst.rules.adapters.web.MappingPackMapping.approvalOf
import com.dynokore.gst.rules.adapters.web.MappingPackMapping.entryOf
import com.dynokore.gst.rules.adapters.web.MappingPackMapping.problemBody
import com.dynokore.gst.rules.adapters.web.MappingPackMapping.refusalOf
import com.dynokore.gst.rules.adapters.web.MappingPackMapping.statusOf
import com.dynokore.gst.rules.application.AcceptEntryCommand
import com.dynokore.gst.rules.application.AcceptRateSource
import com.dynokore.gst.rules.application.AcceptRateSourceCommand
import com.dynokore.gst.rules.application.AcceptRateSourceResult
import com.dynokore.gst.rules.application.AcknowledgePackDelta
import com.dynokore.gst.rules.application.AcknowledgePackDeltaResult
import com.dynokore.gst.rules.application.AcknowledgementPermissionPort
import com.dynokore.gst.rules.application.ActivateCommand
import com.dynokore.gst.rules.application.ActivePacksOutcome
import com.dynokore.gst.rules.application.ApproveRegulatoryPack
import com.dynokore.gst.rules.application.ArmRegulatoryPack
import com.dynokore.gst.rules.application.ArmRegulatoryPackResult
import com.dynokore.gst.rules.application.CodeCataloguePort
import com.dynokore.gst.rules.application.CompleteDeltaReader
import com.dynokore.gst.rules.application.DeltaAcknowledgement
import com.dynokore.gst.rules.application.DraftCommand
import com.dynokore.gst.rules.application.ImportRegulatoryPack
import com.dynokore.gst.rules.application.ImportStatusAnswer
import com.dynokore.gst.rules.application.ListActiveRegulatoryPacks
import com.dynokore.gst.rules.application.MapTaxCodeCommand
import com.dynokore.gst.rules.application.MappingBundleRule
import com.dynokore.gst.rules.application.MappingPackAuthoring
import com.dynokore.gst.rules.application.MappingPackBundleDiff
import com.dynokore.gst.rules.application.MappingPackBundleDiffResult
import com.dynokore.gst.rules.application.MappingPackChange
import com.dynokore.gst.rules.application.MappingPackResult
import com.dynokore.gst.rules.application.PackActionCommand
import com.dynokore.gst.rules.application.PackCorrectionPermissionPort
import com.dynokore.gst.rules.application.PackCurrencyMonitor
import com.dynokore.gst.rules.application.RefusalReason
import com.dynokore.gst.rules.application.RegistryRowReader
import com.dynokore.gst.rules.application.ReprocessPopulation
import com.dynokore.gst.rules.application.ReprocessPopulationResult
import com.dynokore.gst.rules.application.ReprocessingRunState
import com.dynokore.gst.rules.application.RollbackPack
import com.dynokore.gst.rules.application.RollbackPackResult
import com.dynokore.gst.rules.application.TenantReviewPolicyReader
import com.dynokore.gst.rules.application.WithdrawAcceptanceCommand
import com.dynokore.gst.rules.contract.api.MappingPacksApi
import com.dynokore.gst.rules.contract.api.RegulatoryPacksApi
import com.dynokore.gst.rules.contract.model.AcceptRateSourceRequest
import com.dynokore.gst.rules.contract.model.AcceptSourceClassEntryRequest
import com.dynokore.gst.rules.contract.model.ActivateMappingPackRequest
import com.dynokore.gst.rules.contract.model.ActivatePackRequest
import com.dynokore.gst.rules.contract.model.ActiveRegulatoryPack
import com.dynokore.gst.rules.contract.model.ActiveRegulatoryPackPage
import com.dynokore.gst.rules.contract.model.DraftMappingPackRequest
import com.dynokore.gst.rules.contract.model.ImportMappingSpreadsheetRequest
import com.dynokore.gst.rules.contract.model.ImportRegulatoryPackRequest
import com.dynokore.gst.rules.contract.model.MapTaxCodeRequest
import com.dynokore.gst.rules.contract.model.MappingEntry
import com.dynokore.gst.rules.contract.model.MappingEntryPage
import com.dynokore.gst.rules.contract.model.MappingImportRecord
import com.dynokore.gst.rules.contract.model.MappingImportRecordPage
import com.dynokore.gst.rules.contract.model.MappingImportRecordRejectedRowsInner
import com.dynokore.gst.rules.contract.model.MappingPack
import com.dynokore.gst.rules.contract.model.MappingPackBundlePart
import com.dynokore.gst.rules.contract.model.MappingPackDiff
import com.dynokore.gst.rules.contract.model.PackDeltaAcknowledgement
import com.dynokore.gst.rules.contract.model.RateSourceAcceptance
import com.dynokore.gst.rules.contract.model.RegulatoryPack
import com.dynokore.gst.rules.contract.model.ReprocessingRun
import com.dynokore.gst.rules.contract.model.SubmitForApprovalRequest
import com.dynokore.gst.rules.contract.model.WithdrawSourceClassAcceptanceRequest
import com.dynokore.gst.rules.domain.pack.GraceEnd
import com.dynokore.gst.rules.domain.pack.GraceWindow
import com.dynokore.gst.rules.domain.pack.PackLayers.MAPPING_PACK_TYPE
import com.dynokore.gst.rules.domain.pack.PackStatus
import com.dynokore.gst.rules.domain.pack.SourceClass
import com.dynokore.gst.rules.domain.resolution.TransactionDate
import com.dynokore.platform.rulepackkernel.PackType
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.replica.StructureReplica
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.io.ByteArrayResource
import org.springframework.core.io.Resource
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * The mapping pack and regulatory pack APIs of the rules contract (TPL-08); 501 until the task that implements an
 * operation (operations.tsv) overrides it.
 * The dry-run operations are in `DryRunsApi` (tag `dry-runs`), implemented by `DryRunsController`.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // one handler per operation; the wired use cases
@RestController
open class PacksController(
    private val listActive: ListActiveRegulatoryPacks,
    private val authoring: MappingPackAuthoring,
    private val packs: JooqMappingPackStore,
    private val tenants: TenantContext,
    private val transactions: TransactionRunner,
    private val engineVersion: EngineVersion,
    private val imports: MappingSpreadsheetImports,
    private val importRecords: JooqMappingImportRecordStore,
    private val catalogues: CodeCataloguePort,
    private val clock: Clock,
    private val approvals: ApproveRegulatoryPack,
    private val importer: ImportRegulatoryPack,
    private val currency: PackCurrencyMonitor,
    private val arming: ArmRegulatoryPack,
    private val deltaAcknowledgements: AcknowledgePackDelta,
    private val rollback: RollbackPack,
    private val reprocessing: ReprocessPopulation,
    private val corrections: JooqPackCorrectionStore,
    private val structure: ObjectProvider<StructureReplica>,
    private val bundleDiff: MappingPackBundleDiff,
    private val armedPacks: ArmedPackLookup,
    private val permissions: PackCorrectionPermissionPort,
    private val storedAcknowledgements: StoredPackDeltaAcknowledgements,
    private val rateSourceAcceptance: AcceptRateSource,
    private val rateSourceAcceptances: JooqRateSourceAcceptanceStore,
    private val operationAudit: JooqPackOperationAudit,
) : MappingPacksApi,
    RegulatoryPacksApi {
    /** The armed regulatory packs of the platform layer for the installer; the caller check is the generated one. */
    override fun listActiveRegulatoryPacks(
        limit: Int,
        cursor: String?,
    ): ResponseEntity<ActiveRegulatoryPackPage> =
        when (val outcome = listActive.handle(limit, cursor)) {
            is ActivePacksOutcome.Page -> {
                ResponseEntity.ok(
                    ActiveRegulatoryPackPage(
                        items =
                            outcome.items.map {
                                ActiveRegulatoryPack(
                                    packType = it.packType,
                                    version = it.version,
                                    status = ActiveRegulatoryPack.Status.forValue(it.status),
                                    minEngineVersion = it.minEngineVersion,
                                    effectiveFrom = it.effectiveFrom,
                                    effectiveTo = it.effectiveTo,
                                )
                            },
                        nextCursor = outcome.nextCursor,
                    ),
                )
            }

            ActivePacksOutcome.MalformedCursor -> {
                throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "cursor is malformed")
            }

            ActivePacksOutcome.InvalidLimit -> {
                throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "limit must be 1..500")
            }
        }

    // ---- the mapping pack authoring and sign-off operations (INV-T-4972) ----

    /** A refusal of a mapping pack command or read as the API-20 envelope. */
    @ExceptionHandler(MappingRefusal::class)
    fun refuse(refusal: MappingRefusal): ResponseEntity<String> =
        ResponseEntity
            .status(refusal.status)
            .header("Content-Type", "application/problem+json")
            .body(problemBody(refusal, correlationId()))

    /** A body that does not match the contract (unknown enum value, malformed JSON) is SRT-001; nothing is stored. */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(e: HttpMessageNotReadableException): ResponseEntity<String> =
        refuse(
            checkNotNull(
                refusalOf(MappingPackResult.Refused(RefusalReason.INPUT_INVALID)),
            ).also { it.addSuppressed(e) },
        )

    /**
     * A request the bean validation of the generated model refuses is 400 SRT-001 in the API-20 envelope; when the
     * refused property is `rows` (the cap of 5,000, API-49) it is 413 and no row has been looked at (INV-AC-3484).
     */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun invalid(e: MethodArgumentNotValidException): ResponseEntity<String> {
        val overCap = e.bindingResult.fieldErrors.any { it.field == "rows" && it.code == "Size" }
        val refusal =
            if (overCap) {
                MappingSpreadsheetRules.overCap()
            } else {
                checkNotNull(refusalOf(MappingPackResult.Refused(RefusalReason.INPUT_INVALID)))
            }
        return refuse(refusal.also { it.addSuppressed(e) })
    }

    override fun draftMappingPack(
        idempotencyKey: UUID,
        draftMappingPackRequest: DraftMappingPackRequest,
    ): ResponseEntity<MappingPack> =
        transactions.inTransaction {
            val label = draftMappingPackRequest.label
            if (packs.labelTaken(label)) throw labelTaken()
            val packId = newPackId()
            // The driver error is wrapped by either translator; the test is SQLSTATE 23505 plus the key name.
            val result =
                runCatching {
                    authoring.draft(
                        DraftCommand(
                            actor(),
                            draftMappingPackRequest.entityRef.orEmpty(),
                            packId,
                            tenants.current(),
                            label,
                        ),
                    )
                }.getOrElse { throw lineageKeyOr(it) }
            done(result)
            ResponseEntity.status(HttpStatus.CREATED).body(packAnswer(packId, withApprovals = false))
        }

    override fun getMappingPack(
        packId: String,
        entityRef: String?,
    ): ResponseEntity<MappingPack> =
        transactions.inTransaction {
            sameEntity(packId, entityRef)
            ResponseEntity.ok(packAnswer(packId, withApprovals = true, withCounts = true, withClientNote = true))
        }

    override fun listMappingPackEntries(
        packId: String,
        entityRef: String?,
        limit: Int,
        cursor: String?,
        sourceClass: String?,
        accepted: Boolean?,
    ): ResponseEntity<MappingEntryPage> =
        transactions.inTransaction {
            sameEntity(packId, entityRef)
            val wanted = sourceClass?.let { sourceClassOrRefuse(it) }
            val rows = packs.entryViews(packId, cursor, limit + 1, wanted, accepted)
            val page = rows.take(limit).map(::entryOf)
            ResponseEntity.ok(MappingEntryPage(page, if (rows.size > limit) page.last().entryId else null))
        }

    override fun mapTaxCode(
        packId: String,
        idempotencyKey: UUID,
        mapTaxCodeRequest: MapTaxCodeRequest,
    ): ResponseEntity<MappingEntry> =
        transactions.inTransaction {
            val request = mapTaxCodeRequest
            done(
                authoring.mapTaxCode(
                    MapTaxCodeCommand(
                        actor(),
                        request.entityRef.orEmpty(),
                        packId,
                        request.internalTaxCode,
                        request.irasCode,
                        sourceClassOrRefuse(request.sourceClass.value),
                        request.schemeTag?.value,
                    ),
                ),
            )
            ResponseEntity.status(HttpStatus.CREATED).body(entryAnswer(packId, request.internalTaxCode))
        }

    override fun acceptSourceClassEntry(
        packId: String,
        entryId: String,
        idempotencyKey: UUID,
        acceptSourceClassEntryRequest: AcceptSourceClassEntryRequest,
    ): ResponseEntity<MappingEntry> =
        transactions.inTransaction {
            val request = acceptSourceClassEntryRequest
            // the pack row is locked first, so the prior state read here is the one this call replaces
            val before = operationAudit.beforeAcceptance(packId, entryId)
            done(
                authoring.acceptEntry(
                    AcceptEntryCommand(
                        actor(),
                        request.entityRef.orEmpty(),
                        packId,
                        entryId,
                        request.rationale,
                        request.expiresOn,
                    ),
                ),
            )
            operationAudit.recordAcceptance(before, packId, entryId, request.rationale)
            ResponseEntity.ok(entryAnswer(packId, entryId))
        }

    /**
     * The accepting user withdraws the acceptance of one entry before the pack is approved (INV-REQ-729 behaviour 4,
     * owner ruling UI-14 A). The permission, the ownership check and every refusal are the use case's; a refusal stores
     * nothing, and no acceptance in force answers 200 with the entry and changes nothing.
     */
    override fun withdrawSourceClassAcceptance(
        packId: String,
        entryId: String,
        idempotencyKey: UUID,
        withdrawSourceClassAcceptanceRequest: WithdrawSourceClassAcceptanceRequest,
    ): ResponseEntity<MappingEntry> =
        transactions.inTransaction {
            done(
                authoring.withdrawAcceptance(
                    WithdrawAcceptanceCommand(
                        actor(),
                        withdrawSourceClassAcceptanceRequest.entityRef.orEmpty(),
                        packId,
                        entryId,
                    ),
                ),
            )
            ResponseEntity.ok(entryAnswer(packId, entryId))
        }

    /**
     * The acceptance of one INFERRED rate source for the tenant of the call (INV-T-24951; INV-REQ-504). The accepting
     * user is the authenticated user ID, never a body field. The permission and every check are the use case's, and a
     * refusal stores nothing.
     */
    override fun acceptRateSource(
        sourceId: String,
        idempotencyKey: UUID,
        acceptRateSourceRequest: AcceptRateSourceRequest,
    ): ResponseEntity<RateSourceAcceptance> =
        transactions.inTransaction {
            val command =
                AcceptRateSourceCommand(
                    tenants.current(),
                    actor(),
                    sourceId,
                    acceptRateSourceRequest.rationale,
                    acceptRateSourceRequest.expiresOn,
                )
            when (val result = rateSourceAcceptance.accept(command)) {
                is AcceptRateSourceResult.Accepted -> {
                    ResponseEntity.ok(acceptanceAnswer(result))
                }

                is AcceptRateSourceResult.NotPermitted -> {
                    val forbidden = MappingPackResult.Forbidden(ErrorCode.SRT_004, "the action is not permitted")
                    throw checkNotNull(refusalOf(forbidden))
                }

                is AcceptRateSourceResult.Refused -> {
                    throw checkNotNull(refusalOf(MappingPackResult.Refused(result.reason, names = result.names)))
                }
            }
        }

    private fun acceptanceAnswer(result: AcceptRateSourceResult.Accepted) =
        result.acceptance.let {
            RateSourceAcceptance(
                sourceId = it.sourceId,
                rationale = it.rationale,
                expiresOn = it.expiresOn,
                acceptedBy = it.acceptedBy,
                acceptedAt = rateSourceAcceptances.acceptedAt(it.tenant, it.sourceId),
            )
        }

    override fun submitForApproval(
        packId: String,
        idempotencyKey: UUID,
        entityRef: String?,
        submitForApprovalRequest: SubmitForApprovalRequest?,
    ): ResponseEntity<MappingPack> =
        transactions.inTransaction {
            val command =
                PackActionCommand(actor(), entityRef.orEmpty(), packId, submitForApprovalRequest?.clientNote)
            repeatable(authoring.submit(command), PackStatus.SUBMITTED)
            ResponseEntity.ok(packAnswer(packId, withApprovals = false, withClientNote = true))
        }

    override fun approvePack(
        packId: String,
        idempotencyKey: UUID,
        entityRef: String?,
    ): ResponseEntity<MappingPack> =
        transactions.inTransaction {
            repeatable(authoring.approve(PackActionCommand(actor(), entityRef.orEmpty(), packId)), PackStatus.APPROVED)
            ResponseEntity.ok(packAnswer(packId, withApprovals = true))
        }

    /**
     * The approval of a STAGED regulatory pack (INV-T-4975; INV-REQ-489). The approver is the authenticated user ID;
     * the permission decision, the no-self-approval rule and the dry-run check are the use case's, and a refusal
     * changes nothing.
     */
    override fun approveRegulatoryPack(
        packType: String,
        version: String,
        idempotencyKey: UUID,
    ): ResponseEntity<RegulatoryPack> {
        // No transaction here: the store binds the platform tenant and opens its own, one for each call.
        RegulatoryPackApprovalMapping.refusalOf(approvals.execute(packType, version, actor()))?.let { throw it }
        return ResponseEntity.ok(RegulatoryPackApprovalMapping.approved(packType, version))
    }

    /**
     * The calling tenant's acknowledgement of its own dry-run delta (INV-T-4977; INV-REQ-858, INV-REQ-952). The
     * acknowledging user is the authenticated user ID; the permission decision and every precondition are the use
     * case's, and a refusal writes nothing. The registry status does not change.
     */
    override fun acknowledgePackDelta(
        packType: String,
        version: String,
        idempotencyKey: UUID,
    ): ResponseEntity<RegulatoryPack> {
        val result =
            PackCallBinding.bind(actor(), idempotencyKey) {
                deltaAcknowledgements.execute(tenants.current().toString(), packType, version, actor())
            }
        RegulatoryPackArmingMapping.refusalOf(result)?.let { throw it }
        val acknowledged = result as AcknowledgePackDeltaResult.Acknowledged
        return ResponseEntity.ok(RegulatoryPackArmingMapping.acknowledged(packType, version, acknowledged))
    }

    /**
     * The calling tenant's stored acknowledgement of one pack (INV-T-27762; INV-REQ-1008). A read: it never writes. The
     * tenant is the tenant of the call, never one taken from the path; no row is 404 NOT_FOUND, a missing permission
     * is 403 SRT-004 and reads nothing.
     */
    override fun getPackDeltaAcknowledgement(
        packType: String,
        version: String,
    ): ResponseEntity<PackDeltaAcknowledgement> =
        when (val found = storedAcknowledgements.read(tenants.current().toString(), packType, version, actor())) {
            StoredPackDeltaAcknowledgement.Denied -> {
                throw ClosedErrorCode.ACCESS_DENIED.let {
                    MappingRefusal(
                        it.httpStatus,
                        it.code,
                        it.title,
                        DENIED_READ,
                    )
                }
            }

            StoredPackDeltaAcknowledgement.NotFound -> {
                throw ClosedErrorCode.NOT_FOUND.let { MappingRefusal(it.httpStatus, it.code, it.title, null) }
            }

            is StoredPackDeltaAcknowledgement.Found -> {
                ResponseEntity.ok(
                    PackDeltaAcknowledgement(
                        packType = found.row.packType,
                        version = found.row.version,
                        acknowledgedBy = found.row.acknowledgedBy,
                        acknowledgedAt = found.row.acknowledgedAt.atOffset(ZoneOffset.UTC),
                        graceWindowEnd = found.graceWindowEnd,
                    ),
                )
            }
        }

    /**
     * Arms an APPROVED regulatory pack behind the two-phase fence (INV-T-4977; INV-REQ-1166). No transaction is opened
     * here: the arming store binds the platform tenant and opens its own. A fence abort is written once at WARN
     * (NIST SP 800-92) and answers 422 RUL-005; `PackCurrencyMonitor.packActivated()` runs only after the commit of
     * ARMED and its failure never changes the 200.
     */
    override fun armRegulatoryPack(
        packType: String,
        version: String,
        idempotencyKey: UUID,
        activatePackRequest: ActivatePackRequest,
    ): ResponseEntity<RegulatoryPack> {
        val effectiveFrom = activatePackRequest.effectiveFrom
        val result =
            PackCallBinding.bind(actor(), idempotencyKey) {
                arming.execute(packType, version, effectiveFrom, actor())
            }
        if (result is ArmRegulatoryPackResult.Aborted) {
            LoggerFactory.getLogger(PacksController::class.java).warn(
                "regulatory pack activation abandoned: packType={} version={} failed={} missing={} armingFailed={}",
                result.packType,
                result.version,
                result.failed.sorted(),
                result.missing.sorted(),
                result.armingFailed,
            )
        }
        RegulatoryPackArmingMapping.refusalOf(result)?.let { throw it }
        runCatching { currency.packActivated() }
            .onFailure { LoggerFactory.getLogger(PacksController::class.java).warn("DEP-001 evaluation failed", it) }
        return ResponseEntity.ok(RegulatoryPackArmingMapping.armed(packType, version, effectiveFrom))
    }

    /**
     * Import steps 1 to 3 of a signed bundle (INV-T-4976; INV-REQ-1078): 201 with the staged pack, or the error of the
     * failing step (DEP-002, DEP-003, RUL-005). The import finishes inside the request, so the 202 of the contract is
     * not produced here. No transaction is opened here: the store opens its own, and a failed import keeps its record.
     */
    override fun importRegulatoryPack(
        idempotencyKey: UUID,
        importRegulatoryPackRequest: ImportRegulatoryPackRequest,
    ): ResponseEntity<RegulatoryPack> {
        val request = importRegulatoryPackRequest
        val result = importer.execute(request.packType, request.version, request.bundleHash, actor())
        RegulatoryPackImportMapping.refusalOf(result)?.let { throw it }
        return ResponseEntity.status(HttpStatus.CREATED).body(
            RegulatoryPack(
                packType = request.packType,
                version = request.version,
                status = RegulatoryPack.Status.STAGED,
            ),
        )
    }

    /** The status of an import: IMPORTING, STAGED, FAILED with its code, or the registry status of an earlier pack. */
    override fun getRegulatoryPack(
        packType: String,
        version: String,
    ): ResponseEntity<RegulatoryPack> {
        val answer = importer.status(packType, version, actor())
        RegulatoryPackImportMapping.refusalOf(answer)?.let { throw it }
        return ResponseEntity.ok(
            RegulatoryPackImportMapping.packOf(packType, version, (answer as ImportStatusAnswer.Found).status),
        )
    }

    override fun activateMappingPack(
        packId: String,
        idempotencyKey: UUID,
        activateMappingPackRequest: ActivateMappingPackRequest,
    ): ResponseEntity<MappingPack> {
        val answer = activated(packId, idempotencyKey, activateMappingPackRequest)
        // DEP-001 clears at activation (INV-REQ-1080): evaluated after the commit, under its own platform binding.
        runCatching { currency.packActivated() }
            .onFailure { LoggerFactory.getLogger(PacksController::class.java).warn("DEP-001 evaluation failed", it) }
        return answer
    }

    private fun activated(
        packId: String,
        idempotencyKey: UUID,
        activateMappingPackRequest: ActivateMappingPackRequest,
    ): ResponseEntity<MappingPack> =
        transactions.inTransaction {
            val request = activateMappingPackRequest
            val minEngineVersion =
                engineVersion.current() ?: throw unavailable("the engine version of this build is unknown")
            val before = operationAudit.beforeActivation(packId)
            repeatable(
                authoring.activate(
                    ActivateCommand(
                        actor(),
                        request.entityRef.orEmpty(),
                        packId,
                        request.effectiveFrom,
                        null,
                        minEngineVersion,
                    ),
                ),
                PackStatus.ARMED,
            )
            operationAudit.recordActivation(before, packId, idempotencyKey)
            ResponseEntity.ok(packAnswer(packId, withApprovals = true, withActivation = true))
        }

    // ---- the mapping spreadsheet round trip (INV-T-4973; INV-REQ-831, INV-REQ-833) ----

    override fun importMappingSpreadsheet(
        idempotencyKey: UUID,
        importMappingSpreadsheetRequest: ImportMappingSpreadsheetRequest,
    ): ResponseEntity<MappingPack> {
        val request = importMappingSpreadsheetRequest
        val command =
            MappingSpreadsheetRules.commandOf(
                actor(),
                request.fileHash,
                request.fileName,
                request.rows,
                request.rowCount,
                request.entityRef,
            )
        // a rejected re-import commits its record, so the refusal is thrown after the transaction, not inside it
        val (answer, refusal) =
            transactions.inTransaction {
                when (val outcome = imports.import(command)) {
                    is ImportOutcome.Created -> {
                        operationAudit.recordImport(outcome.packId, idempotencyKey)
                        packAnswer(outcome.packId, withApprovals = false, withCounts = true) to null
                    }

                    is ImportOutcome.Rejected -> {
                        null to MappingSpreadsheetRules.rejection(outcome.rows)
                    }

                    ImportOutcome.Forbidden -> {
                        null to
                            checkNotNull(
                                refusalOf(
                                    MappingPackResult.Forbidden(ErrorCode.SRT_004, "the action is not permitted"),
                                ),
                            )
                    }

                    ImportOutcome.Unavailable -> {
                        null to unavailable("the IRAS catalogue is not readable")
                    }
                }
            }
        refusal?.let { throw it }
        return ResponseEntity.status(HttpStatus.CREATED).body(answer)
    }

    override fun exportMappingPack(
        packId: String,
        entityRef: String?,
    ): ResponseEntity<Resource> =
        transactions.inTransaction {
            sameEntity(packId, entityRef)
            val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
            val catalogue =
                catalogues.catalogueAt(tenants.current(), TransactionDate(today))
                    ?: throw unavailable("the IRAS catalogue is not readable")
            val entries =
                packs
                    .entryViews(packId, null, Int.MAX_VALUE, null, null)
                    .map { ExportedEntry(it.internalTaxCode, it.irasCode, it.sourceClass, it.citation) }
            val file = MappingSpreadsheetCsv.export(entries, catalogue)
            ResponseEntity
                .ok()
                .contentType(MediaType("text", "csv", Charsets.UTF_8))
                .header("Content-Disposition", "attachment; filename=\"mapping-pack-$packId.csv\"")
                .body(ByteArrayResource(file.toByteArray(Charsets.UTF_8)))
        }

    /**
     * The diff of a bundle part against the tenant's active mapping pack (INV-T-26960; INV-REQ-1128 behaviour 4).
     * Read-only: the permission `mapping-pack.author` is decided per request first, then the entries of the active
     * pack are read and compared by the use case; no store write and no audit entry.
     */
    override fun diffMappingPackBundle(mappingPackBundlePart: MappingPackBundlePart): ResponseEntity<MappingPackDiff> {
        if (!permissions.mayDo(actor(), MAPPING_PACK_AUTHOR)) {
            throw closed(ClosedErrorCode.ACCESS_DENIED, "the diff is not permitted")
        }
        return transactions.inTransaction {
            val active = activeRules()
            val activeByCode = active.groupBy { it.internalTaxCode }
            // A member the part leaves out (absent or null) is not supplied and is never a change (RFC 7396 absence
            // rule): it takes the active value before the use case compares; an empty string is a supplied value.
            val proposed =
                mappingPackBundlePart.propertyEntries.map {
                    val held = activeByCode[it.internalTaxCode]?.singleOrNull()
                    MappingBundleRule(
                        it.internalTaxCode,
                        it.description ?: held?.description.orEmpty(),
                        it.irasCode,
                        it.rate ?: held?.rate.orEmpty(),
                        it.sourceClass.value,
                        it.citation ?: held?.citation,
                    )
                }
            when (val result = bundleDiff.diff(proposed, active)) {
                is MappingPackBundleDiffResult.Changes -> {
                    ResponseEntity.ok(MappingPackDiff(result.changes.map(::changeOf)))
                }

                is MappingPackBundleDiffResult.DuplicateInternalTaxCode -> {
                    check(result.side == MappingPackBundleDiffResult.Side.BUNDLE) { "the active pack repeats a code" }
                    throw checkNotNull(refusalOf(MappingPackResult.Refused(RefusalReason.INPUT_INVALID)))
                }
            }
        }
    }

    /** The rules of the active mapping pack of the bound tenant as the export shows them; none when none is active. */
    private fun activeRules(): List<MappingBundleRule> {
        val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        val version =
            armedPacks.resolve(PackType(MAPPING_PACK_TYPE), tenants.current(), today)?.takeIf {
                it.tenant == tenants.current()
            } ?: return emptyList()
        val catalogue =
            catalogues.catalogueAt(tenants.current(), TransactionDate(today))
                ?: throw unavailable("the IRAS catalogue is not readable")
        return packs.entryViews(version.manifest.packId.value, null, Int.MAX_VALUE, null, null).map {
            val code = catalogue.entryOf(it.irasCode)
            MappingBundleRule(
                it.internalTaxCode,
                code?.group.orEmpty(),
                it.irasCode,
                code?.annexERate.orEmpty(),
                it.sourceClass.name,
                it.citation,
            )
        }
    }

    private fun changeOf(change: MappingPackChange) =
        com.dynokore.gst.rules.contract.model.MappingPackChange(
            path = change.path,
            change =
                com.dynokore.gst.rules.contract.model.MappingPackChange.Change
                    .forValue(change.change.name),
            current = change.current,
            proposed = change.proposed,
        )

    override fun listMappingImportRecords(
        fileHash: String,
        entityRef: String?,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<MappingImportRecordPage> =
        transactions.inTransaction {
            val entity =
                entityRef?.takeIf { it.isNotBlank() }
                    ?: throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "entityRef is required")
            if (limit < 1) throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "limit must be 1..500")
            val after =
                cursor?.let {
                    importRecords.find(entity, fileHash, it)
                        ?: throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "cursor is malformed")
                }
            val rows = importRecords.list(entity, fileHash, after, limit + 1)
            val page = rows.take(limit).map(::recordOf)
            ResponseEntity.ok(MappingImportRecordPage(page, if (rows.size > limit) page.last().importId else null))
        }

    private fun recordOf(row: MappingImportRecordRow) =
        MappingImportRecord(
            importId = row.importId,
            importedAt = row.importedAt,
            actorRef = row.actor,
            fileHash = row.fileHash,
            fileName = row.fileName,
            rowCount = row.rowCount,
            dryRunResult = MappingImportRecord.DryRunResult.forValue(row.dryRun.name),
            appliedCount = row.appliedCount,
            rejectedRows = row.rejectedRows.map { MappingImportRecordRejectedRowsInner(it, IMPORT_REJECTED_CODE) },
            packId = row.packId,
        )

    private fun correlationId(): String =
        CorrelationContext.currentCorrelationId()?.value ?: UUID.randomUUID().toString()

    /**
     * Supersedes the armed pack of [packType] by an effective-dated reversal (INV-T-4978; INV-REQ-962, INV-REQ-1002).
     * The request names the pack type and the date only: the registry transaction of the use case locks the current
     * active row `FOR UPDATE`, and the date comparison and the supersede run inside it. The permission decision
     * (`regulatory-pack.rollback`) and every precondition are the use case's, and a refusal writes nothing. The
     * superseding row records the acting user ID and `RulePackActivated` goes out through the outbox in the same
     * transaction.
     */
    @Suppress("ThrowsCount") // one closed refusal per outcome of the use case
    override fun rollbackPack(
        packType: String,
        idempotencyKey: UUID,
        activatePackRequest: ActivatePackRequest,
    ): ResponseEntity<RegulatoryPack> {
        val effectiveFrom = activatePackRequest.effectiveFrom
        val actor = actor()
        val result =
            try {
                corrections.correct(packType, actor) { bad ->
                    rollback.execute(packType, bad, effectiveFrom, actor, REGULATORY_PACK_ROLLBACK)
                }
            } catch (_: JooqPackCorrectionStore.StaleCorrectionException) {
                throw closed(ClosedErrorCode.STALE_AGGREGATE, "the active pack changed during the rollback")
            }
        val row =
            when (result) {
                is RollbackPackResult.Created -> {
                    result.row
                }

                is RollbackPackResult.Repeated -> {
                    result.row
                }

                RollbackPackResult.Denied -> {
                    throw closed(ClosedErrorCode.ACCESS_DENIED, "the rollback is not permitted")
                }

                RollbackPackResult.NotFound -> {
                    throw closed(ClosedErrorCode.NOT_FOUND, null)
                }

                is RollbackPackResult.Refused -> {
                    throw closed(ClosedErrorCode.CONTRACT_VIOLATION, result.reason::class.simpleName)
                }
            }
        return ResponseEntity.ok(RegulatoryPackArmingMapping.armed(packType, row.version, row.effectiveFrom))
    }

    /**
     * Starts the reprocessing of the affected population under the armed superseding pack of [packType] (INV-T-4978;
     * INV-REQ-1003, INV-REQ-1004): 202 with the run. The entities are the bound tenant's, not retired, read from the
     * structure replica; an unsynced replica or a tenant with no entity is 503 SRT-013 with nothing written.
     */
    @Suppress("ThrowsCount") // one closed refusal per outcome of the use case
    override fun reprocessPopulation(
        packType: String,
        idempotencyKey: UUID,
    ): ResponseEntity<ReprocessingRun> {
        val replica =
            structure.ifAvailable?.takeIf { it.isSynced() }
                ?: throw unavailable("the entity structure is not available")
        val entities =
            replica
                .entitiesOf(tenants.current())
                .filterValues { !it.retired }
                .keys
                .sorted()
        if (entities.isEmpty()) throw unavailable("the tenant holds no entity to reprocess")
        val version = corrections.supersedingVersionOf(packType).orEmpty()
        val result =
            transactions.inTransaction {
                reprocessing.start(packType, version, entities, actor(), REGULATORY_PACK_REPROCESS)
            }
        val run =
            when (result) {
                is ReprocessPopulationResult.Started -> {
                    result.run
                }

                is ReprocessPopulationResult.Resumed -> {
                    result.run
                }

                ReprocessPopulationResult.Denied -> {
                    throw closed(ClosedErrorCode.ACCESS_DENIED, "the reprocessing is not permitted")
                }

                ReprocessPopulationResult.NoSupersedingPackArmed -> {
                    throw closed(ClosedErrorCode.STALE_AGGREGATE, "no superseding pack is armed")
                }
            }
        return ResponseEntity
            .accepted()
            .body(ReprocessingRun(packType = run.packType, version = run.version, status = statusOf(run.state)))
    }

    private fun closed(
        code: ClosedErrorCode,
        detail: String?,
    ) = MappingRefusal(code.httpStatus, code.code, code.title, detail)

    companion object {
        /** The scoped permission of `rollbackPack`: equals `x-operation.permission` of the pinned contract. */
        const val REGULATORY_PACK_ROLLBACK = "regulatory-pack.rollback"

        /** The scoped permission of `reprocessPopulation`: equals `x-operation.permission` of the pinned contract. */
        const val REGULATORY_PACK_REPROCESS = "regulatory-pack.reprocess"

        /** The scoped permission of `diffMappingPackBundle`: equals `x-operation.permission` of the pinned contract. */
        const val MAPPING_PACK_AUTHOR = "mapping-pack.author"
    }

    private fun actor(): String = checkNotNull(tenants.currentActor()) { "no actor is bound" }

    private fun done(result: MappingPackResult) {
        refusalOf(result)?.let { throw it }
    }

    /**
     * A repeat of a command whose pack already stands in the status the command leads to is a 200 with the current
     * state and stores nothing (contract `repeatKey`, INV-REQ-380). The use case checks the permission and the entity
     * before the lifecycle, so a repeat without the permission is still refused, and any other status stays a conflict.
     */
    private fun repeatable(
        result: MappingPackResult,
        target: PackStatus,
    ) {
        val repeat =
            result is MappingPackResult.Refused && result.reason == RefusalReason.LIFECYCLE && result.status == target
        if (!repeat) done(result)
    }

    /** True when [failure] or a cause is the unique violation (SQLSTATE 23505) of the lineage key of the registry. */
    private fun lineageKeyOr(e: Throwable): Throwable =
        if (violatesLineageKey(e)) labelTaken().also { it.addSuppressed(e) } else e

    private fun violatesLineageKey(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.any {
            it is java.sql.SQLException &&
                it.sqlState == UNIQUE_VIOLATION &&
                it.message.orEmpty().contains(LINEAGE_KEY)
        }

    /** A request that names an entity other than the pack's is refused like a missing permission (contract text). */
    private fun sameEntity(
        packId: String,
        entityRef: String?,
    ) {
        val pack = packs.find(packId) ?: throw checkNotNull(refusalOf(MappingPackResult.NotFound))
        if (entityRef != null && entityRef != pack.entityRef) {
            throw checkNotNull(refusalOf(MappingPackResult.Forbidden(ErrorCode.SRT_004, "the action is not permitted")))
        }
    }

    private fun sourceClassOrRefuse(value: String): SourceClass =
        SourceClass.entries.firstOrNull { it.name == value }
            ?: throw checkNotNull(refusalOf(MappingPackResult.Refused(RefusalReason.INPUT_INVALID)))

    private fun entryAnswer(
        packId: String,
        entryId: String,
    ): MappingEntry =
        entryOf(
            checkNotNull(packs.entry(packId, entryId)) {
                "entry $entryId vanished inside its transaction"
            },
        )

    private fun packAnswer(
        packId: String,
        withApprovals: Boolean,
        withCounts: Boolean = false,
        withActivation: Boolean = false,
        withClientNote: Boolean = false,
    ): MappingPack {
        val view = checkNotNull(packs.view(packId)) { "pack $packId vanished inside its transaction" }
        val approvals = if (withApprovals) packs.approvals(packId) else emptyList()
        val entityRef = packs.find(packId)?.entityRef
        return MappingPack(
            packId = packId,
            status = statusOf(view.status),
            entityRef = entityRef,
            effectiveFrom = view.effectiveFrom,
            entryCount = view.entryCount.takeIf { withCounts },
            nonPrimaryCount = view.nonPrimaryCount.takeIf { withCounts },
            unacceptedNonPrimaryCount = view.unacceptedNonPrimaryCount.takeIf { withCounts },
            packVersion = view.packVersion,
            // on the answers of submitForApproval and getMappingPack only, as the contract states
            clientNote = view.clientNote.takeIf { withClientNote },
            approvals = approvals.map(::approvalOf).takeIf { it.isNotEmpty() },
            activation =
                activationOf(view.noDistinctApprover).takeIf {
                    withActivation ||
                        (withCounts && view.status.name == ARMED)
                },
        )
    }

    private fun newPackId(): String =
        "MAP-" +
            UUID
                .randomUUID()
                .toString()
                .take(PACK_ID_HEX)
                .uppercase()
}

private const val PACK_ID_HEX = 8
private const val ARMED = "ARMED"
private const val UNIQUE_VIOLATION = "23505"
private const val LINEAGE_KEY = "pack_registry_lineage_key"

private fun statusOf(state: ReprocessingRunState): ReprocessingRun.Status =
    if (state == ReprocessingRunState.COMPLETE) ReprocessingRun.Status.COMPLETE else ReprocessingRun.Status.RUNNING

private const val DENIED_READ = "the operation is not permitted"

/** The answer of the stored-acknowledgement read; a refusal reads or writes nothing further. */
sealed interface StoredPackDeltaAcknowledgement {
    data object Denied : StoredPackDeltaAcknowledgement

    data object NotFound : StoredPackDeltaAcknowledgement

    data class Found(
        val row: DeltaAcknowledgement,
        val graceWindowEnd: LocalDate?,
    ) : StoredPackDeltaAcknowledgement
}

/** The read side of the delta acknowledgement store: no write is reachable through it (CQS). */
fun interface DeltaAcknowledgementReader {
    fun find(
        tenantId: String,
        packType: String,
        version: String,
    ): DeltaAcknowledgement?
}

/**
 * The tenant's stored acknowledgement of a pack (INV-T-27762). The permission is the one of `acknowledgePackDelta`,
 * decided per request; `graceWindowEnd` comes from the same `GraceWindow.endsOn` inputs as `AcknowledgePackDelta`
 * and is absent when no end exists.
 */
class StoredPackDeltaAcknowledgements(
    private val permission: AcknowledgementPermissionPort,
    private val acknowledgements: DeltaAcknowledgementReader,
    private val registry: RegistryRowReader,
    private val deltas: CompleteDeltaReader,
    private val policies: TenantReviewPolicyReader,
    private val clock: Clock,
) {
    fun read(
        tenantId: String,
        packType: String,
        version: String,
        actor: String,
    ): StoredPackDeltaAcknowledgement {
        if (!permission.mayAcknowledge(actor)) return StoredPackDeltaAcknowledgement.Denied
        val row = acknowledgements.find(tenantId, packType, version)
        return if (row == null) {
            StoredPackDeltaAcknowledgement.NotFound
        } else {
            StoredPackDeltaAcknowledgement.Found(row, graceWindowEnd(tenantId, packType, version))
        }
    }

    private fun graceWindowEnd(
        tenantId: String,
        packType: String,
        version: String,
    ): LocalDate? {
        val registryRow = registry.find(packType, version)
        val completedAt = registryRow?.let { deltas.completedAt(tenantId, packType, version) }
        if (registryRow == null || completedAt == null) return null
        val p = policies.read(tenantId)
        val end =
            GraceWindow.endsOn(
                p.form,
                completedAt.atZone(clock.zone).toLocalDate(),
                registryRow.effectiveFrom,
                p.stored,
                p.maximum,
            )
        return (end as? GraceEnd.Ends)?.on
    }
}
