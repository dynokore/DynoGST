package com.dynokore.gst.consoleBff.application.override

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PreviewPeriodOverrideTest {
    private val tenant = "t1"
    private val holder = "u-holder"
    private val nonHolder = "u-other"

    private fun row(
        id: String,
        code: String,
        state: String = "OPEN",
        period: String = "2026-Q1",
        doc: String = "",
    ) = OverridableRow(id, "E1", doc, period, code, state)

    private val rows =
        listOf(
            row("per", "PER-001"),
            row("pay006", "PAY-006", doc = "d-1"),
            row("pay011", "PAY-011", doc = "d-2"),
            row("mdm", "MDM-003", doc = "d-3"),
            row("rul", "RUL-007"),
            row("sub", "SUB-015"),
            row("lower", "per-001"),
            row("longer", "PER-0010"),
            row("deferred", "PER-001", state = "DEFERRED"),
            row("resolved", "PER-001", state = "RESOLVED"),
            row("overridden", "PER-001", state = "OVERRIDDEN"),
            row("opened", "PER-001", state = "OPENED"),
            row("lowerOpen", "PER-001", state = "open"),
            row("noState", "PER-001", state = ""),
            row("noPeriod", "PER-001", period = ""),
        ).associateBy { it.exceptionId }

    /** Texts exist for every code of the rows, so that a refusal never comes from a missing text by accident. */
    private val catalogue =
        rows.values.map { it.code }.distinct().associateWith {
            ConsequenceText("transmits $it", "risk of $it")
        }

    private inner class Fixture(
        texts: Map<String, ConsequenceText>,
    ) {
        val decisions = mutableListOf<List<String>>()
        val textLookups = mutableListOf<String>()
        val useCase =
            PreviewPeriodOverride(
                { id -> rows[id] },
                { t, u, e ->
                    decisions += listOf(t, u, e)
                    u == holder
                },
                { code ->
                    textLookups += code
                    texts[code]
                },
            )

        fun preview(
            id: String,
            user: String = holder,
        ) = useCase.preview(tenant, user, id)
    }

    private fun fixture(texts: Map<String, ConsequenceText> = catalogue) = Fixture(texts)

    @Test
    fun `INV-AC-27712 PER-001 OPEN with a holder is the exact Previewed value after one decision on the entity`() {
        val f = fixture()
        f.preview("per") shouldBe
            PeriodPreviewOutcome.Previewed(
                exceptionId = "per",
                entityRef = "E1",
                periodRef = "2026-Q1",
                code = "PER-001",
                permissionKey = "validation.override",
                decision = "ALLOW",
                approvalKind = "ONE_APPROVER",
                willTransmit = "transmits PER-001",
                residualRisk = "risk of PER-001",
            )
        f.decisions shouldBe listOf(listOf("t1", "u-holder", "E1"))
        f.textLookups shouldBe listOf("PER-001")
    }

    @Test
    fun `INV-AC-27712 a caller without the key is Forbidden before the state, the route or the texts`() {
        // Rows that a holder would see refused for their route, state or period are Forbidden too.
        for (id in rows.keys) {
            val f = fixture()
            f.preview(id, nonHolder) shouldBe PeriodPreviewOutcome.Forbidden
            f.decisions shouldBe listOf(listOf("t1", "u-other", "E1"))
            f.textLookups shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27712 an unknown exception id is NotFound with no decision and no texts`() {
        val f = fixture()
        f.preview("nope") shouldBe PeriodPreviewOutcome.NotFound
        f.decisions shouldBe emptyList()
        f.textLookups shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27712 a state other than exactly OPEN is NotFound`() {
        for (id in listOf("deferred", "resolved", "overridden", "opened", "lowerOpen", "noState")) {
            val f = fixture()
            f.preview(id) shouldBe PeriodPreviewOutcome.NotFound
            f.textLookups shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27712 the document route codes PAY-006, PAY-011 and MDM-003 are NotPreviewable`() {
        for (id in listOf("pay006", "pay011", "mdm")) {
            val f = fixture()
            f.preview(id) shouldBe PeriodPreviewOutcome.NotPreviewable
            f.textLookups shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27712 RUL-007 and SUB-015 without a route are NotPreviewable`() {
        for (id in listOf("rul", "sub")) {
            val f = fixture()
            f.preview(id) shouldBe PeriodPreviewOutcome.NotPreviewable
            f.textLookups shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27712 look-alikes of PER-001 are NotPreviewable even when texts exist for them`() {
        for (id in listOf("lower", "longer")) {
            val f = fixture()
            f.preview(id) shouldBe PeriodPreviewOutcome.NotPreviewable
            f.textLookups shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27712 PER-001 without catalogue texts is NotPreviewable`() {
        val f = fixture(texts = catalogue - "PER-001")
        f.preview("per") shouldBe PeriodPreviewOutcome.NotPreviewable
        f.textLookups shouldBe listOf("PER-001")
    }

    @Test
    fun `INV-AC-27712 PER-001 with an empty periodRef is NotFound, with or without texts`() {
        for (texts in listOf(catalogue, catalogue - "PER-001")) {
            val f = fixture(texts)
            f.preview("noPeriod") shouldBe PeriodPreviewOutcome.NotFound
            f.textLookups shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27712 the constructor holds no owner port and no store write port`() {
        PreviewPeriodOverride::class.java.declaredConstructors.map { it.parameterTypes.toList() } shouldBe
            listOf(
                listOf(
                    OverrideTargets::class.java,
                    OverrideAuthority::class.java,
                    ConsequenceTexts::class.java,
                ),
            )
    }
}
