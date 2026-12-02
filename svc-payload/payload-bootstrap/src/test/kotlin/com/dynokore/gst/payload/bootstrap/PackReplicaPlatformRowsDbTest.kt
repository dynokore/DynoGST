package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.packs.JooqMdePackReplica
import com.dynokore.gst.payload.adapters.packs.JooqRulePackReplica
import com.dynokore.gst.payload.adapters.packs.RulePackEventsHandler
import com.dynokore.gst.payload.application.MdePackSource
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.PollResult
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.context.ApplicationContext
import org.springframework.core.io.ClassPathResource
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** The three pack replica tables, in the order of the checks below. */
internal val PACK_REPLICA_TABLES =
    listOf("payload.pack_identity", "payload.mde_pack_replica", "payload.rule_pack_replica")

/**
 * The pack replica tables are shared by every case of a test JVM and hold platform rows only (INV-T-30671): a case that
 * delivers or seeds packs starts by emptying them (as the superuser, which row security does not filter).
 */
internal fun clearPackReplica() {
    PayloadDb.superuser().use { c ->
        c.createStatement().use { st ->
            st.executeUpdate("delete from payload.rule_pack_replica")
            st.executeUpdate("delete from payload.mde_pack_replica")
            st.executeUpdate("delete from payload.pack_identity")
        }
    }
}

/** Rows of [table] seen by the runtime login with no tenant bound. */
internal fun packRowsWithNoBinding(table: String): Int =
    PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
        c.createStatement().use { st ->
            st.executeQuery("select count(*) from $table").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

/**
 * INV-AC-30670 through the production inbox consumers and handler, the production beans and the runtime login over
 * PostgreSQL: the packs delivered under the platform tenant are read by every tenant and written by no direct
 * statement.
 */
class PackReplicaPlatformRowsDbTest {
    /** The pack replica holds the platform tenant's rows and is shared by the cases of the JVM (INV-T-30671). */
    @AfterEach
    fun emptyPackReplica() = clearPackReplica()

    private val actor = "svc:payload-svc"
    private val json = EnvelopeJson()

    private class Log : EventLogReader {
        private val records = mutableMapOf<String, MutableList<LogRecord>>()

        fun add(
            topic: String,
            envelopeJson: String,
        ) {
            val list = records.getOrPut(topic) { mutableListOf() }
            list += LogRecord(list.size + 1L, envelopeJson)
        }

        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> = records[topic].orEmpty().filter { it.offset > afterOffset }.take(limit)
    }

    private inner class Boundary(
        val context: ApplicationContext,
    ) {
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val dsl: DSLContext = context.getBean(DSLContext::class.java)
        val replica: JooqMdePackReplica = context.getBean(JooqMdePackReplica::class.java)
        val rules: JooqRulePackReplica = context.getBean(JooqRulePackReplica::class.java)
        val source: MdePackSource = context.getBean(MdePackSource::class.java)
        private val catalogue: EventCatalogue = context.getBean(EventCatalogue::class.java)
        private val log = Log()
        private val consumerName = PackReplicaConfiguration.CONSUMER + "-" + UUID.randomUUID()

        fun deliver(
            tenant: TenantId,
            staged: Boolean,
            data: String,
        ): PollResult {
            val type = if (staged) RulePackEventsHandler.STAGED_TYPE else RulePackEventsHandler.ACTIVATED_TYPE
            val topic = if (staged) RulePackEventsHandler.STAGED_TOPIC else RulePackEventsHandler.ACTIVATED_TOPIC
            log.add(topic, json.write(envelope(tenant, type, data)))
            return JdbcInboxConsumer(
                ConsumerSubscription(consumerName, topic, PackReplicaConfiguration.SCHEMA),
                catalogue,
                log,
                scope,
                dsl,
                RulePackEventsHandler(type, replica, rules),
                RebuildRequiredSink { },
                Clock.systemUTC(),
            ).pollOnce()
        }

        fun <T> tx(
            tenant: TenantId,
            body: () -> T,
        ): T = scope.bind(tenant, actor) { runner.inTransaction { body() } }

        /** The SQLSTATE of the statement the runtime login runs under the binding of [tenant]; null when it ran. */
        fun attempt(
            tenant: TenantId,
            sql: String,
        ): String? =
            tx(tenant) {
                dsl.connectionResult { c ->
                    val savepoint = c.setSavepoint()
                    try {
                        c.createStatement().use { it.execute(sql) }
                        null
                    } catch (e: SQLException) {
                        c.rollback(savepoint)
                        e.sqlState
                    }
                }
            }
    }

    private fun envelope(
        tenant: TenantId,
        type: String,
        data: String,
    ) = Envelope(
        id = EventId(UUID.randomUUID().toString()),
        source = "/gst/rules-svc",
        type = type,
        subject = "P-PACK",
        time = Instant.parse("2026-11-09T08:00:00Z"),
        tenant = tenant,
        entity = if (tenant.isPlatform) EntityRef.PLATFORM else EntityRef("E-001"),
        docUuid = null,
        transactionDate = null,
        docSequence = null,
        instanceId = "rules-svc-0",
        correlation = CorrelationId("corr-1"),
        causation = CausationId("cause-1"),
        dataJson = data,
    )

    private fun staged(
        type: String,
        id: String,
        contents: String,
    ) = """{"packIdentifier":"$id","packType":"$type","version":"1.0.0","effectiveFrom":"2026-12-01",""" +
        """"minEngineVersion":"1.0.0","artefact":{"manifest":{},"checksums":{},"signature":"s","contents":$contents}}"""

    private fun activated(id: String) = """{"packIdentifier":"$id","version":"1.0.0","effectiveFrom":"2026-12-01"}"""

    private val packs =
        listOf(
            Triple("MDE", "P-MDE", """{"m":1}"""),
            Triple(RulePackEventsHandler.SCHEMATRON_PACK_TYPE, "P-SCH", """{"s":1}"""),
            Triple(RulePackEventsHandler.SEVERITY_OVERRIDE_PACK_TYPE, "P-SEV", """{"v":1}"""),
        )

    private fun run(
        dir: Path,
        block: Boundary.(TenantId, TenantId) -> Unit,
    ) {
        clearPackReplica()
        PayloadContext.online(dir).run { context ->
            Boundary(context).block(TenantId(UUID.randomUUID()), TenantId(UUID.randomUUID()))
        }
    }

    private fun scalar(sql: String): String =
        PayloadDb.superuser().use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    /** Row count and a digest of every row of the three tables, as the superuser. */
    private fun snapshot(): List<String> =
        PACK_REPLICA_TABLES.map {
            scalar("select count(*) || ':' || coalesce(md5(string_agg(t::text, '|' order by t::text)), '') from $it t")
        }

    private fun Boundary.reads(tenant: TenantId): List<String?> =
        tx(tenant) {
            listOf(
                source.active()?.let { "${it.identifier}|${it.version}|${it.contents}" },
                replica.active()?.let { "${it.packIdentifier}|${it.version}|${it.contentsJson}" },
                rules.active(RulePackEventsHandler.SCHEMATRON_PACK_TYPE)?.let {
                    "${it.packIdentifier}|${it.version}|${it.contentsJson}"
                },
                rules.active(RulePackEventsHandler.SEVERITY_OVERRIDE_PACK_TYPE)?.let {
                    "${it.packIdentifier}|${it.version}|${it.contentsJson}"
                },
                rules.contentsOfVersion(RulePackEventsHandler.SCHEMATRON_PACK_TYPE, "1.0.0"),
            )
        }

    private fun validRows() =
        mapOf(
            "payload.pack_identity" to
                "insert into payload.pack_identity (tenant_id, pack_identifier, pack_type) values ('%s', 'x', 'MDE')",
            "payload.mde_pack_replica" to
                "insert into payload.mde_pack_replica (tenant_id, pack_identifier, pack_version, contents) " +
                "values ('%s', 'x', '1', '{}')",
            "payload.rule_pack_replica" to
                "insert into payload.rule_pack_replica " +
                "(tenant_id, pack_type, pack_identifier, pack_version, contents) " +
                "values ('%s', '${RulePackEventsHandler.SCHEMATRON_PACK_TYPE}', 'x', '1', '{}')",
        )

    private fun columns(table: String): List<String> =
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select column_name from information_schema.columns where table_schema = 'payload' " +
                        "and table_name = ? order by ordinal_position",
                ).use { st ->
                    st.setString(1, table.substringAfter('.'))
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) add(rs.getString(1))
                        }
                    }
                }
        }

    private val allFunctionCalls =
        listOf(
            "select payload.record_pack_identity('a', 'MDE')",
            "select payload.store_mde_pack_version('a', '1', '{}'::jsonb)",
            "select payload.activate_mde_pack_version('a', '1')",
            "select payload.store_rule_pack_version(" +
                "'${RulePackEventsHandler.SCHEMATRON_PACK_TYPE}', 'a', '1', '{}'::jsonb)",
            "select payload.activate_rule_pack_version(" +
                "'${RulePackEventsHandler.SCHEMATRON_PACK_TYPE}', 'a', '1')",
        )

    @Test
    fun `INV-AC-30670 a platform pack is read by every tenant and written by no direct statement`(
        @TempDir dir: Path,
    ) = run(dir) { t1, t2 ->
        reads(t1) shouldBe listOf(null, null, null, null, null)
        val delivered = deliverEveryPackTwice()
        val expected = reads(t1)
        expected.all { it != null } shouldBe true
        reads(t2) shouldBe expected
        expected[0] shouldBe "P-MDE|1.0.0|{\"m\": 1}"
        expected[2] shouldBe "P-SCH|1.0.0|{\"s\": 1}"
        expected[3] shouldBe "P-SEV|1.0.0|{\"v\": 1}"
        for (table in PACK_REPLICA_TABLES) packRowsWithNoBinding(table) shouldBe 0

        directWritesRefused(t1)
        directWritesRefused(TenantId.PLATFORM)
        for (call in allFunctionCalls) attempt(t1, call) shouldBe "42501"
        for (call in allFunctionCalls) stateWithNoBinding(call) shouldBe "42501"
        snapshot() shouldBe delivered
        for (table in PACK_REPLICA_TABLES) {
            val row = validRows().getValue(table).replace("%s", t1.value.toString())
            PayloadDb.superuser().use { c -> stateOf(c, row) } shouldBe "23514"
        }
        snapshot() shouldBe delivered
    }

    /** Delivers the staged and activated event of every pack, then each again; the second delivery changes no row. */
    private fun Boundary.deliverEveryPackTwice(): List<String> {
        val applied = PollResult(applied = 1, ignored = 0, duplicates = 0, stale = 0, deadLettered = 0)
        for ((type, id, contents) in packs) {
            deliver(TenantId.PLATFORM, true, staged(type, id, contents)) shouldBe applied
            deliver(TenantId.PLATFORM, false, activated(id)) shouldBe applied
        }
        val delivered = snapshot()
        for ((type, id, contents) in packs) {
            deliver(TenantId.PLATFORM, true, staged(type, id, contents)).ignored shouldBe 1
            deliver(TenantId.PLATFORM, false, activated(id)).ignored shouldBe 1
        }
        snapshot() shouldBe delivered
        return delivered
    }

    /** Insert, update, delete and the one-column updates of every table are refused to the runtime login. */
    private fun Boundary.directWritesRefused(tenant: TenantId) {
        for (table in PACK_REPLICA_TABLES) {
            val row = validRows().getValue(table).replace("%s", tenant.value.toString())
            attempt(tenant, row) shouldBe "42501"
            attempt(tenant, "update $table set tenant_id = tenant_id") shouldBe "42501"
            attempt(tenant, "delete from $table") shouldBe "42501"
            for (column in columns(table)) attempt(tenant, "update $table set $column = $column") shouldBe "42501"
        }
    }

    private fun stateOf(
        c: java.sql.Connection,
        sql: String,
    ): String? =
        try {
            c.createStatement().use { it.execute(sql) }
            null
        } catch (e: SQLException) {
            e.sqlState
        }

    private fun stateWithNoBinding(sql: String): String? =
        PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c -> stateOf(c, sql) }

    @Test
    fun `INV-AC-30670 the reference table entries of the bootstrap application yaml are exactly the pack tables`() {
        val factory = YamlPropertiesFactoryBean()
        factory.setResources(ClassPathResource("application.yaml"))
        val properties = factory.getObject()!!
        val entries =
            properties
                .stringPropertyNames()
                .filter { it == "inv.tenancy.reference-tables" || it.startsWith("inv.tenancy.reference-tables[") }
                .flatMap { properties.getProperty(it).split(',') }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        entries.sorted() shouldContainExactly PACK_REPLICA_TABLES.sorted()
        entries.toSet().size shouldBe entries.size
    }
}
