package com.dynokore.gst.aggregation.adapters.events

import com.dynokore.gst.aggregation.application.MissedPart
import com.dynokore.gst.aggregation.application.OpenWindow
import com.dynokore.gst.aggregation.application.WindowChange
import com.dynokore.gst.aggregation.domain.AggregateType
import com.dynokore.gst.aggregation.domain.AggregationWindow
import com.dynokore.gst.aggregation.domain.WindowPart
import com.dynokore.gst.aggregation.domain.WindowState
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.util.UUID

/** INV-AC-29422: every `AggregateWindowChanged` names the business unit and the category of its window. */
class WindowIdentityOutboxTest {
    private val mapper = ObjectMapper()
    private val tenant = TenantId(UUID.randomUUID())
    private val appended = mutableListOf<OutboundEvent>()
    private val outbox =
        object : OutboxWriter {
            override fun append(
                events: List<OutboundEvent>,
                context: EventContext,
            ): List<Envelope> {
                appended += events
                return emptyList()
            }
        }
    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = tenant

            override fun currentActor(): String? = null

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    /** Counts by the producer key of [WindowStateVersions], which the two windows below share. */
    private val counters = mutableMapOf<List<Any>, Long>()
    private val versions =
        WindowStateVersions { t, entity, period, from, to ->
            counters.merge(listOf(t, entity, period, from, to), 1L, Long::plus)!!
        }
    private val publisher = WindowChangedOutbox(outbox, tenants, versions)

    private val dates = AggregationWindow(LocalDate.of(2027, 3, 29), LocalDate.of(2027, 4, 4))
    private val part = WindowPart(LocalDate.of(2027, 3, 29), LocalDate.of(2027, 3, 31), "2027-03")
    private val pos = OpenWindow("E-001", "BU-01", AggregateType.POS, dates)
    private val sti = OpenWindow("E-001", "BU-02", AggregateType.STI, dates)
    private val earlierDates = AggregationWindow(LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 7))
    private val posNoSpan = OpenWindow("E-001", "BU-01", AggregateType.POS, earlierDates)
    private val stiNoSpan = OpenWindow("E-001", "BU-02", AggregateType.STI, earlierDates)
    private val aggregateId = UUID.randomUUID()

    private fun bodies(): List<JsonNode> = appended.map { mapper.readTree(it.dataJson) }

    /**
     * CLOSED, LATE and MISSED of the part for each of the two windows, interleaved, then one MISSED for a window of
     * each business unit that has no known span.
     */
    private fun publishAll() {
        val windows = listOf(pos, sti)
        windows.forEach { publisher.changed(WindowChange(it, part, WindowState.CLOSED, aggregateId)) }
        windows.forEach { publisher.changed(WindowChange(it, part, WindowState.LATE, null)) }
        windows.forEach { publisher.missed(MissedPart(it, part)) }
        listOf(posNoSpan, stiNoSpan).forEach { publisher.missed(MissedPart(it, null)) }
    }

    @Test
    fun `INV-AC-29422 each CLOSED, LATE and MISSED payload names the business unit and category of its window`() {
        publishAll()

        bodies().map {
            Triple(it["state"].asString(), it["businessUnitRef"].asString(), it["aggregateType"].asString())
        } shouldBe
            listOf("CLOSED", "LATE", "MISSED", "MISSED").flatMap { state ->
                listOf(Triple(state, "BU-01", "POS"), Triple(state, "BU-02", "STI"))
            }
        bodies().forEach {
            it["businessUnitRef"].isString shouldBe true
            it["aggregateType"].isString shouldBe true
        }
    }

    @Test
    fun `INV-AC-29422 the other members of each payload are as before`() {
        publishAll()

        val others =
            bodies().map { body ->
                body
                    .propertyNames()
                    .filterNot { it in setOf("businessUnitRef", "aggregateType", "stateVersion") }
                    .associateWith { body[it].toString() }
            }
        val knownPart =
            mapOf(
                "entityRef" to "\"E-001\"",
                "prescribedPeriod" to "\"2027-03\"",
                "window" to """{"from":"2027-03-29","to":"2027-03-31"}""",
            )
        val closed = knownPart + mapOf("state" to "\"CLOSED\"", "aggregateId" to "\"$aggregateId\"")
        val late = knownPart + ("state" to "\"LATE\"")
        val missed = knownPart + mapOf("state" to "\"MISSED\"", "findingCode" to "\"ING-027\"")
        val noSpan =
            mapOf(
                "entityRef" to "\"E-001\"",
                "prescribedPeriod" to "\"UNKNOWN-SPAN\"",
                "window" to """{"from":"2027-02-01","to":"2027-02-07"}""",
                "state" to "\"MISSED\"",
                "findingCode" to "\"ING-027\"",
                "spanKnown" to "false",
            )
        others shouldBe listOf(closed, closed, late, late, missed, missed, noSpan, noSpan)
        bodies().forEach { it.has("stateVersion") shouldBe true }
    }

    @Test
    fun `INV-AC-29422 the stateVersion of each later event of one window is above its earlier one`() {
        publishAll()

        listOf("BU-01", "BU-02").forEach { businessUnit ->
            // the counter key holds the part dates, so the events of the known part are one sequence
            val ofPart =
                bodies()
                    .filter { it["businessUnitRef"].asString() == businessUnit && !it.has("spanKnown") }
                    .map { it["stateVersion"].asLong() }
            ofPart shouldHaveSize 3
            ofPart.zipWithNext().forEach { (earlier, later) -> later shouldBeGreaterThan earlier }
        }
    }
}
