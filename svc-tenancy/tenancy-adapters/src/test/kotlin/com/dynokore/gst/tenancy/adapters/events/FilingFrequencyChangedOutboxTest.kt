package com.dynokore.gst.tenancy.adapters.events

import com.dynokore.gst.tenancy.application.period.FilingFrequencyChange
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate

class FilingFrequencyChangedOutboxTest {
    private val mapper = JsonMapper.builder().build()
    private val failing =
        object : TenantContext {
            override fun current(): TenantId = error("the tenant context must not be called")

            override fun currentActor(): String = error("the tenant context must not be called")

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = error("the tenant context must not be called")
        }
    private val failingOutbox =
        object : OutboxWriter {
            override fun append(
                events: List<OutboundEvent>,
                context: EventContext,
            ): List<Envelope> = error("the outbox writer must not be called")
        }
    private val outbox = FilingFrequencyChangedOutbox(failingOutbox, mapper, failing)

    @Test
    fun `INV-AC-31066 the payload holds exactly the six members with the span dates, the flag and the version`() {
        val change =
            FilingFrequencyChange(
                "ENT-A",
                "QUARTERLY",
                "MONTHLY",
                "2026-07",
                LocalDate.of(2026, 7, 1),
                LocalDate.of(2027, 3, 31),
                true,
                4242L,
            )
        val expected =
            mapper.readTree(
                """
                {"entityRef":"ENT-A","oldFrequency":"QUARTERLY","newFrequency":"MONTHLY",
                 "affectedSpan":{"fromPeriod":"2026-07","fromDate":"2026-07-01","toDate":"2027-03-31"},
                 "transitionalPeriod":true,"periodRecordsVersion":4242}
                """.trimIndent(),
            )
        val node = mapper.readTree(outbox.payload(change).toString())
        node shouldBe expected
        node.get("periodRecordsVersion").isIntegralNumber shouldBe true
        node.get("transitionalPeriod").isBoolean shouldBe true
    }
}
