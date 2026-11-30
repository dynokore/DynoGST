package com.dynokore.gst.submission.domain.amendment

import com.dynokore.gst.submission.domain.amendment.BaselineCase.Compare
import com.dynokore.gst.submission.domain.amendment.BaselineCase.FirstSubmission
import com.dynokore.gst.submission.domain.amendment.BaselineCase.Unsafe
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.gst.submission.domain.ordering.LifecycleState.ACKNOWLEDGED
import com.dynokore.gst.submission.domain.ordering.LifecycleState.CANCELLED
import com.dynokore.gst.submission.domain.ordering.LifecycleState.DEAD_LETTERED
import com.dynokore.gst.submission.domain.ordering.LifecycleState.READY
import com.dynokore.gst.submission.domain.ordering.LifecycleState.REJECTED
import com.dynokore.gst.submission.domain.ordering.LifecycleState.SUPERSEDED
import com.dynokore.gst.submission.domain.ordering.isTransmitted
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant

class BaselineCaseRuleTest {
    private val start = Instant.parse("2026-11-01T00:00:00Z")

    /** A version whose latest attempt, if it has one, was requested [at] seconds after [start]. */
    private fun v(
        version: Int,
        state: LifecycleState,
        attempts: Int = 0,
        at: Long = version.toLong(),
    ) = EarlierVersion(version, state, attempts, if (attempts == 0) null else start.plusSeconds(at))

    private fun decide(vararg versions: EarlierVersion) = BaselineCaseRule.decide(versions.toList())

    @Test
    fun `INV-AC-30714 a no earlier version is a first submission`() {
        decide() shouldBe FirstSubmission
    }

    @Test
    fun `INV-AC-30714 a only never despatched versions are a first submission`() {
        decide(v(1, CANCELLED), v(2, READY), v(3, REJECTED)) shouldBe FirstSubmission
    }

    @Test
    fun `INV-AC-30714 b one rejected version with exactly one attempt is a first submission`() {
        decide(v(1, REJECTED, attempts = 1)) shouldBe FirstSubmission
    }

    @Test
    fun `INV-AC-30714 c a rejected version with two attempts is unsafe`() {
        decide(v(1, REJECTED, attempts = 2)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 d one dead lettered version with one attempt is unsafe`() {
        decide(v(1, DEAD_LETTERED, attempts = 1)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 an attempted version in a state that is not transmitted counts as despatched`() {
        decide(v(1, CANCELLED, attempts = 1)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 a lower dead lettered version below an acknowledged one is unsafe`() {
        decide(v(1, DEAD_LETTERED, attempts = 1), v(2, ACKNOWLEDGED, attempts = 1)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 e the highest acknowledged above a superseded version is the baseline`() {
        decide(v(1, SUPERSEDED, attempts = 1), v(2, ACKNOWLEDGED, attempts = 1)) shouldBe Compare(2)
    }

    @Test
    fun `INV-AC-30714 e the order of the input does not matter`() {
        decide(v(3, ACKNOWLEDGED, 1), v(1, ACKNOWLEDGED, 1), v(2, SUPERSEDED, 1)) shouldBe Compare(3)
    }

    @Test
    fun `INV-AC-30714 e an attempt requested at the same instant is not later`() {
        decide(v(1, SUPERSEDED, 1, at = 10), v(2, ACKNOWLEDGED, 1, at = 10)) shouldBe Compare(2)
    }

    @Test
    fun `INV-AC-30714 f a superseded version with a later attempt is unsafe`() {
        decide(v(1, SUPERSEDED, 2, at = 11), v(2, ACKNOWLEDGED, 1, at = 10)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 f a lower acknowledged version with a later attempt is unsafe`() {
        decide(v(1, ACKNOWLEDGED, 2, at = 11), v(2, ACKNOWLEDGED, 1, at = 10)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 g a highest relevant version that is superseded is unsafe`() {
        decide(v(1, ACKNOWLEDGED, attempts = 1), v(2, SUPERSEDED, attempts = 1)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-30714 h a lower acknowledged version below a refused higher one is the baseline`() {
        decide(v(1, ACKNOWLEDGED, attempts = 1), v(2, REJECTED, attempts = 1)) shouldBe Compare(1)
    }

    @Test
    fun `INV-AC-30714 i every state without an attempt follows the transmitted classification`() {
        LifecycleState.entries.forEach {
            val expected =
                when {
                    !isTransmitted(it) -> FirstSubmission
                    it == ACKNOWLEDGED -> Compare(1)
                    else -> Unsafe
                }
            withClue(it) { decide(v(1, it)) shouldBe expected }
        }
    }

    @Test
    fun `INV-AC-30714 j a baseline without an attempt while another has one is unsafe`() {
        decide(v(1, SUPERSEDED, attempts = 1), v(2, ACKNOWLEDGED)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-31011 k an unknown request time of the superseded version is unsafe`() {
        decide(EarlierVersion(1, SUPERSEDED, 1, null), v(2, ACKNOWLEDGED, attempts = 1)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-31011 k an unknown request time of the acknowledged version is unsafe`() {
        decide(v(1, SUPERSEDED, attempts = 1), EarlierVersion(2, ACKNOWLEDGED, 1, null)) shouldBe Unsafe
    }

    @Test
    fun `INV-AC-31011 l a superseded version without an attempt or a time is never later`() {
        decide(v(1, SUPERSEDED), v(2, ACKNOWLEDGED, attempts = 1)) shouldBe Compare(2)
    }

    @Test
    fun `INV-AC-31011 l a lone acknowledged version with an unknown time is the baseline`() {
        decide(EarlierVersion(1, ACKNOWLEDGED, 1, null)) shouldBe Compare(1)
    }
}
