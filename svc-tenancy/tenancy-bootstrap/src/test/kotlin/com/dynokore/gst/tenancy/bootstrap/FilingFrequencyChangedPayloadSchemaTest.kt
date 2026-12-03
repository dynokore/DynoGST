package com.dynokore.gst.tenancy.bootstrap

import com.dynokore.gst.tenancy.adapters.events.PeriodRecordsChangedOutbox
import com.dynokore.gst.tenancy.contract.model.EntityResponse
import com.dynokore.gst.tenancy.contract.model.FilingFrequencyResponse
import com.dynokore.gst.tenancy.contract.model.FilingFrequencyResponseConfirmationPeriod
import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * The channel FilingFrequencyChanged (INV-Q-7391, INV-Q-7391's owner delegation to INV-T-4929): the event the
 * confirmation publishes is valid against the contract schema, exactly one follows the confirmation and none
 * precedes it.
 */
class FilingFrequencyChangedPayloadSchemaTest {
    private val schemaText =
        checkNotNull(
            javaClass.classLoader.getResourceAsStream(
                "gst/contracts/tenancy/schemas/filing-frequency-changed-payload.schema.json",
            ),
        ) { "the payload schema is not on the classpath" }.use { it.readBytes().toString(Charsets.UTF_8) }
    private val schema =
        SchemaRegistry
            .withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(schemaText)

    /**
     * INV-AC-31068: confirms the proposal, then compares the period data of the one FilingFrequencyChanged envelope
     * with the PeriodRecordsChanged envelope the confirm call appended and with the stored records.
     */
    private fun assertPeriodData(
        p: PeriodEnv,
        entity: EntityResponse,
        proposal: FilingFrequencyResponse,
        expectedKind: FilingFrequencyResponseConfirmationPeriod.Kind,
        expectedTransitional: Boolean,
    ) {
        val period = proposal.confirmationPeriod!!
        assertThat(period.kind).isEqualTo(expectedKind)
        val before = p.env.captured.envelopes.size
        p.confirm(
            entity,
            period.periodRef,
            period.periodStart.toString(),
            period.periodEnd.toString(),
            Kind.valueOf(period.kind.name),
        )
        val appended =
            p.env.captured.envelopes
                .drop(before)
        val recordsEvent = appended.single { it.type == PeriodRecordsChangedOutbox.EVENT_TYPE }
        val mapper = JsonMapper.builder().build()
        val recordsVersion = mapper.readTree(recordsEvent.dataJson)["version"]
        val payload = mapper.readTree(p.frequencyEvents().single().dataJson) as ObjectNode
        assertThat(schema.validate(payload.toString(), InputFormat.JSON)).isEmpty()
        val stored = p.records(entity)
        val from = stored.single { it.periodRef == payload["affectedSpan"]["fromPeriod"].asString() }
        assertThat(payload["periodRecordsVersion"]).isEqualTo(recordsVersion)
        assertThat(payload["affectedSpan"]["fromDate"].asString()).isEqualTo(from.start.toString())
        assertThat(payload["affectedSpan"]["toDate"].asString()).isEqualTo(stored.maxOf { it.end }.toString())
        assertThat(payload["transitionalPeriod"].asBoolean()).isEqualTo(expectedTransitional)
        assertThat(payload["transitionalPeriod"].isBoolean).isTrue()
        val properties = mapper.readTree(schemaText)["properties"]
        assertThat(properties.has("periodRecordsVersion")).isTrue()
        assertThat(properties.has("transitionalPeriod")).isTrue()
        assertThat(properties["affectedSpan"]["properties"].has("fromDate")).isTrue()
        assertThat(properties["affectedSpan"]["properties"].has("toDate")).isTrue()
    }

    @Test
    fun `INV-AC-31068 a TRANSITIONAL confirmation publishes period data consistent with PeriodRecordsChanged`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val p = PeriodEnv(ProfileEnv(context))
            p.env.withEntity { _, entity ->
                p.register(entity, "2026-01-01")
                p.change(entity, Freq.QUARTERLY, "2026-01-01")
                val proposal = p.change(entity, Freq.MONTHLY, "2026-02-01").body!!
                assertPeriodData(p, entity, proposal, FilingFrequencyResponseConfirmationPeriod.Kind.TRANSITIONAL, true)
            }
        }
    }

    @Test
    fun `INV-AC-31068 a FREQUENCY_CHANGE confirmation publishes period data consistent with PeriodRecordsChanged`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val p = PeriodEnv(ProfileEnv(context))
            p.env.withEntity { _, entity ->
                p.register(entity, "2026-01-01")
                p.change(entity, Freq.QUARTERLY, "2026-01-01")
                val proposal = p.change(entity, Freq.MONTHLY, "2026-07-01").body!!
                assertPeriodData(
                    p,
                    entity,
                    proposal,
                    FilingFrequencyResponseConfirmationPeriod.Kind.FREQUENCY_CHANGE,
                    false,
                )
            }
        }
    }

    @Test
    fun `exactly one event follows the confirmation, none precedes it, and the payload validates`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val p = PeriodEnv(ProfileEnv(context))
            p.env.withEntity { _, entity ->
                p.register(entity, "2026-01-01")
                p.change(entity, Freq.QUARTERLY, "2026-01-01")
                assertThat(p.frequencyEvents()).isEmpty()
                val proposal = p.change(entity, Freq.MONTHLY, "2026-02-01").body!!.confirmationPeriod!!
                assertThat(p.frequencyEvents()).isEmpty()
                p.confirm(entity, proposal.periodRef, "2026-01-01", "2026-01-31", Kind.TRANSITIONAL)
                p.confirm(entity, proposal.periodRef, "2026-01-01", "2026-01-31", Kind.TRANSITIONAL)
                val event = p.frequencyEvents().single()
                val payload = JsonMapper.builder().build().readTree(event.dataJson) as ObjectNode
                assertThat(schema.validate(payload.toString(), InputFormat.JSON)).isEmpty()
                assertThat(payload["entityRef"].asString()).isEqualTo(entity.entityRef)
                assertThat(payload["oldFrequency"].asString()).isEqualTo("QUARTERLY")
                assertThat(payload["newFrequency"].asString()).isEqualTo("MONTHLY")
                val february = p.records(entity).single { it.start == day("2026-02-01") }
                assertThat(payload["affectedSpan"]["fromPeriod"].asString())
                    .isEqualTo(february.periodRef)
                    .isNotEqualTo("2026-02-01")
                assertThat(payload["affectedSpan"].has("toPeriod")).isFalse()
                payload.remove("affectedSpan")
                assertThat(schema.validate(payload.toString(), InputFormat.JSON)).isNotEmpty()
            }
        }
    }
}
