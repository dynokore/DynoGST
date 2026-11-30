package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.application.rate.EnterRate
import com.dynokore.gst.masterdata.application.rate.EnterRateCommand
import com.dynokore.gst.masterdata.application.rate.EnterRateOutcome
import com.dynokore.gst.masterdata.application.rate.RateStore
import com.dynokore.gst.masterdata.contract.model.EnterRateRequest
import com.dynokore.gst.masterdata.contract.model.ExchangeRate
import com.dynokore.gst.masterdata.contract.model.RateProvenance
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

/**
 * `enterRate` (INV-T-18774, INV-REQ-506): manual entry of one missing rate with evidence. The permission
 * `exchange-rate.enter` is decided first by [EnterRate] through the replica; a denied caller gets 403 SRT-004 and
 * nothing is stored. The request has no revision: the service assigns it, and a lost race on the unique key answers
 * 409 SRT-008 with nothing stored (a retry by the client is answered 201). The quote currency is SGD (the pair is
 * written BASE/SGD, INV-T-18916). A stored rate and its one audit entry ([ManualRateEntryAudit]) commit in one
 * transaction (INV-T-30520, INV-REQ-2588); every other outcome writes no entry.
 */
@Suppress("LongParameterList") // the use case, the audit write and the transaction around both
class ManualRateEntry(
    private val enter: EnterRate,
    private val tenants: TenantContext,
    private val clock: Clock,
    private val tx: TransactionRunner,
    private val rates: RateStore,
    private val audit: ManualRateEntryAudit,
) {
    fun handle(
        request: EnterRateRequest,
        idempotencyKey: UUID,
    ): ResponseEntity<ExchangeRate> {
        validate(request)
        val caller =
            tenants
                .currentActor()
                ?.takeIf { it.isNotBlank() && it.length <= PersonRef.MAX }
                ?.let(::PersonRef)
                ?: throw ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
        val command =
            EnterRateCommand(
                caller = caller,
                source = request.source,
                baseCurrency = request.currency,
                quoteCurrency = QUOTE_CURRENCY,
                date = request.date,
                rate = request.rate,
                evidenceRef = request.evidenceRef,
            )
        return answer(entered(command, idempotencyKey))
    }

    /** The use case and, for a stored rate only, its audit entry: a failed write leaves nothing committed. */
    private fun entered(
        command: EnterRateCommand,
        idempotencyKey: UUID,
    ): EnterRateOutcome =
        tx.inTransaction {
            val outcome = enter.handle(command)
            if (outcome is EnterRateOutcome.Stored) record(command.caller, idempotencyKey, outcome)
            outcome
        }

    private fun record(
        caller: PersonRef,
        idempotencyKey: UUID,
        stored: EnterRateOutcome.Stored,
    ) {
        val rate = stored.rate
        // the earlier record is named by the stored revision, never by "latest": a concurrent entry cannot change it
        val previous =
            if (rate.revision == 1) {
                null
            } else {
                rates
                    .history(rate.source, rate.baseCurrency, rate.quoteCurrency, rate.date)
                    .single { it.revision == rate.revision - 1 }
            }
        audit.entered(caller.value, idempotencyKey, rate, previous)
    }

    /** A total `when` over [EnterRateOutcome]: a new member fails to compile. */
    private fun answer(outcome: EnterRateOutcome): ResponseEntity<ExchangeRate> =
        when (outcome) {
            is EnterRateOutcome.Stored -> {
                ResponseEntity.status(HttpStatus.CREATED).body(
                    ExchangeRate(
                        currency = outcome.rate.baseCurrency,
                        date = outcome.rate.date,
                        source = outcome.rate.source,
                        rate = outcome.rate.rate,
                        provenance =
                            RateProvenance(
                                kind = RateProvenance.Kind.MANUAL,
                                loadedAt = clock.instant().atOffset(ZoneOffset.UTC),
                                evidenceRef = outcome.rate.evidenceRef,
                            ),
                    ),
                )
            }

            EnterRateOutcome.EvidenceRequired -> {
                throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "evidenceRef is required")
            }

            EnterRateOutcome.Forbidden -> {
                throw ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
            }

            EnterRateOutcome.RevisionConflict -> {
                throw ApiRefusal(ClosedErrorCode.STALE_AGGREGATE)
            }
        }

    /** The shape the domain requires, refused as 400 SRT-001 before the use case runs. */
    private fun validate(request: EnterRateRequest) {
        val invalid =
            when {
                !CURRENCY.matches(request.currency) -> "currency"
                request.source.isBlank() -> "source"
                request.rate.signum() <= 0 -> "rate"
                else -> null
            }
        if (invalid != null) throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, invalid)
    }

    private companion object {
        const val QUOTE_CURRENCY = "SGD"
        val CURRENCY = Regex("^[A-Z]{3}$")
    }
}
