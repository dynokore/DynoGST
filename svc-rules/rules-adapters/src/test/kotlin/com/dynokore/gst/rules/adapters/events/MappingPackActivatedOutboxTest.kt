package com.dynokore.gst.rules.adapters.events

import com.dynokore.gst.rules.application.MappingActivation
import com.dynokore.gst.rules.application.MappingPackDraft
import com.dynokore.gst.rules.domain.pack.PackStatus
import com.dynokore.platform.outboxandqueue.EmissionGuard
import com.dynokore.platform.outboxandqueue.EmissionNotPermitted
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboundEvent
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val CHANNEL = "rulesMappingPackActivated"
private const val TYPE = "com.dynokore.gst.rules.MappingPackActivated.v1"

/** Keeps what was appended; [failure], when set, is thrown instead. It returns no envelope: the adapter reads none. */
private class CapturingWriter(
    private val failure: RuntimeException? = null,
) : OutboxWriter {
    val appended = mutableListOf<Pair<List<OutboundEvent>, EventContext>>()

    override fun append(
        events: List<OutboundEvent>,
        context: EventContext,
    ): List<Envelope> {
        failure?.let { throw it }
        appended += events to context
        return emptyList()
    }
}

/** The outbox adapter of `MappingPackActivated` (INV-T-26744). */
class MappingPackActivatedOutboxTest {
    private val mapper = JsonMapper.builder().build()
    private val tenant = TenantId(UUID.fromString("00000000-0000-7000-8000-00000000000b"))
    private val pack = MappingPackDraft("P-7", tenant, "E-042", "2026.3", "author-1", PackStatus.APPROVED)
    private val at = Instant.parse("2026-11-02T10:00:00.123456Z")
    private val from = LocalDate.of(2026, 12, 1)

    private fun appendedFor(activation: MappingActivation): Pair<OutboundEvent, EventContext> {
        val writer = CapturingWriter()
        MappingPackActivatedOutbox(writer).activated(pack, activation)
        val (events, context) = writer.appended.single()
        return events.single() to context
    }

    private fun members(json: String): Map<String, String> =
        mapper.readTree(json).properties().associate { (name, value) ->
            value.isString shouldBe true
            name to value.asString()
        }

    @Test
    fun `INV-AC-26738 the payload equals the activation and validates against the pinned schema`() {
        val (event, _) =
            appendedFor(MappingActivation(from, LocalDate.of(2027, 3, 31), "user-9", at, noDistinctApprover = true))
        event.type shouldBe TYPE
        ContractFiles.errors(CHANNEL, event.dataJson).shouldBeEmpty()
        members(event.dataJson) shouldBe
            mapOf(
                "entityRef" to "E-042",
                "packId" to "P-7",
                "packVersion" to "2026.3",
                "effectiveFrom" to "2026-12-01",
                "effectiveTo" to "2027-03-31",
                "activatedBy" to "user-9",
                "activatedAt" to "2026-11-02T10:00:00.123456Z",
            )
    }

    @Test
    fun `INV-AC-26738 an open-ended activation has no effectiveTo member`() {
        val (event, _) = appendedFor(MappingActivation(from, null, "user-9", at, noDistinctApprover = false))
        ContractFiles.errors(CHANNEL, event.dataJson).shouldBeEmpty()
        members(event.dataJson).keys shouldBe
            setOf("entityRef", "packId", "packVersion", "effectiveFrom", "activatedBy", "activatedAt")
    }

    @Test
    fun `INV-AC-26738 the pinned schema refuses the payload without a required member, so the check can fail`() {
        val (event, _) = appendedFor(MappingActivation(from, null, "user-9", at, noDistinctApprover = false))
        members(event.dataJson).keys.forEach { name ->
            val without = members(event.dataJson) - name
            ContractFiles.errors(CHANNEL, mapper.writeValueAsString(without)).shouldNotBeEmpty()
        }
    }

    @Test
    fun `INV-AC-26738 the event is written with the tenant and entity of the pack`() {
        val (_, context) = appendedFor(MappingActivation(from, null, "user-9", at, noDistinctApprover = false))
        context.tenant shouldBe tenant
        context.entity.value shouldBe "E-042"
        context.aggregateKey shouldBe "P-7"
        context.docUuid shouldBe null
    }

    @Test
    fun `INV-AC-26738 the type is catalogued for rules-svc on the contract channel as a domain event`() {
        ContractFiles.message(CHANNEL).first shouldBe TYPE
        val entry = RulesEventCatalogue.entries().single { it.eventType == TYPE }
        entry.topic shouldBe "gst.rules.mapping-pack-activated.v1"
        entry.topic shouldBe ContractFiles.channelAddresses.getValue(CHANNEL)
        entry.producers shouldBe setOf("rules-svc")
        entry.contentTopic shouldBe false
        entry.retainedWhileResolvable shouldBe false
        EmissionGuard(RulesEventCatalogue.catalogue(), "rules-svc").require(TYPE)
        listOf(
            "com.dynokore.gst.platform.MappingPackActivated.v1",
            "com.dynokore.gst.rules.MappingPackActivatedX.v1",
            "com.dynokore.gst.rules.mappingPackActivated.v1",
        ).forEach {
            shouldThrow<EmissionNotPermitted> {
                EmissionGuard(RulesEventCatalogue.catalogue(), "rules-svc").require(it)
            }
        }
        shouldThrow<EmissionNotPermitted> {
            EmissionGuard(RulesEventCatalogue.catalogue(), "submission-svc").require(TYPE)
        }
    }

    @Test
    fun `INV-AC-26738 an append failure reaches the caller, so its transaction rolls back`() {
        val failure = IllegalStateException("the outbox refused the row")
        val adapter = MappingPackActivatedOutbox(CapturingWriter(failure))
        val thrown =
            shouldThrow<IllegalStateException> {
                adapter.activated(pack, MappingActivation(from, null, "user-9", at, noDistinctApprover = false))
            }
        (thrown === failure) shouldBe true
    }
}
