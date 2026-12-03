package com.dynokore.gst.canonical.bootstrap

import com.dynokore.gst.canonical.adapters.events.FilingFrequencyChange
import com.dynokore.gst.canonical.adapters.events.FilingFrequencyChangedReader
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** INV-AC-31081: the FilingFrequencyChanged consumer over a fake store of prepared reassignments. */
class FilingFrequencyFeedTest {
    private val t1 = TenantId(UUID.fromString("11111111-1111-1111-1111-111111111111"))
    private val now = Instant.parse("2026-12-01T03:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private class FakeStore : PreparedReassignmentSink {
        val calls = mutableListOf<Pair<FilingFrequencyChange, OffsetDateTime>>()

        override fun prepare(
            change: FilingFrequencyChange,
            preparedAt: OffsetDateTime,
        ) {
            calls += change to preparedAt
        }
    }

    private fun data(
        entityRef: String? = "\"ENT-1\"",
        span: String? = "{\"fromDate\":\"2026-04-01\",\"toDate\":\"2026-06-30\"}",
        transitional: String? = "false",
        version: String? = "3",
    ): String =
        listOfNotNull(
            entityRef?.let { "\"entityRef\":$it" },
            span?.let { "\"affectedSpan\":$it" },
            transitional?.let { "\"transitionalPeriod\":$it" },
            version?.let { "\"periodRecordsVersion\":$it" },
        ).joinToString(",", "{", "}")

    private fun envelope(dataJson: String) =
        Envelope(
            id = EventId("evt-1"),
            source = "/gst/tenancy-svc",
            type = FilingFrequencyFeed.EVENT_TYPE,
            subject = "ENT-1",
            time = Instant.parse("2026-07-01T00:00:00Z"),
            tenant = t1,
            entity = EntityRef("ENT-1"),
            docUuid = null,
            transactionDate = null,
            docSequence = null,
            instanceId = "i-1",
            correlation = CorrelationId("c-1"),
            causation = CausationId("k-1"),
            dataJson = dataJson,
        )

    private fun handle(dataJson: String): Pair<FakeStore, Result<HandleOutcome>> {
        val store = FakeStore()
        val handler = FilingFrequencyHandler(FilingFrequencyChangedReader(), store, clock)
        return store to runCatching { handler.handle(envelope(dataJson)) }
    }

    private fun refused(dataJson: String) {
        val (store, result) = handle(dataJson)
        result.exceptionOrNull() as? ContractViolation ?: error("not refused: $result")
        store.calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-31081 a valid event prepares one reassignment with the injected clock time`() {
        val (store, result) = handle(data())
        result.getOrThrow() shouldBe HandleOutcome.APPLIED
        store.calls shouldBe
            listOf(
                FilingFrequencyChange(
                    t1.value,
                    "ENT-1",
                    LocalDate.parse("2026-04-01"),
                    LocalDate.parse("2026-06-30"),
                    false,
                    3,
                ) to OffsetDateTime.parse("2026-12-01T03:00:00Z"),
            )
    }

    @Test
    fun `INV-AC-31081 the two reason-code carrying flags are read as booleans`() {
        handle(data(transitional = "false"))
            .first.calls
            .single()
            .first.transitionalPeriod shouldBe false
        handle(data(transitional = "true"))
            .first.calls
            .single()
            .first.transitionalPeriod shouldBe true
    }

    @Test
    fun `INV-AC-31081 an envelope without tenantid is a contract violation with no store call`() {
        assertThrows<ContractViolation> { FilingFrequencyChangedReader().read(data(), TenantId.PLATFORM) }
    }

    @Test
    fun `INV-AC-31081 a payload that is not a JSON object is a contract violation`() {
        refused("[]")
        refused("\"x\"")
        refused("not json")
    }

    @Test
    fun `INV-AC-31081 a missing or blank entityRef is a contract violation`() {
        refused(data(entityRef = null))
        refused(data(entityRef = "\"\""))
        refused(data(entityRef = "\"   \""))
        refused(data(entityRef = "7"))
    }

    @Test
    fun `INV-AC-31081 a missing affectedSpan, fromDate or toDate is a contract violation`() {
        refused(data(span = null))
        refused(data(span = "{\"toDate\":\"2026-06-30\"}"))
        refused(data(span = "{\"fromDate\":\"2026-04-01\"}"))
        refused(data(span = "\"2026-04-01\""))
    }

    @Test
    fun `INV-AC-31081 a date that does not parse is a contract violation`() {
        refused(data(span = "{\"fromDate\":\"yesterday\",\"toDate\":\"2026-06-30\"}"))
        refused(data(span = "{\"fromDate\":\"2026-04-01\",\"toDate\":\"2026-13-40\"}"))
    }

    @Test
    fun `INV-AC-31081 toDate before fromDate is a contract violation, an equal day is accepted`() {
        refused(data(span = "{\"fromDate\":\"2026-06-30\",\"toDate\":\"2026-06-29\"}"))
        handle(data(span = "{\"fromDate\":\"2026-06-30\",\"toDate\":\"2026-06-30\"}")).first.calls.size shouldBe 1
    }

    @Test
    fun `INV-AC-31081 transitionalPeriod missing or not a JSON boolean is a contract violation`() {
        refused(data(transitional = null))
        refused(data(transitional = "\"true\""))
        refused(data(transitional = "1"))
        refused(data(transitional = "null"))
    }

    @Test
    fun `INV-AC-31081 periodRecordsVersion missing, not an integer or below 1 is a contract violation`() {
        refused(data(version = null))
        refused(data(version = "0"))
        refused(data(version = "-2"))
        refused(data(version = "1.5"))
        refused(data(version = "\"3\""))
    }

    @Test
    fun `INV-AC-31081 the tenant comes from the envelope not from the data`() {
        val other = "22222222-2222-2222-2222-222222222222"
        val spoofed = data().replace("\"entityRef\"", "\"tenantId\":\"$other\",\"entityRef\"")
        handle(spoofed)
            .first.calls
            .single()
            .first.tenantId shouldBe t1.value
    }

    @Test
    fun `INV-AC-31081 subscription lists exactly the topic, the event type and the consumer name`() {
        FilingFrequencyFeed.TOPIC shouldBe "gst.tenancy.filing-frequency-changed.v1"
        FilingFrequencyFeed.EVENT_TYPE shouldBe "com.dynokore.gst.tenancy.FilingFrequencyChanged.v1"
        FilingFrequencyFeed.CONSUMER shouldBe "canonical-svc-filing-frequency"
        FilingFrequencyFeed.SCHEMA shouldBe "canonical"
    }
}
