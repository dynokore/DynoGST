package com.dynokore.gst.aggregation.bootstrap

import com.dynokore.gst.aggregation.adapters.AggregationDb
import com.dynokore.gst.aggregation.application.PeriodBoundarySource
import com.dynokore.gst.aggregation.application.PeriodSpans
import com.dynokore.gst.aggregation.domain.PeriodSpan
import com.dynokore.platform.serviceruntime.jobs.JobCriticality
import com.dynokore.platform.serviceruntime.jobs.JobEntityScope
import com.dynokore.platform.serviceruntime.jobs.JobRuntime
import com.dynokore.platform.serviceruntime.replica.OrganisationStructureChanged
import com.dynokore.platform.serviceruntime.replica.StructureChange
import com.dynokore.platform.serviceruntime.replica.StructureNode
import com.dynokore.platform.serviceruntime.replica.StructureNodeKind
import com.dynokore.platform.serviceruntime.replica.StructureReplica
import com.dynokore.platform.tenancykernel.TenantId
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * The registration of the window-close job with its tolerance (INV-REQ-1139 behaviors 1 and 2) and the MISSED events
 * of a closing run (INV-REQ-413), through the real job body over the database.
 */
class WindowCloseJobMissedTest {
    private val mapper = ObjectMapper()

    /** Fails closed when the property is missing: the schema is the oracle, read from the contract bundle. */
    private val schema =
        SchemaRegistry
            .withDefaultDialect(SpecificationVersion.DRAFT_2020_12) {
                it.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
            }.getSchema(
                File(
                    checkNotNull(System.getProperty("gst.contract.dir")) { "gst.contract.dir is not set" },
                    "schemas/aggregate-window-changed-payload.schema.json",
                ).readText(),
            )

    private fun schemaErrors(body: JsonNode): List<String> = schema.validate(body).map { it.toString() }

    /** The firing just after midnight Singapore of 1 Apr 2022: its business date is 31 Mar (ARC-13, P160). */
    private val tick: Instant = Instant.parse("2022-03-31T16:05:00Z")

    /** The week of 28 Mar has a known span, split at 31 Mar; no span is known for any other window. */
    private val periods =
        PeriodBoundarySource { _, from, _ ->
            if (from == LocalDate.of(2022, 3, 28)) {
                PeriodSpans.Known(
                    listOf(
                        PeriodSpan(LocalDate.of(2022, 1, 1), LocalDate.of(2022, 3, 31), "2022-Q1"),
                        PeriodSpan(LocalDate.of(2022, 4, 1), LocalDate.of(2022, 6, 30), "2022-Q2"),
                    ),
                )
            } else {
                PeriodSpans.Unknown
            }
        }

    /**
     * Fires the job once and returns the payloads of its `AggregateWindowChanged` events, the one with a known span
     * first. BU-02 has no structure node and so no short code: the aggregate of its due part cannot be made.
     */
    private fun missedPayloads(dir: Path): List<JsonNode> {
        var payloads = emptyList<JsonNode>()
        AggregationContext
            .online(dir)
            .withAllowBeanDefinitionOverriding(true)
            .withBean("periodBoundarySource", PeriodBoundarySource::class.java, { periods })
            .withBean("clock", Clock::class.java, { Clock.fixed(tick, ZoneOffset.UTC) })
            .run { context ->
                context.startupFailure?.let { throw it }
                val tenant = UUID.randomUUID()
                context.getBean(StructureReplica::class.java).accept(
                    OrganisationStructureChanged(
                        TenantId(tenant),
                        "E-001",
                        StructureChange.UPDATED,
                        StructureNode(StructureNodeKind.ENTITY, null, false, "E-001", "E", emptyList(), 2),
                    ),
                )
                openWindow(tenant, "PCP", LocalDate.of(2022, 3, 28), LocalDate.of(2022, 4, 3))
                openWindow(tenant, "POS", LocalDate.of(2022, 3, 14), LocalDate.of(2022, 3, 20))
                context.getBean(JobRuntime::class.java).fire(WindowCloseJob.NAME, tick)
                query("select status from aggregation.job_run where tenant_id = ?", tenant) shouldContainExactly
                    listOf("SUCCEEDED")
                payloads =
                    query(
                        "select data::text from aggregation.outbox where tenant_id = ? " +
                            "and type like '%AggregateWindowChanged%' order by data->>'aggregateType'",
                        tenant,
                    ).map { mapper.readTree(it) }
            }
        return payloads
    }

    private fun openWindow(
        tenant: UUID,
        aggregateType: String,
        start: LocalDate,
        end: LocalDate,
    ) = AggregationDb.superuser().use { connection ->
        connection
            .prepareStatement(
                "insert into aggregation.aggregate_window (window_id, tenant_id, entity_ref, business_unit_ref, " +
                    "aggregate_type, cadence, window_start, window_end, state) select gen_random_uuid(), ?, " +
                    "'E-001', 'BU-02', ?, 'WEEKLY', ?, ?, 'OPEN'",
            ).use {
                it.setObject(1, tenant)
                it.setString(2, aggregateType)
                it.setObject(3, start)
                it.setObject(4, end)
                it.executeUpdate()
            }
    }

    private fun query(
        sql: String,
        tenant: UUID,
    ): List<String> =
        AggregationDb.superuser().use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, tenant)
                statement.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                }
            }
        }

    @Test
    fun `INV-AC-27727 the job is registered with its name, owner, entity scope, criticality and six hour tolerance`() {
        val definition = WindowCloseJob.DEFINITION
        definition.name shouldBe "aggregation-window-close"
        definition.ownerService shouldBe "aggregation-svc"
        definition.entityScope shouldBe JobEntityScope.ENTITY
        definition.criticality shouldBe JobCriticality.DEADLINE_CRITICAL
        // equality with a positive constant: null, zero and any other length fail
        definition.tolerance shouldBe Duration.ofHours(6)
    }

    @Test
    fun `INV-AC-27727 the job body publishes MISSED for the unclosed due part and for the window with no known span`(
        @TempDir dir: Path,
    ) {
        val payloads = missedPayloads(dir)

        payloads.map { payload ->
            listOf(
                "state",
                "findingCode",
                "aggregateType",
                "businessUnitRef",
                "prescribedPeriod",
            ).map { payload.path(it).asString() } +
                listOf(
                    payload.path("window").path("from").asString(),
                    payload.path("window").path("to").asString(),
                    payload.get("spanKnown")?.toString() ?: "absent",
                )
        } shouldContainExactly
            listOf(
                listOf("MISSED", "ING-027", "PCP", "BU-02", "2022-Q1", "2022-03-28", "2022-03-31", "absent"),
                listOf("MISSED", "ING-027", "POS", "BU-02", "UNKNOWN-SPAN", "2022-03-14", "2022-03-20", "false"),
            )
    }

    @Test
    fun `INV-AC-27727 the MISSED payloads in the outbox validate against the schema of the pinned bundle`(
        @TempDir dir: Path,
    ) {
        val payloads = missedPayloads(dir)

        val identities = payloads.map { it.path("aggregateType").asString() to it.path("businessUnitRef").asString() }
        identities shouldContainExactly listOf("PCP" to "BU-02", "POS" to "BU-02")
        payloads.forEach { schemaErrors(it).shouldBeEmpty() }
    }

    @Test
    fun `INV-AC-27727 a MISSED payload with a look-alike value fails the schema of the pinned bundle`(
        @TempDir dir: Path,
    ) {
        val payloads = missedPayloads(dir)

        payloads.size shouldBe 2
        payloads.forEach { payload ->
            listOf(
                "state" to "missed",
                "findingCode" to "ing-027",
                // a code of the same catalogue, of another family
                "findingCode" to "PER-019",
                "aggregateType" to "pos",
                "spanKnown" to "false",
            ).forEach { (property, text) ->
                val changed = (payload.deepCopy() as ObjectNode).also { it.put(property, text) }
                withClue("$property as the text $text in $payload") { schemaErrors(changed).shouldNotBeEmpty() }
            }
        }
    }
}
