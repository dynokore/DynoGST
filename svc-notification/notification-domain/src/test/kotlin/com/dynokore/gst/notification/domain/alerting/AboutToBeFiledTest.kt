package com.dynokore.gst.notification.domain.alerting

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate

class AboutToBeFiledTest {
    private val due = LocalDate.of(2026, 4, 30)

    private fun input(
        on: Int,
        unsubmitted: Int = 1,
        readiness: Int? = null,
        figures: Int? = null,
    ) = AboutToBeFiledInput(
        entityRef = "E1",
        periodRef = "2026-Q1",
        filingDueDate = due,
        evaluatedOn = LocalDate.of(2026, 4, on),
        unsubmittedInScope = unsubmitted,
        readinessInvokedOn = readiness?.let { LocalDate.of(2026, 4, it) },
        returnFiguresUploadedOn = figures?.let { LocalDate.of(2026, 4, it) },
    )

    private fun trigger(decision: AboutToBeFiledDecision): String? =
        (decision as? AboutToBeFiledDecision.Raise)?.draft?.trigger

    @Test
    fun `INV-AC-26186 threshold of 10 days is not reached on 19 Apr`() {
        AboutToBeFiled.decide(input(19), 10) shouldBe
            AboutToBeFiledDecision.Withhold(AboutToBeFiledWithhold.NOT_ABOUT_TO_BE_FILED)
    }

    @Test
    fun `INV-AC-26186 threshold of 10 days raises on 20 Apr`() {
        AboutToBeFiled.decide(input(20), 10) shouldBe
            AboutToBeFiledDecision.Raise(
                AboutToBeFiledDraft(
                    AlertClass.DEADLINE,
                    TRIGGER_DUE_DATE_THRESHOLD,
                    "E1",
                    "2026-Q1",
                    LocalDate.of(2026, 4, 20),
                ),
            )
    }

    @Test
    fun `threshold days move the start date`() {
        trigger(AboutToBeFiled.decide(input(24), 5)) shouldBe null
        trigger(AboutToBeFiled.decide(input(25), 5)) shouldBe TRIGGER_DUE_DATE_THRESHOLD
        trigger(AboutToBeFiled.decide(input(14), 15)) shouldBe null
        trigger(AboutToBeFiled.decide(input(15), 15)) shouldBe TRIGGER_DUE_DATE_THRESHOLD
    }

    @Test
    fun `zero unsubmitted withholds even when every trigger holds`() {
        AboutToBeFiled.decide(input(28, unsubmitted = 0, readiness = 1, figures = 1), 10) shouldBe
            AboutToBeFiledDecision.Withhold(AboutToBeFiledWithhold.NOTHING_UNSUBMITTED)
    }

    @Test
    fun `return figures alone name RETURN_FIGURES_UPLOADED`() {
        trigger(AboutToBeFiled.decide(input(10, figures = 9), 10)) shouldBe TRIGGER_RETURN_FIGURES_UPLOADED
    }

    @Test
    fun `readiness alone names READINESS_CHECK_INVOKED`() {
        trigger(AboutToBeFiled.decide(input(16, readiness = 16), 10)) shouldBe TRIGGER_READINESS_CHECK_INVOKED
    }

    @Test
    fun `earliest start date names the trigger`() {
        trigger(AboutToBeFiled.decide(input(20, readiness = 16), 10)) shouldBe TRIGGER_READINESS_CHECK_INVOKED
        trigger(AboutToBeFiled.decide(input(20, readiness = 18, figures = 17), 10)) shouldBe
            TRIGGER_RETURN_FIGURES_UPLOADED
    }

    @Test
    fun `tie order is threshold then readiness then figures`() {
        trigger(AboutToBeFiled.decide(input(20, readiness = 20), 10)) shouldBe TRIGGER_DUE_DATE_THRESHOLD
        trigger(AboutToBeFiled.decide(input(20, readiness = 18, figures = 18), 10)) shouldBe
            TRIGGER_READINESS_CHECK_INVOKED
    }

    @Test
    fun `a future readiness date does not trigger`() {
        trigger(AboutToBeFiled.decide(input(10, readiness = 11), 10)) shouldBe null
    }

    @Test
    fun `negative threshold and negative unsubmitted are refused`() {
        assertThrows<IllegalArgumentException> { AboutToBeFiled.decide(input(20), -1) }
        assertThrows<IllegalArgumentException> { input(20, unsubmitted = -1) }
    }
}
