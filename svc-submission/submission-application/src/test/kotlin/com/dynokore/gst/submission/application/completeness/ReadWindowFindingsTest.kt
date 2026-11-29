package com.dynokore.gst.submission.application.completeness

import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The window finding built from the missed parts of the port (INV-AC-27724). */
class ReadWindowFindingsTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val asked = mutableListOf<Triple<TenantId, String, String>>()

    private fun read(vararg parts: MissedPart): WindowFinding? =
        ReadWindowFindings { t, entity, period ->
            asked.add(Triple(t, entity, period))
            parts.toList()
        }.execute(tenant, "E1", "P1")

    private fun part(
        from: String,
        to: String,
        missedAt: String,
        spanKnown: Boolean = true,
    ) = MissedPart(LocalDate.parse(from), LocalDate.parse(to), Instant.parse(missedAt), spanKnown)

    private fun span(
        from: String,
        to: String,
        spanKnown: Boolean = true,
    ) = FindingSpan(LocalDate.parse(from), LocalDate.parse(to), spanKnown)

    private val a = part("2026-05-01", "2026-05-07", "2026-05-09T00:00:00Z")
    private val b = part("2026-05-08", "2026-05-14", "2026-05-16T00:00:00Z")

    @Test
    fun `INV-AC-27724 one finding with sorted windows raised at the earliest missed instant`() {
        read(b, a) shouldBe
            WindowFinding(
                WINDOW_FINDING_CODE,
                Instant.parse("2026-05-09T00:00:00Z"),
                listOf(span("2026-05-01", "2026-05-07"), span("2026-05-08", "2026-05-14")),
            )
        asked shouldBe listOf(Triple(tenant, "E1", "P1"))
    }

    @Test
    fun `INV-AC-27724 the earliest missed instant may be that of a later window`() {
        read(a, b.copy(missedAt = Instant.parse("2026-05-02T00:00:00Z")))?.raisedAt shouldBe
            Instant.parse("2026-05-02T00:00:00Z")
    }

    @Test
    fun `INV-AC-27724 no part gives no finding`() {
        read().shouldBeNull()
    }

    @Test
    fun `INV-AC-27724 windows are sorted by start date then end date`() {
        val unknown = part("2026-04-01", "2026-04-30", "2026-05-20T00:00:00Z", spanKnown = false)
        val short = part("2026-05-01", "2026-05-03", "2026-05-20T00:00:00Z")
        read(b, a, short, unknown)?.windows shouldBe
            listOf(
                span("2026-04-01", "2026-04-30", spanKnown = false),
                span("2026-05-01", "2026-05-03"),
                span("2026-05-01", "2026-05-07"),
                span("2026-05-08", "2026-05-14"),
            )
    }

    @Test
    fun `INV-AC-27724 equal dates are listed once with the earlier missed instant as raisedAt`() {
        val earlier = a.copy(missedAt = Instant.parse("2026-05-08T00:00:00Z"))
        read(a, earlier) shouldBe
            WindowFinding(WINDOW_FINDING_CODE, earlier.missedAt, listOf(span("2026-05-01", "2026-05-07")))
    }

    @Test
    fun `INV-AC-27724 equal dates of a known and an unknown span stay two windows in a fixed order`() {
        val expected = listOf(span("2026-05-01", "2026-05-07", spanKnown = false), span("2026-05-01", "2026-05-07"))
        read(a, a.copy(spanKnown = false))?.windows shouldBe expected
        read(a.copy(spanKnown = false), a)?.windows shouldBe expected
    }
}
