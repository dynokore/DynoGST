package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SignedBindings
import com.dynokore.gst.submission.adapters.SubmissionDb
import com.dynokore.gst.submission.application.pack.CalendarActivationReader
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.OutboxSchema
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancyjooq.TenancyJooq
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-30677: a pack delivered under the platform tenant is read by every customer tenant and written by no direct
 * statement. The production consumers (the handler beans of the bootstrap context, driven by the library
 * `JdbcInboxConsumer`) deliver the events; the reads are the production `calendarActivations`.
 */
class PackReplicaPlatformRowsDbTest {
    private val json = EnvelopeJson()
    private val platform = TenantId.PLATFORM.value
    private val tables = listOf("calendar_pack_version", "calendar_pack_activation")

    @BeforeEach
    @AfterEach
    fun emptyPackTables() {
        SubmissionDb.superuser().use { c ->
            c.createStatement().use {
                it.executeUpdate("delete from submission.calendar_pack_activation")
                it.executeUpdate("delete from submission.calendar_pack_version")
            }
        }
    }

    private class ListReader(
        val records: MutableList<LogRecord> = mutableListOf(),
    ) : EventLogReader {
        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> = records.filter { it.offset > afterOffset }.take(limit)
    }

    private inner class Kit(
        context: ApplicationContext,
    ) {
        val tenants: TenantContext = context.getBean(TenantContext::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val catalogue: EventCatalogue = context.getBean(EventCatalogue::class.java)
        val reader: CalendarActivationReader = context.getBean(CalendarActivationReader::class.java)
        private val stagedHandler = context.getBean("calendarPackStagedMarginHandler", EventHandler::class.java)
        private val activatedHandler = context.getBean("packActivatedHandler", EventHandler::class.java)
        private val name = "t30679-" + UUID.randomUUID()
        private val stagedReader = ListReader()
        private val activatedReader = ListReader()
        private var offset = 0L

        fun deliver(
            staged: Boolean,
            e: Envelope,
        ) {
            val source = if (staged) stagedReader else activatedReader
            source.records += LogRecord(++offset, json.write(e))
            val sub =
                if (staged) {
                    PackMarginConsumers.rulePackStagedSubscription()
                } else {
                    PackMarginConsumers.rulePackActivatedSubscription()
                }
            val result =
                JdbcInboxConsumer(
                    ConsumerSubscription(name, sub.topic, sub.schema),
                    catalogue,
                    source,
                    scope,
                    TenancyJooq.dslContext(OutboxSchema.jooqTables("submission"), tenants, runner),
                    if (staged) stagedHandler else activatedHandler,
                    RebuildRequiredSink { },
                ).pollOnce()
            result.deadLettered shouldBe 0
        }

        fun activationsOf(
            tenant: UUID,
            date: String,
            named: UUID = tenant,
        ) = tenants.bind(TenantId(tenant), "svc:submission-svc") {
            runner.inTransaction { reader.calendarActivations(TenantId(named), LocalDate.parse(date)) }
        }
    }

    private fun envelope(
        type: String,
        data: String,
    ) = Envelope(
        id = EventId(UUID.randomUUID().toString()),
        source = "/gst/rules-svc",
        type = type,
        subject = "P-CAL",
        time = Instant.parse("2026-10-19T08:00:00Z"),
        tenant = TenantId.PLATFORM,
        entity = EntityRef.PLATFORM,
        docUuid = null,
        transactionDate = null,
        docSequence = null,
        instanceId = "rules-svc-0",
        correlation = CorrelationId("corr-1"),
        causation = CausationId("cause-1"),
        dataJson = data,
    )

    private fun staged(version: String) =
        envelope(
            STAGED,
            """{"packIdentifier":"P-CAL","packType":"calendar","version":"$version","effectiveFrom":"2026-01-01",
            |"artefact":{"contents":{"safetyMargin":{"value":5,"unit":"DAYS"}}}}
            """.trimMargin(),
        )

    private fun activated(version: String) =
        envelope(ACTIVATED, """{"packIdentifier":"P-CAL","version":"$version","effectiveFrom":"2026-01-01"}""")

    private fun run(
        dir: Path,
        block: Kit.() -> Unit,
    ) {
        SubmissionContext.online(dir).run { context -> Kit(context).block() }
    }

    private fun count(table: String): Long =
        SubmissionDb.superuser().use { c ->
            c.createStatement().use { st ->
                st.executeQuery("select count(*) from submission.$table").use {
                    it.next()
                    it.getLong(1)
                }
            }
        }

    private fun deliverAll(kit: Kit) {
        repeat(2) {
            // the second round is a redelivery under new event ids
            kit.deliver(true, staged("1"))
            kit.deliver(false, activated("1"))
        }
    }

    private fun runtime(block: (Connection) -> Unit) =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            block(c)
        }

    /** The SQLSTATE of the refusal of [sql] under [tenant] (null: no binding), or null when it was accepted. */
    private fun refusal(
        sql: String,
        tenant: UUID?,
    ): String? = refusalOf(sql, tenant)?.sqlState

    private fun refusalOf(
        sql: String,
        tenant: UUID?,
    ): SQLException? {
        var state: SQLException? = null
        runtime { c ->
            if (tenant != null) SignedBindings.bind(c, tenant)
            state =
                try {
                    c.createStatement().use { it.execute(sql) }
                    null
                } catch (e: SQLException) {
                    e
                }
            c.rollback()
        }
        return state
    }

    @Test
    fun `INV-AC-30677 a platform pack is read by every customer tenant and a second delivery changes nothing`(
        @TempDir dir: Path,
    ) = run(dir) {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        activationsOf(t1, "2026-06-30") shouldBe emptyList()
        deliver(true, staged("1"))
        deliver(false, activated("1"))
        val first = tables.map { count(it) }
        first shouldBe listOf(1L, 1L)
        deliver(true, staged("1"))
        deliver(false, activated("1"))
        tables.map { count(it) } shouldBe first
        for (t in listOf(t1, t2)) {
            val row = activationsOf(t, "2026-06-30").single()
            row.packIdentifier shouldBe "P-CAL"
            row.version shouldBe "1"
            row.margin?.value shouldBe 5
        }
        // the argument tenant of the read names nothing: the platform rows answer
        activationsOf(t1, "2026-06-30", named = UUID.randomUUID()).size shouldBe 1
        runtime { c ->
            for (t in tables) {
                c.createStatement().use { st ->
                    st.executeQuery("select count(*) from submission.$t").use {
                        it.next()
                        it.getInt(1) shouldBe 0
                    }
                }
                c.rollback()
            }
        }
    }

    @Test
    fun `INV-AC-30677 direct writes and function calls outside the platform binding are refused`(
        @TempDir dir: Path,
    ) = run(dir) {
        val t1 = UUID.randomUUID()
        deliverAll(this)
        val before = tables.map { count(it) }
        val statements =
            listOf(
                "insert into submission.calendar_pack_version (tenant_id, pack_identifier, pack_version) " +
                    "values ('$platform', 'X', '1')",
                "update submission.calendar_pack_version set margin_value = 1",
                "delete from submission.calendar_pack_version",
                "insert into submission.calendar_pack_activation (tenant_id, pack_identifier, pack_version, " +
                    "effective_from) values ('$platform', 'X', '1', date '2026-01-01')",
                "update submission.calendar_pack_activation set effective_from = date '2030-01-01'",
                "delete from submission.calendar_pack_activation",
            )
        for (binding in listOf(t1, platform)) {
            for (sql in statements) refusal(sql, binding) shouldBe "42501"
        }
        val calls =
            listOf(
                "select submission.store_calendar_pack_version('X', '1', 1, 'DAYS')",
                "select submission.record_calendar_pack_activation('X', '1', date '2026-01-01')",
            )
        for (binding in listOf(t1, null)) {
            for (sql in calls) {
                // the function's own platform-binding test answers, not merely the row level security of its insert
                val refused = refusalOf(sql, binding)
                refused?.sqlState shouldBe "42501"
                refused?.message?.contains("written under the platform binding only") shouldBe true
            }
        }
        tables.map { count(it) } shouldBe before
    }

    @Test
    fun `INV-AC-30677 no single column of either table is writable by the runtime login under the platform binding`(
        @TempDir dir: Path,
    ) = run(dir) {
        deliverAll(this)
        val columns =
            SubmissionDb.superuser().use { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "select table_name, column_name from information_schema.columns " +
                                "where table_schema = 'submission' and table_name in " +
                                "('calendar_pack_version', 'calendar_pack_activation') order by 1, 2",
                        ).use { rs ->
                            generateSequence { if (rs.next()) rs.getString(1) to rs.getString(2) else null }.toList()
                        }
                }
            }
        columns.map { it.first }.toSet() shouldBe tables.toSet()
        (columns.size >= 9) shouldBe true
        for ((table, column) in columns) {
            refusal("update submission.$table set $column = $column", platform) shouldBe "42501"
        }
    }

    private fun superuserRefusal(sql: String): String? =
        SubmissionDb.superuser().use { c ->
            try {
                c.createStatement().use { it.execute(sql) }
                null
            } catch (e: SQLException) {
                e.sqlState
            }
        }

    @Test
    fun `INV-AC-30677 a row of a customer tenant is refused by the check of every table`(
        @TempDir dir: Path,
    ) = run(dir) {
        val t1 = UUID.randomUUID()
        val inserts =
            listOf(
                "insert into submission.calendar_pack_version (tenant_id, pack_identifier, pack_version) " +
                    "values ('$t1', 'X', '1')",
                "insert into submission.calendar_pack_activation (tenant_id, pack_identifier, pack_version, " +
                    "effective_from) values ('$t1', 'X', '1', date '2026-01-01')",
            )
        for (sql in inserts) superuserRefusal(sql) shouldBe "23514"
        tables.map { count(it) } shouldBe listOf(0L, 0L)
    }

    @Test
    fun `INV-AC-30677 the reference tables of the bootstrap application yaml are exactly the two pack tables`() {
        val text =
            checkNotNull(javaClass.classLoader.getResourceAsStream("application.yaml")) { "application.yaml" }
                .use { String(it.readAllBytes(), Charsets.UTF_8) }
        val root = Yaml().load<Map<*, *>>(text)
        val inv = root["inv"] as Map<*, *>
        val tenancy = inv["tenancy"] as Map<*, *>
        val entries = (tenancy["reference-tables"] as List<*>).map { it.toString() }
        entries.toSet() shouldBe setOf("submission.calendar_pack_version", "submission.calendar_pack_activation")
        entries.size shouldBe 2
    }

    private companion object {
        const val STAGED = "com.dynokore.gst.platform.RulePackStaged.v1"
        const val ACTIVATED = "com.dynokore.gst.platform.RulePackActivated.v1"
    }
}
