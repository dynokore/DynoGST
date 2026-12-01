package com.dynokore.gst.tenancy.adapters.events

import com.dynokore.gst.tenancy.application.period.DueDateCause
import com.dynokore.gst.tenancy.application.period.PeriodDueDateChange
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.util.UUID

/** INV-AC-20668: the PeriodDueDateChanged payload carries dueDateVersion as a JSON integer next to the five members. */
class PeriodEventsOutboxPayloadTest {
    private val mapper = JsonMapper.builder().build()
    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = TenantId(UUID.randomUUID())

            override fun currentActor(): String = "actor"

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }
    private val outbox = PeriodEventsOutbox(RecordingOutbox(), mapper, tenants)
    private val change =
        PeriodDueDateChange(
            "ENT-A",
            "2026-Q1",
            LocalDate.of(2026, 5, 1),
            LocalDate.of(2026, 5, 4),
            DueDateCause.Extension("IRAS-1"),
        )
    private val contractMembers = setOf("entityRef", "period", "oldFilingDueDate", "newFilingDueDate", "cause")

    @Test
    fun `INV-AC-20668 dueDatePayload carries dueDateVersion as an integer node with the given value`() {
        val node = outbox.dueDatePayload(change, 7L, 21600L)
        node.get("dueDateVersion").isIntegralNumber shouldBe true
        node.get("dueDateVersion").asLong() shouldBe 7L
        node.toString().contains("\"dueDateVersion\":7") shouldBe true
    }

    @Test
    fun `INV-AC-20668 the member names equal the five contract members plus dueDateVersion`() {
        val names = outbox.dueDatePayload(change, 1L, 21600L).propertyNames().toSet()
        names shouldBe contractMembers + "dueDateVersion" + setOf("filingDueInstant", "safetyMarginSeconds")
        // the look-alike member name is not the same set
        names shouldNotBe contractMembers + "dueDateVersions"
    }

    private fun payloadOf(
        due: LocalDate,
        margin: Long,
    ) = outbox.dueDatePayload(change.copy(newFilingDueDate = due), 1L, margin)

    @Test
    fun `INV-AC-31585 filingDueInstant is the start of the next day in the business zone in UTC`() {
        val nov = payloadOf(LocalDate.of(2026, 11, 30), 21600L).get("filingDueInstant").asString()
        val oct = payloadOf(LocalDate.of(2026, 10, 15), 21600L).get("filingDueInstant").asString()
        nov shouldBe "2026-11-30T16:00:00Z"
        oct shouldBe "2026-10-15T16:00:00Z"
        // the exclusive bound is not 23:59:59 of the due date
        nov shouldNotBe "2026-11-30T15:59:59Z"
    }

    @Test
    fun `INV-AC-31585 safetyMarginSeconds is an integer node and the existing members are unchanged`() {
        val node = payloadOf(LocalDate.of(2026, 11, 30), 21600L)
        node.get("safetyMarginSeconds").isIntegralNumber shouldBe true
        node.get("safetyMarginSeconds").asLong() shouldBe 21600L
        node.get("entityRef").asString() shouldBe "ENT-A"
        node.get("period").asString() shouldBe "2026-Q1"
        node.get("oldFilingDueDate").asString() shouldBe "2026-05-01"
        node.get("newFilingDueDate").asString() shouldBe "2026-11-30"
        node.get("cause").get("irasReference").asString() shouldBe "IRAS-1"
        node.get("dueDateVersion").asLong() shouldBe 1L
    }

    @Test
    fun `INV-AC-31585 the published event data carries both new members`() {
        val recording = RecordingOutbox()
        PeriodEventsOutbox(recording, mapper, tenants).dueDateChanged(change, 3L, 21600L)
        val data = mapper.readTree(recording.events.single().dataJson)
        data.get("filingDueInstant").asString() shouldBe "2026-05-04T16:00:00Z"
        data.get("safetyMarginSeconds").asLong() shouldBe 21600L
    }

    @Test
    fun `INV-AC-20668 dueDateChanged appends the version in the published event data`() {
        val recording = RecordingOutbox()
        PeriodEventsOutbox(recording, mapper, tenants).dueDateChanged(change, 3L, 21600L)
        mapper.readTree(recording.events.single().dataJson).get("dueDateVersion").asLong() shouldBe 3L
    }
}
