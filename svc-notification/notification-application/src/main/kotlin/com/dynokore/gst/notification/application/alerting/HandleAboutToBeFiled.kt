package com.dynokore.gst.notification.application.alerting

import com.dynokore.gst.notification.domain.alerting.AboutToBeFiled
import com.dynokore.gst.notification.domain.alerting.AboutToBeFiledDecision
import com.dynokore.gst.notification.domain.alerting.AboutToBeFiledDraft
import com.dynokore.gst.notification.domain.alerting.AboutToBeFiledInput
import com.dynokore.platform.tenancykernel.TenantId

/**
 * The effective first-alert days of the DEADLINE policy of the entity: its thresholdDays when set, otherwise the
 * calendar-pack default (INV-REQ-80, INV-REQ-1117). Null when neither is known.
 */
interface FirstAlertDays {
    fun of(
        tenant: TenantId,
        entityRef: String,
    ): Int?
}

/** Raises one about-to-be-filed alert from a draft; recipients and channels come from the entity's policy behind it. */
interface AboutToBeFiledSink {
    fun raise(draft: AboutToBeFiledDraft)
}

/** Once-per-period ledger of raised about-to-be-filed alerts. */
interface AboutToBeFiledLedger {
    /** True exactly once per tenant, entity and period. */
    fun claim(
        tenant: TenantId,
        entityRef: String,
        periodRef: String,
    ): Boolean
}

sealed class HandleAboutToBeFiledResult(
    val kind: String,
) {
    data object Raised : HandleAboutToBeFiledResult("RAISED")

    data object AlreadyRaised : HandleAboutToBeFiledResult("ALREADY_RAISED")

    data class Withheld(
        val reason: String,
    ) : HandleAboutToBeFiledResult("WITHHELD")
}

/**
 * Decides the about-to-be-filed alert with [AboutToBeFiled], once per period (INV-REQ-79). The threshold is read
 * first and a missing or negative value throws (fail closed: the threshold trigger always fires, INV-REQ-1113).
 * Runs in the caller's transaction.
 */
class HandleAboutToBeFiled(
    private val firstAlertDays: FirstAlertDays,
    private val ledger: AboutToBeFiledLedger,
    private val sink: AboutToBeFiledSink,
) {
    fun handle(
        tenant: TenantId,
        input: AboutToBeFiledInput,
    ): HandleAboutToBeFiledResult {
        val days =
            firstAlertDays.of(tenant, input.entityRef)
                ?: error("No first-alert days for entity ${input.entityRef}")
        check(days >= 0) { "First-alert days must be at least 0 for entity ${input.entityRef}" }
        return when (val decision = AboutToBeFiled.decide(input, days)) {
            is AboutToBeFiledDecision.Withhold -> {
                HandleAboutToBeFiledResult.Withheld(decision.reason.name)
            }

            is AboutToBeFiledDecision.Raise -> {
                if (ledger.claim(tenant, input.entityRef, input.periodRef)) {
                    sink.raise(decision.draft)
                    HandleAboutToBeFiledResult.Raised
                } else {
                    HandleAboutToBeFiledResult.AlreadyRaised
                }
            }
        }
    }
}
