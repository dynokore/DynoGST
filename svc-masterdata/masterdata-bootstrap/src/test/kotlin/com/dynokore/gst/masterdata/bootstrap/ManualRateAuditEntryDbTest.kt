package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.application.rate.RateStore
import com.dynokore.gst.masterdata.application.rate.SaveResult
import com.dynokore.gst.masterdata.domain.rate.ExchangeRate
import com.dynokore.gst.masterdata.domain.rate.Provenance
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import jakarta.servlet.Filter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val DAY = "2026-03-20"

/** Test-side faults, each off unless a case arms it; the service's own audit writer and rate store do the work. */
private class Faults {
    /** The audit write fails after the service's own writer has appended its outbox row. */
    @Volatile var auditFails = false

    /** `latest` answers as a writer that read before the other entry committed. */
    @Volatile var staleLatest = false

    /** `history` also shows the revision that a concurrent entry added after the one just stored. */
    @Volatile var laterRevisionInHistory = false

    fun processor(): BeanPostProcessor =
        object : BeanPostProcessor {
            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any =
                when {
                    bean is AuditWriter && bean !is FailingAuditWriter -> FailingAuditWriter(bean, this@Faults)
                    bean is RateStore && bean !is FaultyRateStore -> FaultyRateStore(bean, this@Faults)
                    else -> bean
                }
        }
}

private class FailingAuditWriter(
    private val delegate: AuditWriter,
    private val faults: Faults,
) : AuditWriter {
    override fun record(
        entry: AuditEntry,
        context: EventContext,
    ): Envelope {
        val written = delegate.record(entry, context)
        if (faults.auditFails) throw AuditWriteFailed(IllegalStateException("audit write made to fail"))
        return written
    }
}

private class FaultyRateStore(
    private val delegate: RateStore,
    private val faults: Faults,
) : RateStore by delegate {
    override fun latest(
        source: String,
        baseCurrency: String,
        quoteCurrency: String,
        date: LocalDate,
    ): ExchangeRate? = if (faults.staleLatest) null else delegate.latest(source, baseCurrency, quoteCurrency, date)

    override fun history(
        source: String,
        baseCurrency: String,
        quoteCurrency: String,
        date: LocalDate,
    ): List<ExchangeRate> {
        val stored = delegate.history(source, baseCurrency, quoteCurrency, date)
        if (!faults.laterRevisionInHistory) return stored
        val last = stored.last()
        return stored + last.copy(revision = last.revision + 1, evidenceRef = "EVD-LATER")
    }
}

/** One outbox row of an `AuditEntryRecorded` event, as stored. */
private data class AuditRow(
    val entityRef: String,
    val subject: String,
    val data: JsonNode,
)

private data class Reply(
    val status: Int,
    val body: String,
)

/**
 * INV-AC-30519 (INV-T-30520, INV-REQ-2588) at the HTTP boundary of `enterRate`: the real context over real PostgreSQL,
 * the identity filters of service-runtime, the service's own audit writer, and the outbox and rate rows read from the
 * database.
 */
class ManualRateAuditEntryDbTest {
    private val rates = "/internal/v1/masterdata/exchange-rates"
    private val tenant = TenantId(UUID.randomUUID())
    private val faults = Faults()
    private val longActor = "IDN-" + "X".repeat(200)

    private val resolver =
        EndUserPrincipalResolver { header ->
            val actor =
                when (header) {
                    "Bearer T-OP" -> OPERATOR
                    "Bearer T-OP2" -> TestPermissions.OTHER_OPERATOR
                    "Bearer T-NOKEY" -> "IDN-NOKEY"
                    "Bearer T-LOOK" -> TestPermissions.LOOKALIKE_IMPORTER
                    "Bearer T-LONG" -> longActor
                    else -> null
                }
            actor?.let { EndUserPrincipal(it, tenant, setOf(EntityRef("E-001"))) }
        }

    private fun run(block: (Env) -> Unit) {
        BoundaryFixture
            .runner()
            .withBean(EndUserPrincipalResolver::class.java, { resolver })
            .withBean(BeanPostProcessor::class.java, { faults.processor() })
            .withPropertyValues("service-runtime.idempotency.schema=masterdata")
            .run { context ->
                context.startupFailure?.let { throw it }
                block(Env(context))
            }
    }

    private inner class Env(
        val context: AssertableWebApplicationContext,
    ) {
        private val mapper = JsonMapper()
        private val mvc =
            MockMvcBuilders
                .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                .also { it.addFilters<DefaultMockMvcBuilder>(*filters()) }
                .build()

        private fun filters(): Array<Filter> =
            listOf("endUserPrincipalBindingFilter", "entityRefScopeFilter")
                .map { context.getBean(it, FilterRegistrationBean::class.java) }
                .sortedBy { it.order }
                .map { it.filter as Filter }
                .toTypedArray()

        @Suppress("LongParameterList") // a test request builder: every part is optional
        fun enter(
            source: String,
            rate: String = "1.35800000",
            evidence: String = "EVD-1",
            currency: String = "USD",
            token: String? = "T-OP",
            key: String = UUID.randomUUID().toString(),
        ): Reply {
            val request =
                MockMvcRequestBuilders
                    .post(rates)
                    .header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """{"currency":"$currency","date":"$DAY","source":"$source","rate":"$rate",""" +
                            """"evidenceRef":"$evidence"}""",
                    )
            if (token != null) request.header("Authorization", "Bearer $token")
            val response = mvc.perform(request).andReturn().response
            return Reply(response.status, response.contentAsString)
        }

        fun code(reply: Reply): String? = mapper.readTree(reply.body).get("code")?.asString()

        fun json(text: String): JsonNode = mapper.readTree(text)

        /** Every `AuditEntryRecorded` outbox row of the tenant, whatever its action, oldest first. */
        fun audits(): List<AuditRow> =
            BoundaryFixture.asSuperuser { c ->
                c
                    .createStatement()
                    .executeQuery(
                        "select entity_ref, subject, data::text from masterdata.outbox " +
                            "where tenant_id = '${tenant.value}'::uuid and type like '%.AuditEntryRecorded.%' " +
                            "order by seq",
                    ).use { rs ->
                        val out = mutableListOf<AuditRow>()
                        while (rs.next()) {
                            out += AuditRow(rs.getString(1), rs.getString(2), mapper.readTree(rs.getString(3)))
                        }
                        out
                    }
            }

        fun entries(): List<AuditRow> = audits().filter { it.data.get("action").asString() == "enterRate" }

        fun rateRows(source: String): Int =
            BoundaryFixture.asSuperuser { c ->
                c
                    .createStatement()
                    .executeQuery(
                        "select count(*) from masterdata.exchange_rate " +
                            "where tenant_id = '${tenant.value}'::uuid and source = '$source'",
                    ).use {
                        it.next()
                        it.getInt(1)
                    }
            }

        /** Stores [rate] without `enterRate`, as a rate import does. */
        fun seed(rate: ExchangeRate) {
            val tx = context.getBean(TransactionRunner::class.java)
            val store = context.getBean(RateStore::class.java)
            val saved =
                context.getBean(TenantContext::class.java).bind(tenant, OPERATOR) {
                    tx.inTransaction { store.save(rate) }
                }
            check(saved == SaveResult.Saved)
        }
    }

    private fun AuditRow.member(name: String): String? = data.get(name)?.asString()

    private fun assertEntry(
        row: AuditRow,
        actor: String,
        source: String,
        reason: String,
    ) {
        val scope = "exchange-rate:$source/USD/SGD/2026-03-20"
        assertThat(row.member("actor")).isEqualTo(actor)
        assertThat(row.member("action")).isEqualTo("enterRate")
        assertThat(row.member("scope")).isEqualTo(scope)
        assertThat(row.member("reason")).isEqualTo(reason)
        assertThat(row.subject).isEqualTo(scope)
        assertThat(row.entityRef).isEqualTo("00000000-0000-0000-0000-000000000000")
    }

    @Test
    fun `INV-AC-30519 a first entry adds one audit row with no prior state and the key in lower case as reason`() =
        run { env ->
            val source = unique("MAS")
            val reply = env.enter(source, key = "6F9619FF-8B86-4D01-B42D-00C04FC964FF")
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            assertThat(env.audits()).hasSize(1)
            val row = env.audits().single()
            assertEntry(row, "IDN-OPERATOR", source, "6f9619ff-8b86-4d01-b42d-00c04fc964ff")
            assertThat(row.data.has("priorState")).isFalse()
            assertThat(env.rateRows(source)).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30519 a second entry adds one audit row whose prior state is the first revision`() =
        run { env ->
            val source = unique("MAS")
            assertThat(env.enter(source, "1.35800000", "EVD-FIRST").status).isEqualTo(201)
            val key = UUID.randomUUID().toString()
            val reply = env.enter(source, "1.41000000", "EVD-SECOND", token = "T-OP2", key = key)
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            assertThat(env.audits()).hasSize(2)
            val row = env.audits().last()
            assertEntry(row, "IDN-OPERATOR-2", source, key)
            assertThat(row.data.get("priorState")).isEqualTo(
                env.json(
                    """{"previous":{"revision":1,"rate":"1.35800000","provenance":"MANUAL_ENTRY",""" +
                        """"evidenceRef":"EVD-FIRST","importId":null}}""",
                ),
            )
        }

    @Test
    fun `INV-AC-30519 the prior state is the revision below the stored one even when a later one is visible`() =
        run { env ->
            val source = unique("MAS")
            assertThat(env.enter(source, "1.31000000", "EVD-1").status).isEqualTo(201)
            assertThat(env.enter(source, "1.32000000", "EVD-2").status).isEqualTo(201)
            faults.laterRevisionInHistory = true
            assertThat(env.enter(source, "1.33000000", "EVD-3").status).isEqualTo(201)
            assertThat(env.audits()).hasSize(3)
            assertThat(
                env
                    .audits()
                    .last()
                    .data
                    .get("priorState"),
            ).isEqualTo(
                env.json(
                    """{"previous":{"revision":2,"rate":"1.32000000","provenance":"MANUAL_ENTRY",""" +
                        """"evidenceRef":"EVD-2","importId":null}}""",
                ),
            )
        }

    @Test
    fun `INV-AC-30519 an imported earlier revision is recorded with its import id and a null evidence reference`() =
        run { env ->
            val source = unique("MAS")
            env.seed(
                ExchangeRate(
                    source = source,
                    baseCurrency = "USD",
                    quoteCurrency = "SGD",
                    date = LocalDate.of(2026, 3, 20),
                    rate = BigDecimal("1.29000000"),
                    provenance = Provenance.IMPORT,
                    evidenceRef = null,
                    revision = 1,
                    importId = "IMP-30519",
                ),
            )
            assertThat(env.enter(source).status).isEqualTo(201)
            assertThat(env.audits()).hasSize(1)
            assertThat(
                env
                    .audits()
                    .single()
                    .data
                    .get("priorState"),
            ).isEqualTo(
                env.json(
                    """{"previous":{"revision":1,"rate":"1.29000000","provenance":"IMPORT",""" +
                        """"evidenceRef":null,"importId":"IMP-30519"}}""",
                ),
            )
        }

    @Test
    fun `INV-AC-30519 each refusal keeps its response and adds no audit row of enterRate and no revision`() =
        run { env ->
            val source = unique("MAS")
            assertThat(env.enter(source).status).isEqualTo(201)
            val refusals =
                listOf(
                    Triple("no token", env.enter(source, token = null), 401 to "SRT-003"),
                    Triple("no permission", env.enter(source, token = "T-NOKEY"), 403 to "SRT-004"),
                    Triple("look-alike key", env.enter(source, token = "T-LOOK"), 403 to "SRT-004"),
                    Triple("actor too long", env.enter(source, token = "T-LONG"), 403 to "SRT-004"),
                    Triple("blank evidence", env.enter(source, evidence = " "), 400 to "SRT-001"),
                    Triple("currency", env.enter(source, currency = "usd"), 400 to "SRT-001"),
                    Triple("blank source", env.enter("  "), 400 to "SRT-001"),
                    Triple("rate zero", env.enter(source, rate = "0"), 400 to "SRT-001"),
                    Triple("key not a UUID", env.enter(source, key = "not-a-uuid"), 400 to "SRT-001"),
                )
            refusals.forEach { (name, reply, expected) ->
                assertThat(reply.status to env.code(reply)).describedAs("$name: ${reply.body}").isEqualTo(expected)
            }
            faults.staleLatest = true
            val conflict = env.enter(source, "1.50000000")
            assertThat(conflict.status to env.code(conflict)).describedAs(conflict.body).isEqualTo(409 to "SRT-008")
            assertThat(env.entries()).hasSize(1)
            assertThat(env.rateRows(source)).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30519 a failed audit write fails the call and commits neither a revision nor an audit row`() =
        run { env ->
            val source = unique("MAS")
            val key = UUID.randomUUID().toString()
            faults.auditFails = true
            val failed = runCatching { env.enter(source, key = key) }
            // an exception out of the dispatcher is a failed call too
            assertThat(failed.getOrNull()?.status ?: 500).isGreaterThanOrEqualTo(500)
            assertThat(env.rateRows(source)).isZero()
            assertThat(env.audits()).isEmpty()
            faults.auditFails = false
            val retry = env.enter(source, key = key)
            assertThat(retry.status).describedAs(retry.body).isEqualTo(201)
            assertThat(env.rateRows(source)).isEqualTo(1)
            assertThat(env.audits()).hasSize(1)
            assertThat(
                env
                    .audits()
                    .single()
                    .data
                    .has("priorState"),
            ).isFalse()
        }
}
