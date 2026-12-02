package com.dynokore.gst.notification.domain.alerting

import java.time.LocalDate

/** Trigger names of the notification contract (alert trigger) for the about-to-be-filed alert (INV-REQ-79). */
const val TRIGGER_READINESS_CHECK_INVOKED = "READINESS_CHECK_INVOKED"
const val TRIGGER_RETURN_FIGURES_UPLOADED = "RETURN_FIGURES_UPLOADED"

/** The facts of one entity and period at [evaluatedOn]; a signal date is null while the signal has not happened. */
data class AboutToBeFiledInput(
    val entityRef: String,
    val periodRef: String,
    val filingDueDate: LocalDate,
    val evaluatedOn: LocalDate,
    val unsubmittedInScope: Int,
    val readinessInvokedOn: LocalDate?,
    val returnFiguresUploadedOn: LocalDate?,
) {
    init {
        require(entityRef.isNotBlank()) { "entityRef must not be blank" }
        require(periodRef.isNotBlank()) { "periodRef must not be blank" }
        require(unsubmittedInScope >= 0) { "unsubmittedInScope must be at least 0" }
    }
}

data class AboutToBeFiledDraft(
    val alertClass: AlertClass,
    val trigger: String,
    val entityRef: String,
    val periodRef: String,
    val raisedOn: LocalDate,
)

enum class AboutToBeFiledWithhold {
    NOTHING_UNSUBMITTED,
    NOT_ABOUT_TO_BE_FILED,
}

sealed interface AboutToBeFiledDecision {
    data class Raise(
        val draft: AboutToBeFiledDraft,
    ) : AboutToBeFiledDecision

    data class Withhold(
        val reason: AboutToBeFiledWithhold,
    ) : AboutToBeFiledDecision
}

/**
 * Decides the about-to-be-filed DEADLINE alert (INV-REQ-79): a return is about to be filed from the earliest of the
 * filing due date minus [decide]'s thresholdDays, the readiness check invocation, or the return figures upload,
 * and only while unsubmitted in-scope documents remain. Pure: reads only its arguments, holds no number of days.
 */
object AboutToBeFiled {
    fun decide(
        input: AboutToBeFiledInput,
        thresholdDays: Int,
    ): AboutToBeFiledDecision {
        require(thresholdDays >= 0) { "thresholdDays must be at least 0" }
        // Listed in the tie order; minByOrNull keeps the first of equal start dates.
        val first =
            listOfNotNull(
                TRIGGER_DUE_DATE_THRESHOLD to input.filingDueDate.minusDays(thresholdDays.toLong()),
                input.readinessInvokedOn?.let { TRIGGER_READINESS_CHECK_INVOKED to it },
                input.returnFiguresUploadedOn?.let { TRIGGER_RETURN_FIGURES_UPLOADED to it },
            ).filter { !it.second.isAfter(input.evaluatedOn) }
                .minByOrNull { it.second }
        return when {
            input.unsubmittedInScope == 0 -> {
                AboutToBeFiledDecision.Withhold(AboutToBeFiledWithhold.NOTHING_UNSUBMITTED)
            }

            first == null -> {
                AboutToBeFiledDecision.Withhold(AboutToBeFiledWithhold.NOT_ABOUT_TO_BE_FILED)
            }

            else -> {
                AboutToBeFiledDecision.Raise(
                    AboutToBeFiledDraft(
                        alertClass = AlertClass.DEADLINE,
                        trigger = first.first,
                        entityRef = input.entityRef,
                        periodRef = input.periodRef,
                        raisedOn = input.evaluatedOn,
                    ),
                )
            }
        }
    }
}
