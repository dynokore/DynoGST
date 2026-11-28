package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SubmissionDb
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-29665 against the Flyway-built database: the `mappingPackActivatedConsumer` bean of the composed service,
 * over an event log of a fixed list of records (rules-svc is not part of this service), stores the activation once.
 */
class PackActivationConsumerDbTest {
    private val topic = "gst.rules.mapping-pack-activated.v1"

    private class ListReader(
        private val topic: String,
        val records: MutableList<LogRecord> = mutableListOf(),
    ) : EventLogReader {
        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> =
            if (topic == this.topic) records.filter { it.offset > afterOffset }.take(limit) else emptyList()
    }

    /** Every stored row of the event, read past row level security so that a row of any tenant is seen. */
    private fun rows(eventId: String): List<Map<String, Any?>> =
        SubmissionDb.superuser().use { c ->
            c.prepareStatement("select * from submission.pack_activation where event_id = ?").use { st ->
                st.setString(1, eventId)
                st.executeQuery().use { rs ->
                    val names = (1..rs.metaData.columnCount).map { rs.metaData.getColumnName(it) }
                    generateSequence {
                        if (rs.next()) names.associateWith { rs.getObject(it) } else null
                    }.toList()
                }
            }
        }

    private fun activation(tenant: UUID) =
        Envelope(
            id = EventId(UUID.randomUUID().toString()),
            source = "/gst/rules-svc",
            type = "com.dynokore.gst.rules.MappingPackActivated.v1",
            subject = "MP-29665",
            time = Instant.parse("2026-11-01T00:00:00Z"),
            tenant = TenantId(tenant),
            entity = EntityRef("E-001"),
            docUuid = null,
            transactionDate = null,
            docSequence = null,
            instanceId = "rules-svc-0",
            correlation = CorrelationId("corr-1"),
            causation = CausationId("cause-1"),
            dataJson =
                """{"entityRef":"E-001","packId":"MP-29665","packVersion":"v3",""" +
                    """"effectiveFrom":"2026-11-01","effectiveTo":"2027-10-31",""" +
                    """"activatedBy":"user-29665","activatedAt":"2026-10-30T09:15:00Z"}""",
        )

    /** The whole row the values of [activation] make. */
    private fun row(
        tenant: UUID,
        eventId: String,
    ): Map<String, Any> =
        mapOf(
            "tenant_id" to tenant,
            "event_id" to eventId,
            "entity_ref" to "E-001",
            "pack_id" to "MP-29665",
            "pack_label" to "v3",
            "effective_from" to Date.valueOf(LocalDate.parse("2026-11-01")),
            "effective_to" to Date.valueOf(LocalDate.parse("2027-10-31")),
            "activated_by" to "user-29665",
            "activated_at" to Timestamp.from(Instant.parse("2026-10-30T09:15:00Z")),
        )

    @Test
    fun `INV-AC-29665 the wired consumer stores one activation delivered twice as one row of the tenant of the event`(
        @TempDir dir: Path,
    ) {
        val reader = ListReader(topic)
        SubmissionContext
            .online(dir)
            .withBean("eventLogReader", EventLogReader::class.java, { reader })
            .run { context ->
                val consumer = context.getBean("mappingPackActivatedConsumer", JdbcInboxConsumer::class.java)
                val tenant = UUID.randomUUID()
                val event = activation(tenant)
                val written = EnvelopeJson().write(event)

                reader.records += LogRecord(1L, written)
                consumer.pollOnce().applied shouldBe 1
                reader.records += LogRecord(2L, written)
                val again = consumer.pollOnce()
                again.applied shouldBe 0
                again.duplicates shouldBe 1

                rows(event.id.value) shouldBe listOf(row(tenant, event.id.value))
            }
    }
}
