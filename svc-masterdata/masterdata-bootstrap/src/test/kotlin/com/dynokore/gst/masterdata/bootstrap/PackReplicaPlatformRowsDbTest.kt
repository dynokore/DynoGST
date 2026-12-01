package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.adapters.rate.ApprovedSource
import com.dynokore.gst.masterdata.adapters.rate.ConsumedRatePackEvents
import com.dynokore.gst.masterdata.adapters.rate.ScopePackStore
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.CurrentConnection
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.yaml.snakeyaml.Yaml
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

private const val PLATFORM_ONLY = "written under the platform binding only"
private const val PLATFORM_ACTOR = "masterdata-svc"
private val PACK_TABLES = listOf("scope_pack_version", "scope_pack_activation")
private val PACK_FUNCTION_CALLS =
    listOf(
        "select masterdata.store_scope_pack_version('p', 'v', '[]', now())",
        "select masterdata.store_scope_pack_activation('p', 'v', date '2026-01-01', now())",
    )

/** The two pack replica tables emptied by a superuser connection: their rows are shared by every tenant. */
internal fun emptyPackReplica() =
    BoundaryFixture.asSuperuser { c ->
        c.createStatement().use { s -> PACK_TABLES.forEach { s.execute("delete from masterdata.$it") } }
    }

/** The scope pack that approves [sources] (basis `DAILY`) from [from], written under the platform binding. */
internal fun RegistryEnv.approvePlatformPack(
    from: LocalDate,
    now: Instant,
    vararg sources: String,
) {
    emptyPackReplica()
    val packs = context.getBean(ScopePackStore::class.java)
    val runner = context.getBean(TransactionRunner::class.java)
    context.getBean(TenantScope::class.java).bindWorkload(TenantId.PLATFORM) {
        runner.inTransaction {
            packs.stage("sg-scope", "1.0.0", sources.map { ApprovedSource(it, setOf("DAILY")) }, now)
            packs.activate("sg-scope", "1.0.0", from, now)
        }
    }
}

/**
 * INV-T-30673 (INV-AC-30672): the pack replica tables are REFERENCE tables. A pack delivered under the platform tenant
 * through the production consumers is read by every customer tenant and written by no direct statement.
 */
class PackReplicaPlatformRowsDbTest {
    private val day = LocalDate.parse("2026-03-01")

    /** The event log stand-in of the two topics: the consumers read the envelopes through their production wiring. */
    private class Log : EventLogReader {
        val records = HashMap<String, CopyOnWriteArrayList<LogRecord>>()

        fun append(
            topic: String,
            envelope: Envelope,
        ) {
            records
                .getOrPut(topic) { CopyOnWriteArrayList() }
                .add(LogRecord(NEXT_OFFSET.incrementAndGet(), EnvelopeJson().write(envelope)))
        }

        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> = records[topic].orEmpty().filter { it.offset > afterOffset }.take(limit)
    }

    private inner class Env(
        val context: AssertableWebApplicationContext,
        val log: Log,
    ) {
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val packs: ScopePackStore = context.getBean(ScopePackStore::class.java)
        private val feed = RatePackFeed()
        private val catalogue = context.getBean(EventCatalogue::class.java)
        private val mapper = context.getBean(ObjectMapper::class.java)
        private val sink = RebuildRequiredSink { }
        private val clock = context.getBean(Clock::class.java)

        // the production factory methods of RatePackFeed, with the handlers and the scope of the composed context
        val staged: JdbcInboxConsumer =
            feed.rulePackStagedConsumer(
                catalogue,
                log,
                scope,
                sink,
                clock,
                feed.rulePackStagedHandler(packs, mapper),
            )
        val activated: JdbcInboxConsumer =
            feed.rulePackActivatedConsumer(
                catalogue,
                log,
                scope,
                sink,
                clock,
                feed.rulePackActivatedHandler(packs, mapper),
            )
        val t1 = TenantId(UUID.randomUUID())
        val t2 = TenantId(UUID.randomUUID())

        fun envelope(
            type: String,
            data: String,
        ) = Envelope(
            id = EventId(UUID.randomUUID().toString()),
            source = "/gst/rules-svc",
            type = type,
            subject = "sg-scope",
            time = Instant.parse("2026-02-01T00:00:00Z"),
            tenant = TenantId.PLATFORM,
            entity = EntityRef.PLATFORM,
            docUuid = null,
            transactionDate = null,
            docSequence = null,
            instanceId = "rules-svc-0",
            correlation = CorrelationId("c-1"),
            causation = CausationId("c-1"),
            dataJson = data,
        )

        val stagedEvent =
            envelope(
                ConsumedRatePackEvents.RULE_PACK_STAGED,
                """{"packIdentifier":"sg-scope","packType":"SCOPE","version":"1.0.0","artefact":{"manifest":{},""" +
                    """"checksums":{},"signature":"s","contents":{"exchangeRateSources":""" +
                    """[{"sourceId":"MAS","bases":["MID","BUY"]}]}}}""",
            )
        val activatedEvent =
            envelope(
                ConsumedRatePackEvents.RULE_PACK_ACTIVATED,
                """{"packIdentifier":"sg-scope","version":"1.0.0","effectiveFrom":"2026-01-01"}""",
            )

        /** One delivery of both envelopes through the production consumers (the staged one first). */
        fun deliver() {
            log.append(ConsumedRatePackEvents.RULE_PACK_STAGED_TOPIC, stagedEvent)
            log.append(ConsumedRatePackEvents.RULE_PACK_ACTIVATED_TOPIC, activatedEvent)
            staged.pollOnce()
            activated.pollOnce()
        }

        fun approvedUnder(tenant: TenantId): List<ApprovedSource>? =
            scope.bind(tenant, "IDN-OPERATOR") { runner.inTransaction { packs.approvedOn(day) } }

        /** Runs [sql] under the binding of [tenant] as the runtime login: the SQLSTATE, or null when it ran. */
        fun stateUnder(
            tenant: TenantId,
            sql: String,
        ): String? = refusalUnder(tenant, sql)?.sqlState

        /** The refusal of [sql] under the binding of [tenant], or null when it ran. */
        fun refusalUnder(
            tenant: TenantId,
            sql: String,
        ): SQLException? =
            try {
                scope.bind(tenant, PLATFORM_ACTOR) {
                    runner.inTransaction {
                        (runner as CurrentConnection).require().createStatement().use { it.execute(sql) }
                    }
                }
                null
            } catch (e: Exception) {
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().first()
            }

        /** Runs [sql] as the runtime login with nothing bound. */
        fun stateUnbound(sql: String): String? = BoundaryFixture.asRuntime { c -> attempt(c, sql) }

        /** The refusal text of [sql] as the runtime login with nothing bound. */
        fun messageUnbound(sql: String): String? =
            BoundaryFixture.asRuntime { c ->
                try {
                    c.createStatement().use { it.execute(sql) }
                    null
                } catch (e: SQLException) {
                    e.message
                }
            }

        fun rows(): Map<String, List<String>> =
            BoundaryFixture.asSuperuser { c ->
                PACK_TABLES.associateWith { table ->
                    c.createStatement().use { s ->
                        s.executeQuery("select t::text from masterdata.$table t order by 1").use { rs ->
                            generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                        }
                    }
                }
            }

        fun columns(table: String): List<String> =
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use { s ->
                    s
                        .executeQuery(
                            "select column_name from information_schema.columns " +
                                "where table_schema = 'masterdata' and table_name = '$table' order by ordinal_position",
                        ).use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
                }
            }
    }

    private fun attempt(
        c: Connection,
        sql: String,
    ): String? =
        try {
            c.createStatement().use { it.execute(sql) }
            null
        } catch (e: SQLException) {
            e.sqlState
        }

    private fun run(block: Env.() -> Unit) {
        emptyPackReplica()
        val log = Log()
        val runner: WebApplicationContextRunner = 
            BoundaryFixture.runner()
        runner.run { context ->
            context.startupFailure?.let { throw it }
            Env(context, log).block()
        }
    }

    @Test
    fun `INV-AC-30672 before any event the read of a customer tenant returns no pack`() =
        run {
            assertThat(approvedUnder(t1)).isNull()
            assertThat(rows().values.flatten()).isEmpty()
        }

    @Test
    fun `INV-AC-30672 a pack delivered under the platform tenant is read by every tenant and a second delivery changes no row`() =
        run {
            deliver()
            val expected = listOf(ApprovedSource("MAS", setOf("MID", "BUY")))
            assertThat(approvedUnder(t1)).isEqualTo(expected)
            assertThat(approvedUnder(t2)).isEqualTo(expected)
            val after = rows()
            assertThat(after.values).allSatisfy { assertThat(it).hasSize(1) }
            assertThat(after.values.flatten()).allSatisfy { assertThat(it).contains("ffffffff-ffff-ffff-ffff-ffffffffffff") }
            deliver()
            assertThat(rows()).isEqualTo(after)
            assertThat(approvedUnder(t1)).isEqualTo(expected)
            assertThat(approvedUnder(t2)).isEqualTo(expected)
        }

    @Test
    fun `INV-AC-30672 with no binding every pack table shows no row`() =
        run {
            deliver()
            BoundaryFixture.asRuntime { c ->
                PACK_TABLES.forEach { table ->
                    c.createStatement().use { s ->
                        s.executeQuery("select count(*) from masterdata.$table").use {
                            it.next()
                            assertThat(it.getInt(1)).describedAs(table).isZero()
                        }
                    }
                }
            }
        }

    @Test
    fun `INV-AC-30672 every direct insert update and delete of the runtime login is refused and changes no row`() =
        run {
            deliver()
            val before = rows()
            val statements =
                mapOf(
                    "scope_pack_version" to
                        listOf(
                            "insert into masterdata.scope_pack_version values " +
                                "('ffffffff-ffff-ffff-ffff-ffffffffffff', 'p', 'v', '[]', now())",
                            "update masterdata.scope_pack_version set recorded_at = now()",
                            "delete from masterdata.scope_pack_version",
                        ),
                    "scope_pack_activation" to
                        listOf(
                            "insert into masterdata.scope_pack_activation values " +
                                "('ffffffff-ffff-ffff-ffff-ffffffffffff', 'p', 'v', date '2026-01-01', now())",
                            "update masterdata.scope_pack_activation set recorded_at = now()",
                            "delete from masterdata.scope_pack_activation",
                        ),
                )
            listOf(t1, TenantId.PLATFORM).forEach { tenant ->
                statements.forEach { (table, sqls) ->
                    sqls.forEach { sql ->
                        assertThat(stateUnder(tenant, sql)).describedAs("$table: $sql under $tenant").isEqualTo("42501")
                    }
                }
            }
            assertThat(rows()).isEqualTo(before)
        }

    @Test
    fun `INV-AC-30672 no column of either table is writable by the runtime login under the platform binding`() =
        run {
            deliver()
            val before = rows()
            PACK_TABLES.forEach { table ->
                val columns = columns(table)
                assertThat(columns).describedAs(table).isNotEmpty()
                columns.forEach { column ->
                    val sql = "update masterdata.$table set $column = $column"
                    assertThat(stateUnder(TenantId.PLATFORM, sql)).describedAs(sql).isEqualTo("42501")
                }
            }
            assertThat(rows()).isEqualTo(before)
        }

    @Test
    fun `INV-AC-30672 every write function is refused under a customer tenant and with no tenant bound`() =
        run {
            deliver()
            val before = rows()
            PACK_FUNCTION_CALLS.forEach { sql ->
                assertThat(stateUnder(t1, sql)).describedAs("$sql under T1").isEqualTo("42501")
                assertThat(stateUnbound(sql)).describedAs("$sql unbound").isEqualTo("42501")
                // the refusal is the function's own check of the binding, not the row-level security behind it
                assertThat(refusalUnder(t1, sql)?.message).describedAs("$sql under T1").contains(PLATFORM_ONLY)
                assertThat(messageUnbound(sql)).describedAs("$sql unbound").contains(PLATFORM_ONLY)
            }
            assertThat(rows()).isEqualTo(before)
        }

    @Test
    fun `INV-AC-30672 a write function answers the platform binding`() =
        run {
            assertThat(stateUnder(TenantId.PLATFORM, PACK_FUNCTION_CALLS.first())).isNull()
            assertThat(rows().getValue("scope_pack_version")).hasSize(1)
        }

    @Test
    fun `INV-AC-30672 a superuser insert with the tenant of a customer is refused by the check`() =
        run {
            BoundaryFixture.asSuperuser { c ->
                assertThat(
                    attempt(
                        c,
                        "insert into masterdata.scope_pack_version values " +
                            "('${t1.value}', 'p', 'v', '[]', now())",
                    ),
                ).isEqualTo("23514")
                assertThat(
                    attempt(
                        c,
                        "insert into masterdata.scope_pack_activation values " +
                            "('${t1.value}', 'p', 'v', date '2026-01-01', now())",
                    ),
                ).isEqualTo("23514")
            }
            assertThat(rows().values.flatten()).isEmpty()
        }

    @Test
    fun `INV-AC-30672 the bootstrap configuration names exactly the two pack tables as reference tables`() {
        val file = Path.of("src", "main", "resources", "application.yaml")
        val root = Yaml().load<Map<*, *>>(Files.readString(file))
        val tenancy = (root["inv"] as Map<*, *>)["tenancy"] as Map<*, *>
        val names = (tenancy["reference-tables"] as List<*>).map { it.toString() }
        assertThat(names).containsExactlyInAnyOrder("masterdata.scope_pack_version", "masterdata.scope_pack_activation")
    }

    private companion object {
        /** Offsets of the stand-in log never repeat in one JVM, so the stored consumer position stays valid. */
        val NEXT_OFFSET = AtomicLong(0)
    }
}
