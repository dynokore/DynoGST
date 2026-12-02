package com.dynokore.gst.notification.application.alerting

import com.dynokore.gst.notification.domain.alerting.AboutToBeFiledDraft
import com.dynokore.gst.notification.domain.alerting.AboutToBeFiledInput
import com.dynokore.gst.notification.domain.alerting.AlertClass
import com.dynokore.gst.notification.domain.alerting.TRIGGER_DUE_DATE_THRESHOLD
import com.dynokore.gst.notification.domain.alerting.TRIGGER_READINESS_CHECK_INVOKED
import com.dynokore.gst.notification.domain.alerting.TRIGGER_RETURN_FIGURES_UPLOADED
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.util.UUID

class HandleAboutToBeFiledTest {
    private val tenant = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000a"))
    private val otherTenant = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000b"))
    private var days: Int? = 10
    private val claims = mutableSetOf<Triple<TenantId, String, String>>()
    private val claimCalls = mutableListOf<Triple<TenantId, String, String>>()
    private val sunk = mutableListOf<AboutToBeFiledDraft>()
    private val order = mutableListOf<String>()

    private val handler =
        HandleAboutToBeFiled(
            firstAlertDays =
                object : FirstAlertDays {
                    override fun of(
                        tenant: TenantId,
                        entityRef: String,
                    ): Int? = days
                },
            ledger =
                object : AboutToBeFiledLedger {
                    override fun claim(
                        tenant: TenantId,
                        entityRef: String,
                        periodRef: String,
                    ): Boolean {
                        order += "claim"
                        val key = Triple(tenant, entityRef, periodRef)
                        claimCalls += key
                        return claims.add(key)
                    }
                },
            sink =
                object : AboutToBeFiledSink {
                    override fun raise(draft: AboutToBeFiledDraft) {
                        order += "raise"
                        sunk += draft
                    }
                },
        )

    private fun input(
        on: Int,
        unsubmitted: Int = 1,
        readiness: Int? = null,
        figures: Int? = null,
    ) = AboutToBeFiledInput(
        entityRef = "E1",
        periodRef = "2026-Q1",
        filingDueDate = LocalDate.of(2026, 4, 30),
        evaluatedOn = LocalDate.of(2026, 4, on),
        unsubmittedInScope = unsubmitted,
        readinessInvokedOn = readiness?.let { LocalDate.of(2026, 4, it) },
        returnFiguresUploadedOn = figures?.let { LocalDate.of(2026, 4, it) },
    )

    private fun draft(
        trigger: String,
        on: Int,
        entity: String = "E1",
        period: String = "2026-Q1",
    ) = AboutToBeFiledDraft(AlertClass.DEADLINE, trigger, entity, period, LocalDate.of(2026, 4, on))

    @Test
    fun `INV-AC-26186 evaluation on 19 Apr gives no alert`() {
        handler.handle(tenant, input(19))
        sunk shouldBe emptyList()
    }

    @Test
    fun `INV-AC-26186 evaluation on 20 Apr gives one threshold alert`() {
        handler.handle(tenant, input(20))
        sunk shouldBe listOf(draft(TRIGGER_DUE_DATE_THRESHOLD, 20))
    }

    @Test
    fun `INV-AC-26187 readiness on 16 Apr raises once and the 20 Apr evaluation adds none`() {
        handler.handle(tenant, input(16, readiness = 16))
        handler.handle(tenant, input(20, readiness = 16))
        sunk shouldBe listOf(draft(TRIGGER_READINESS_CHECK_INVOKED, 16))
    }

    @Test
    fun `first evaluation on 20 Apr with readiness on 16 Apr names the readiness check`() {
        handler.handle(tenant, input(20, readiness = 16))
        sunk shouldBe listOf(draft(TRIGGER_READINESS_CHECK_INVOKED, 20))
    }

    @Test
    fun `the answer moves the start date`() {
        days = 5
        handler.handle(tenant, input(24))
        sunk shouldBe emptyList()
        handler.handle(tenant, input(25))
        sunk shouldBe listOf(draft(TRIGGER_DUE_DATE_THRESHOLD, 25))
        days = 15
        handler.handle(tenant, input(14).copy(entityRef = "E2"))
        sunk.size shouldBe 1
        handler.handle(tenant, input(15).copy(entityRef = "E2"))
        sunk.last() shouldBe draft(TRIGGER_DUE_DATE_THRESHOLD, 15, entity = "E2")
    }

    @Test
    fun `zero unsubmitted gives no draft and no claim`() {
        handler.handle(tenant, input(28, unsubmitted = 0, readiness = 1))
        sunk shouldBe emptyList()
        claimCalls shouldBe emptyList()
    }

    @Test
    fun `no decision to raise gives no claim`() {
        handler.handle(tenant, input(19))
        claimCalls shouldBe emptyList()
    }

    @Test
    fun `return figures alone give RETURN_FIGURES_UPLOADED`() {
        handler.handle(tenant, input(10, figures = 9))
        sunk shouldBe listOf(draft(TRIGGER_RETURN_FIGURES_UPLOADED, 10))
    }

    @Test
    fun `tie order names the threshold first`() {
        handler.handle(tenant, input(20, readiness = 20, figures = 20))
        sunk shouldBe listOf(draft(TRIGGER_DUE_DATE_THRESHOLD, 20))
    }

    @Test
    fun `a future readiness date does not trigger`() {
        handler.handle(tenant, input(10, readiness = 11))
        sunk shouldBe emptyList()
    }

    @Test
    fun `another period, entity or tenant is raised separately`() {
        handler.handle(tenant, input(20))
        handler.handle(tenant, input(20).copy(periodRef = "2026-Q2"))
        handler.handle(tenant, input(20).copy(entityRef = "E2"))
        handler.handle(otherTenant, input(20))
        sunk.size shouldBe 4
    }

    @Test
    fun `the claim is made after the decision and the sink only after the claim`() {
        handler.handle(tenant, input(19))
        order shouldBe emptyList()
        handler.handle(tenant, input(20))
        order shouldBe listOf("claim", "raise")
    }

    @Test
    fun `a missing first-alert value throws with no claim`() {
        days = null
        assertThrows<IllegalStateException> { handler.handle(tenant, input(20)) }
        assertThrows<IllegalStateException> { handler.handle(tenant, input(10, unsubmitted = 0)) }
        claimCalls shouldBe emptyList()
        sunk shouldBe emptyList()
    }

    @Test
    fun `a negative first-alert value throws with no claim`() {
        days = -1
        assertThrows<IllegalStateException> { handler.handle(tenant, input(20)) }
        claimCalls shouldBe emptyList()
    }
}
