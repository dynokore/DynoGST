package com.dynokore.gst.submission.application.readiness

import com.dynokore.gst.submission.domain.gate.CheckVerdict
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.gst.submission.domain.readiness.CompletenessState
import com.dynokore.gst.submission.domain.readiness.ReadinessEntry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** `RunReadiness` stores the relaxed controls of the whole period in its outcome values (INV-AC-31860). */
class RunReadinessRelaxedControlsTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-12T08:00:00Z"), ZoneOffset.UTC)
    private val start = LocalDate.parse("2026-01-01")
    private val end = LocalDate.parse("2026-03-31")
    private val at = Instant.parse("2026-02-01T08:00:00Z")

    private class Recorder : ReadinessCheckRecorder {
        val appended = mutableListOf<StoredReadinessCheck>()

        override fun append(
            entityRef: String,
            periodRef: String,
            verdict: CheckVerdict,
            checkedAt: Instant,
            approver: String,
            outcomeValues: String?,
        ): StoredReadinessCheck =
            StoredReadinessCheck(
                appended.size + 1L,
                StoredReadinessCheck.checkIdOf(appended.size + 1L),
                entityRef,
                periodRef,
                verdict,
                checkedAt,
                approver,
                outcomeValues,
            ).also { appended += it }
    }

    private class Probe(
        private val answer: () -> List<RelaxedControlEntry>?,
    ) : RelaxedControlSource {
        val calls = mutableListOf<Triple<String, LocalDate, LocalDate>>()

        override fun entriesDuring(
            entityRef: String,
            from: LocalDate,
            to: LocalDate,
        ): List<RelaxedControlEntry>? {
            calls += Triple(entityRef, from, to)
            return answer()
        }
    }

    private val one = listOf(RelaxedControlEntry("VP-14", "loose", "u-1", at))
    private val oneJson =
        """[{"variationPoint":"VP-14","optionKey":"loose","acknowledgedBy":"u-1","acknowledgedAt":"2026-02-01T08:00:00Z"}]"""
    private val held = listOf(ReadinessEntry("D1", listOf(LifecycleState.HELD), start, false))
    private val acked = listOf(ReadinessEntry("D1", listOf(LifecycleState.ACKNOWLEDGED), start, false))

    private fun useCase(
        recorder: Recorder,
        entries: List<ReadinessEntry>?,
        relaxed: PeriodRelaxedControls?,
    ) = RunReadiness(
        { _, _ -> entries },
        { _, _ -> ReadinessInputs(start, CompletenessState.Passed) },
        recorder,
        clock,
        memory = RecordingMemory(false),
        signals = RecordingSignals(),
        relaxedControls = relaxed,
    )

    private fun period(
        source: RelaxedControlSource,
        span: PeriodSpan? = PeriodSpan(start, end),
    ) = PeriodRelaxedControls({ _, _ -> span }, RelaxedControlsOutcome(source))

    @Test
    fun `INV-AC-31860 a HELD residual and entries store both members in that order`() {
        val recorder = Recorder()
        useCase(recorder, held, period(Probe { one })).run("E", "P", "U")
        recorder.appended.single().outcomeValues shouldBe """{"heldDocUuids":["D1"],"relaxedControls":$oneJson}"""
    }

    @Test
    fun `INV-AC-31860 no HELD residual and entries store only relaxedControls`() {
        val recorder = Recorder()
        useCase(recorder, acked, period(Probe { one })).run("E", "P", "U")
        recorder.appended.single().outcomeValues shouldBe """{"relaxedControls":$oneJson}"""
    }

    @Test
    fun `INV-AC-31860 no entry stores an empty relaxedControls array`() {
        val recorder = Recorder()
        useCase(recorder, acked, period(Probe { emptyList() })).run("E", "P", "U")
        recorder.appended.single().outcomeValues shouldBe """{"relaxedControls":[]}"""
    }

    @Test
    fun `INV-AC-31860 the source is asked once with the stored start and end dates`() {
        val probe = Probe { one }
        useCase(Recorder(), acked, period(probe)).run("E", "P", "U")
        probe.calls shouldBe listOf(Triple("E", start, end))
    }

    @Test
    fun `INV-AC-31860 a null source answer throws and nothing is appended`() {
        val recorder = Recorder()
        shouldThrow<RelaxedControlsUnreadable> { useCase(recorder, acked, period(Probe { null })).run("E", "P", "U") }
        recorder.appended shouldBe emptyList()
    }

    @Test
    fun `INV-AC-31860 a source that throws propagates and nothing is appended`() {
        val recorder = Recorder()
        shouldThrow<IllegalStateException> {
            useCase(recorder, acked, period(Probe { error("down") })).run("E", "P", "U")
        }
        recorder.appended shouldBe emptyList()
    }

    @Test
    fun `INV-AC-31860 a period span that is not stored throws and nothing is appended`() {
        val recorder = Recorder()
        val probe = Probe { one }
        shouldThrow<RelaxedControlsUnreadable> { useCase(recorder, acked, period(probe, null)).run("E", "P", "U") }
        recorder.appended shouldBe emptyList()
        probe.calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-31860 without the parameter the stored values are those of main`() {
        val withHeld = Recorder()
        useCase(withHeld, held, null).run("E", "P", "U")
        withHeld.appended.single().outcomeValues shouldBe """{"heldDocUuids":["D1"]}"""
        val none = Recorder()
        useCase(none, acked, null).run("E", "P", "U")
        none.appended.single().outcomeValues shouldBe null
    }

    @Test
    fun `INV-AC-31860 an Undetermined run asks the source nothing`() {
        val probe = Probe { one }
        val recorder = Recorder()
        useCase(recorder, null, period(probe)).run("E", "P", "U").shouldBeInstanceOf<ReadinessRunResult.Undetermined>()
        probe.calls shouldBe emptyList()
        recorder.appended shouldBe emptyList()
    }
}
