package com.dynokore.gst.tenancy.bootstrap

import com.dynokore.gst.tenancy.adapters.election.ConsumedElectionEvents
import com.dynokore.gst.tenancy.adapters.persistence.JooqCalendarPackSource
import com.dynokore.gst.tenancy.application.election.ScopePackStore
import com.dynokore.gst.tenancy.application.period.StagedCalendarPacks
import com.dynokore.gst.tenancy.contract.model.EntityResponse
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.InboxConsumer
import com.dynokore.platform.tenancykernel.BindingSignature
import com.dynokore.platform.tenancykernel.TenantId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.FileSystemResource
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val SCOPE_ID = "SCOPE-SG"
private const val CALENDAR_ID = "sg-calendar"
private const val CHECK_VIOLATION = "23514"
private const val INSUFFICIENT_PRIVILEGE = "42501"
private val PLATFORM_ROWS = TenantId.PLATFORM
private val ON = LocalDate.parse("2026-06-01")

private const val SCOPE_VERSION_TABLE = "tenancy.scope_pack_version"
private const val SCOPE_ACTIVATION_TABLE = "tenancy.scope_pack_activation"
private const val CALENDAR_VERSION_TABLE = "tenancy.calendar_pack_version"
private const val CALENDAR_ACTIVATION_TABLE = "tenancy.calendar_pack_activation"
private val PACK_TABLES =
    listOf(SCOPE_VERSION_TABLE, SCOPE_ACTIVATION_TABLE, CALENDAR_VERSION_TABLE, CALENDAR_ACTIVATION_TABLE)

/** One valid row per table for [tenant], as a statement text with the tenant as the first parameter. */
private val INSERTS =
    mapOf(
        SCOPE_VERSION_TABLE to
            "insert into $SCOPE_VERSION_TABLE (tenant_id, pack_identifier, pack_version, exchange_rate_sources, " +
            "recorded_at) values (?::uuid, 'X-1', '9.9', '[]', now())",
        SCOPE_ACTIVATION_TABLE to
            "insert into $SCOPE_ACTIVATION_TABLE (tenant_id, pack_identifier, pack_version, effective_from, " +
            "recorded_at) values (?::uuid, 'X-1', '9.9', date '2026-01-01', now())",
        CALENDAR_VERSION_TABLE to
            "insert into $CALENDAR_VERSION_TABLE (tenant_id, pack_identifier, pack_version, min_engine_version, " +
            "payload, recorded_at) values (?::uuid, 'X-1', '9.9', '1', '{}', now())",
        CALENDAR_ACTIVATION_TABLE to
            "insert into $CALENDAR_ACTIVATION_TABLE (tenant_id, pack_identifier, pack_version, effective_from, " +
            "recorded_at) values (?::uuid, 'X-1', '9.9', date '2026-01-01', now())",
    )

/** Every replica write function, called with valid arguments. */
private val FUNCTION_CALLS =
    listOf(
        "select tenancy.store_scope_pack_version('X-1', '9.9', '[]', now())",
        "select tenancy.record_scope_pack_activation('X-1', '9.9', date '2026-01-01', now())",
        "select tenancy.store_calendar_pack_version('X-1', '9.9', '1', '{}', now())",
        "select tenancy.record_calendar_pack_activation('X-1', '9.9', date '2026-01-01', now())",
    )

/**
 * The pack replica tables are REFERENCE tables (INV-T-30675; INV-REQ-854, INV-AC-30674): a pack delivered under the
 * platform tenant is read by every customer tenant and written by no direct statement. The events travel through the
 * production consumer beans over the real migrated database and the runtime login.
 */
@Suppress("LargeClass") // one case per probe of INV-AC-30674; the fixtures are shared
class PackReplicaPlatformRowsDbTest {
    private val json = EnvelopeJson()

    private class Scenario(
        val env: ProfileEnv,
        val log: TopicLog,
        val t1: TenantId,
        val t2: TenantId,
    )

    private fun run(block: (Scenario) -> Unit) {
        val log = TopicLog()
        BoundaryFixture
            .runner()
            .withBean(com.dynokore.platform.outboxandqueue.EventLogReader::class.java, { log })
            .run { context ->
                context.startupFailure?.let { throw it }
                clearPackReplicas()
                val env = ProfileEnv(context)
                val t1 = env.withTenant { it }
                val t2 = env.withTenant { it }
                block(Scenario(env, log, t1, t2))
            }
    }

    // ---- events ------------------------------------------------------------------------------------------------

    private fun platformEnvelope(
        type: String,
        subject: String,
        data: String,
    ) = Envelope(
        EventId(UUID.randomUUID().toString()),
        "/gst/rules-svc",
        type,
        subject,
        Instant.now(),
        TenantId.PLATFORM,
        EntityRef.PLATFORM,
        null,
        null,
        null,
        "test-0",
        CorrelationId("corr-${UUID.randomUUID()}"),
        CausationId("cause-${UUID.randomUUID()}"),
        data,
    )

    private val calendarContents =
        """{"windows":{"QUARTERLY":[
          {"start":"2026-01-01","end":"2026-03-31","returnForm":"F5"},
          {"start":"2026-04-01","end":"2026-06-30","returnForm":"F5"},
          {"start":"2026-07-01","end":"2026-09-30","returnForm":"F5"},
          {"start":"2026-10-01","end":"2026-12-31","returnForm":"F5"}]},
         "finalReturnForm":"F8",
         "dueRules":{"F5":{"monthsAfterEnd":1,"endOfMonth":true,"daysAfterEnd":0},
                     "F8":{"monthsAfterEnd":3,"endOfMonth":true,"daysAfterEnd":0}},
         "safetyMargin":{"value":6,"unit":"HOURS"},
         "weekend":["SATURDAY","SUNDAY"],"holidays":[]}"""

    private fun staged(
        id: String,
        packType: String,
        contents: String,
    ) = "{\"packIdentifier\":\"$id\",\"packType\":\"$packType\",\"version\":\"2026.1\"," +
        "\"effectiveFrom\":\"2026-01-01\",\"minEngineVersion\":\"1.0.0\"," +
        "\"artefact\":{\"manifest\":{},\"checksums\":{},\"signature\":\"s\",\"contents\":$contents}}"

    private fun activated(id: String) =
        "{\"packIdentifier\":\"$id\",\"version\":\"2026.1\",\"effectiveFrom\":\"2026-01-01\"}"

    /** One RulePackStaged and one RulePackActivated per pack type under the platform tenant; every consumer polls. */
    private fun deliver(s: Scenario) {
        val staged = ConsumedElectionEvents.RULE_PACK_STAGED
        val activated = ConsumedElectionEvents.RULE_PACK_ACTIVATED
        val scope = "{\"exchangeRateSources\":[{\"sourceId\":\"MAS\",\"bases\":[\"DAILY\"]}]}"
        s.log.add(
            ConsumedElectionEvents.RULE_PACK_STAGED_TOPIC,
            json.write(platformEnvelope(staged, SCOPE_ID, staged(SCOPE_ID, "SCOPE", scope))),
        )
        s.log.add(
            ConsumedElectionEvents.RULE_PACK_STAGED_TOPIC,
            json.write(platformEnvelope(staged, CALENDAR_ID, staged(CALENDAR_ID, "calendar", calendarContents))),
        )
        listOf(SCOPE_ID, CALENDAR_ID).forEach {
            s.log.add(
                ConsumedElectionEvents.RULE_PACK_ACTIVATED_TOPIC,
                json.write(platformEnvelope(activated, it, activated(it))),
            )
        }
        CONSUMERS.forEach {
            s.env.context
                .getBean(it, InboxConsumer::class.java)
                .pollOnce()
        }
    }

    // ---- the production reads ----------------------------------------------------------------------------------

    private data class Reads(
        val scopeSources: List<String>?,
        val calendarVersion: String?,
        val stagedCalendar: Boolean,
    )

    private fun read(
        s: Scenario,
        tenant: TenantId,
    ): Reads =
        s.env.inTenant(tenant) {
            s.env.inTx {
                val ctx = s.env.context
                Reads(
                    ctx.getBean(ScopePackStore::class.java).approvedOn(ON)?.map { "${it.sourceId}:${it.bases}" },
                    ctx
                        .getBean(JooqCalendarPackSource::class.java)
                        .inForce(ON)
                        ?.version,
                    ctx.getBean(StagedCalendarPacks::class.java).find(CALENDAR_ID, "2026.1") != null,
                )
            }
        }

    private val empty = Reads(null, null, false)
    private val delivered = Reads(listOf("MAS:[DAILY]"), "2026.1", true)

    // ---- database access ---------------------------------------------------------------------------------------

    private fun snapshot(): Map<String, List<String>> =
        BoundaryFixture.asSuperuser { c ->
            PACK_TABLES.associateWith { table ->
                c.prepareStatement("select t::text from $table t order by 1").use { st ->
                    st.executeQuery().use { rs -> strings(rs) }
                }
            }
        }

    private fun bind(
        c: Connection,
        tenant: TenantId,
    ) {
        val actor = "svc:tenancy-svc"
        val expiry = BindingSignature.expiryFor(Instant.now(), Duration.ofSeconds(60))
        val sig = BindingSignature.sign(TestSecrets.BINDING_KEY.toByteArray(Charsets.UTF_8), tenant, actor, expiry)
        val sql =
            "select set_config('app.tenant_id', ?, true), set_config('app.actor', ?, true), " +
                "set_config('app.binding_sig', ?, true)"
        c.prepareStatement(sql).use {
            it.setString(1, tenant.value.toString())
            it.setString(2, actor)
            it.setString(3, sig)
            it.execute()
        }
    }

    /** The refusal of the runtime login's statement under [tenant] (null: unbound); null if it was accepted. */
    private fun refusalOf(
        tenant: TenantId?,
        sql: String,
        parameter: String? = null,
    ): SQLException? =
        BoundaryFixture.asRuntime { c ->
            c.autoCommit = false
            if (tenant != null) bind(c, tenant)
            val savepoint = c.setSavepoint()
            try {
                c.prepareStatement(sql).use {
                    if (parameter != null) it.setString(1, parameter)
                    it.execute()
                }
                c.rollback(savepoint)
                null
            } catch (e: SQLException) {
                c.rollback(savepoint)
                e
            }
        }

    /** The SQLSTATE of [refusalOf]. */
    private fun refusal(
        tenant: TenantId?,
        sql: String,
        parameter: String? = null,
    ): String? = refusalOf(tenant, sql, parameter)?.sqlState

    private fun columns(table: String): List<String> =
        BoundaryFixture.asSuperuser { c ->
            c
                .prepareStatement(
                    "select column_name from information_schema.columns where table_schema = 'tenancy' " +
                        "and table_name = ? order by ordinal_position",
                ).use { st ->
                    st.setString(1, table.substringAfter('.'))
                    st.executeQuery().use { rs -> strings(rs) }
                }
        }

    // ---- the cases of INV-AC-30674 -----------------------------------------------------------------------------

    @Test
    fun `INV-AC-30674 before any event the production read under a customer tenant returns no pack`() {
        run { s -> assertThat(read(s, s.t1)).isEqualTo(empty) }
    }

    @Test
    fun `INV-AC-30674 a platform pack is read by every customer tenant and a second delivery changes nothing`() {
        run { s ->
            assertThat(read(s, s.t1)).isEqualTo(empty)
            deliver(s)
            assertThat(read(s, s.t1)).isEqualTo(delivered)
            assertThat(read(s, s.t2)).isEqualTo(delivered)
            val once = snapshot()
            assertThat(once.getValue(SCOPE_VERSION_TABLE)).hasSize(1)
            assertThat(once.getValue(CALENDAR_VERSION_TABLE)).hasSize(1)
            // every row is a platform row
            BoundaryFixture.asSuperuser { c ->
                PACK_TABLES.forEach { table ->
                    c.prepareStatement("select count(*) from $table where tenant_id <> ?::uuid").use {
                        it.setString(1, PLATFORM_ROWS.value.toString())
                        it.executeQuery().use { rs ->
                            rs.next()
                            assertThat(rs.getLong(1)).describedAs(table).isZero()
                        }
                    }
                }
            }
            deliver(s)
            assertThat(snapshot()).isEqualTo(once)
            assertThat(read(s, s.t1)).isEqualTo(delivered)
            assertThat(read(s, s.t2)).isEqualTo(delivered)
        }
    }

    @Test
    fun `INV-AC-30674 with no binding every pack table shows no row`() {
        run { s ->
            deliver(s)
            BoundaryFixture.asRuntime { c ->
                PACK_TABLES.forEach { table ->
                    c.prepareStatement("select count(*) from $table").use { st ->
                        st.executeQuery().use { rs ->
                            rs.next()
                            assertThat(rs.getLong(1)).describedAs(table).isZero()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `INV-AC-30674 every direct insert, update, delete and truncate of the runtime login is refused`() {
        run { s ->
            deliver(s)
            val before = snapshot()
            listOf(s.t1, PLATFORM_ROWS).forEach { tenant ->
                PACK_TABLES.forEach { table ->
                    val label = "$table under ${if (tenant == PLATFORM_ROWS) "platform" else "T1"}"
                    assertThat(refusal(tenant, INSERTS.getValue(table), tenant.value.toString()))
                        .describedAs("insert $label")
                        .isEqualTo(INSUFFICIENT_PRIVILEGE)
                    assertThat(refusal(tenant, "update $table set pack_version = pack_version"))
                        .describedAs("update $label")
                        .isEqualTo(INSUFFICIENT_PRIVILEGE)
                    assertThat(refusal(tenant, "delete from $table"))
                        .describedAs("delete $label")
                        .isEqualTo(INSUFFICIENT_PRIVILEGE)
                    assertThat(refusal(tenant, "truncate $table"))
                        .describedAs("truncate $label")
                        .isEqualTo(INSUFFICIENT_PRIVILEGE)
                }
            }
            assertThat(snapshot()).isEqualTo(before)
        }
    }

    @Test
    fun `INV-AC-30674 no column of any pack table is writable by the runtime login under the platform binding`() {
        run { s ->
            deliver(s)
            val before = snapshot()
            PACK_TABLES.forEach { table ->
                val columns = columns(table)
                assertThat(columns)
                    .describedAs("columns of $table")
                    .contains("tenant_id", "pack_identifier", "pack_version")
                columns.forEach { column ->
                    assertThat(refusal(PLATFORM_ROWS, "update $table set \"$column\" = \"$column\""))
                        .describedAs("update of $table.$column")
                        .isEqualTo(INSUFFICIENT_PRIVILEGE)
                }
            }
            assertThat(snapshot()).isEqualTo(before)
        }
    }

    @Test
    fun `INV-AC-30674 every replica write function refuses a customer tenant binding and no binding`() {
        run { s ->
            deliver(s)
            val before = snapshot()
            FUNCTION_CALLS.forEach { call ->
                // the function's own platform-binding test refuses (not the row-level security under it)
                listOf(s.t1 to "under T1", null to "with no tenant bound").forEach { (tenant, label) ->
                    val refused = refusalOf(tenant, call)
                    assertThat(refused?.sqlState).describedAs("$call $label").isEqualTo(INSUFFICIENT_PRIVILEGE)
                    assertThat(refused?.message).describedAs("$call $label").contains("platform binding only")
                }
            }
            assertThat(snapshot()).isEqualTo(before)
            // the same calls are accepted under the platform binding (the production path of the consumers)
            FUNCTION_CALLS.forEach { call ->
                assertThat(refusal(PLATFORM_ROWS, call)).describedAs("$call under platform").isNull()
            }
        }
    }

    @Test
    fun `INV-AC-30674 a superuser insert of a row of a customer tenant is refused by the check constraint`() {
        run { s ->
            PACK_TABLES.forEach { table ->
                val state =
                    BoundaryFixture.asSuperuser { c ->
                        try {
                            c.prepareStatement(INSERTS.getValue(table)).use {
                                it.setString(1, s.t1.value.toString())
                                it.execute()
                            }
                            null
                        } catch (e: SQLException) {
                            e.sqlState
                        }
                    }
                assertThat(state).describedAs(table).isEqualTo(CHECK_VIOLATION)
            }
            assertThat(snapshot().values.flatten()).isEmpty()
        }
    }

    @Test
    fun `INV-AC-30674 the bootstrap application yaml names exactly the four pack tables as reference tables`() {
        val factory = YamlPropertiesFactoryBean()
        factory.setResources(FileSystemResource(Path.of("src", "main", "resources", "application.yaml")))
        val properties = checkNotNull(factory.getObject())
        val names =
            properties
                .stringPropertyNames()
                .filter { it.startsWith("inv.tenancy.reference-tables[") }
                .map { properties.getProperty(it) }
        assertThat(names).doesNotHaveDuplicates()
        assertThat(names.toSet())
            .isEqualTo(
                setOf(
                    "tenancy.scope_pack_version",
                    "tenancy.scope_pack_activation",
                    "tenancy.calendar_pack_version",
                    "tenancy.calendar_pack_activation",
                ),
            )
    }

    // ---- the fan-out of the pack-activation consumers (INV-T-30675 item 4) --------------------------------------

    private val pinnedContents =
        calendarContents.replace("\"safetyMargin\"", "\"pinnedRule\":\"NEXT_WORKING_DAY\",\"safetyMargin\"")

    private fun stagedCalendar(
        version: String,
        contents: String,
    ) = "{\"packIdentifier\":\"$CALENDAR_ID\",\"packType\":\"calendar\",\"version\":\"$version\"," +
        "\"effectiveFrom\":\"2026-01-01\",\"minEngineVersion\":\"1.0.0\"," +
        "\"artefact\":{\"manifest\":{},\"checksums\":{},\"signature\":\"s\",\"contents\":$contents}}"

    private fun activatedCalendar(
        version: String,
        from: String,
    ) = "{\"packIdentifier\":\"$CALENDAR_ID\",\"version\":\"$version\",\"effectiveFrom\":\"$from\"}"

    private fun Scenario.publish(
        type: String,
        topic: String,
        data: String,
    ) = log.add(topic, json.write(platformEnvelope(type, CALENDAR_ID, data)))

    private fun Scenario.publishStaged(data: String) =
        publish(ConsumedElectionEvents.RULE_PACK_STAGED, ConsumedElectionEvents.RULE_PACK_STAGED_TOPIC, data)

    private fun Scenario.publishActivation(data: String) =
        publish(ConsumedElectionEvents.RULE_PACK_ACTIVATED, ConsumedElectionEvents.RULE_PACK_ACTIVATED_TOPIC, data)

    private fun Scenario.pollCalendarConsumers() =
        listOf("calendarPackStagedConsumer", "calendarPackActivatedConsumer").forEach {
            env.context.getBean(it, InboxConsumer::class.java).pollOnce()
        }

    /** The due date of the Q3 period of the entity, read by the superuser (no binding involved). */
    private fun q3Due(entity: EntityResponse): String =
        BoundaryFixture.asSuperuser { c ->
            c
                .prepareStatement(
                    "select p.due_date::text from tenancy.period_record p join tenancy.entity e " +
                        "on e.tenant_id = p.tenant_id and e.id = p.entity_id " +
                        "where e.ref = ? and p.period_start = date '2026-07-01' and p.record_state = 'IN_FORCE'",
                ).use { st ->
                    st.setString(1, entity.entityRef)
                    st.executeQuery().use { rs ->
                        check(rs.next()) { "no Q3 period for ${entity.entityRef}" }
                        rs.getString(1)
                    }
                }
        }

    /** Two customer tenants with one quarterly entity each, packs 2026.1 in force, 2026.2 (pins the rule) staged. */
    private fun twoTenants(block: (Scenario, EntityResponse, EntityResponse, CertificationEnv) -> Unit) {
        val log = TopicLog()
        BoundaryFixture
            .runner()
            .withPropertyValues("spring.profiles.active=prod")
            .withBean(com.dynokore.platform.outboxandqueue.EventLogReader::class.java, { log })
            .run { context ->
                context.startupFailure?.let { throw it }
                clearPackReplicas()
                clearPeriodRecords()
                val env = ProfileEnv(context)
                val certification = CertificationEnv(env, log)
                val period = PeriodEnv(env)
                env.withEntity { t1, e1 ->
                    env.withEntity { t2, e2 ->
                        val s = Scenario(env, log, t1, t2)
                        s.publishStaged(stagedCalendar("2026.1", calendarContents))
                        s.publishActivation(activatedCalendar("2026.1", "2026-01-01"))
                        s.publishStaged(stagedCalendar("2026.2", pinnedContents))
                        s.pollCalendarConsumers()
                        listOf(t1 to e1, t2 to e2).forEach { (tenant, entity) ->
                            env.inTenant(tenant) {
                                period.register(entity, "2026-01-01")
                                period.change(entity, Freq.QUARTERLY, "2026-01-01")
                            }
                        }
                        block(s, e1, e2, certification)
                    }
                }
            }
    }

    @Test
    fun `INV-AC-30674 one platform RulePackActivated moves two tenants due dates and marks both stale`() {
        twoTenants { s, e1, e2, certification ->
            s.env.inTenant(s.t1) { certification.passed(e1) }
            s.env.inTenant(s.t2) { certification.passed(e2) }
            assertThat(listOf(q3Due(e1), q3Due(e2))).containsExactly("2026-10-31", "2026-10-31")
            assertThat(listOf(certification.state(e1), certification.state(e2))).containsOnly("CURRENT" to null)
            val activation = activatedCalendar("2026.2", "2026-10-01")
            s.publishActivation(activation)
            s.pollCalendarConsumers()
            certification.poll("certificationRulePackActivatedConsumer")
            // Saturday 31 Oct 2026 moves to the next working day under the activated pack
            assertThat(listOf(q3Due(e1), q3Due(e2))).containsExactly("2026-11-02", "2026-11-02")
            assertThat(certification.state(e1)).isEqualTo("STALE" to "NEW_PACK")
            assertThat(certification.state(e2)).isEqualTo("STALE" to "NEW_PACK")
        }
    }

    @Test
    fun `INV-AC-30674 during the fan-out a tenant sees only its own periods`() {
        twoTenants { s, e1, e2, _ ->
            val context = s.env.context
            val tenants = context.getBean(com.dynokore.platform.tenancykernel.TenantContext::class.java)
            val periods = context.getBean(com.dynokore.gst.tenancy.application.period.PeriodRecordStore::class.java)
            val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<TenantId, List<String>>>()
            val spy =
                object : com.dynokore.gst.tenancy.application.period.PeriodRecordStore by periods {
                    override fun entityRefsWithRecords(): List<String> =
                        periods.entityRefsWithRecords().also { seen += tenants.current() to it }
                }
            val delegate =
                com.dynokore.gst.tenancy.application.period.PackActivationRecompute(
                    context.getBean(com.dynokore.gst.tenancy.application.period.CalendarPackReplica::class.java),
                    spy,
                    context.getBean(com.dynokore.gst.tenancy.application.period.DueDateRecomputation::class.java),
                    context.getBean(StagedCalendarPacks::class.java),
                    context.getBean(com.dynokore.gst.tenancy.application.period.CalendarPackSource::class.java),
                )
            val fanOut =
                com.dynokore.gst.tenancy.adapters.calendar.PerTenantPackRecompute(
                    delegate,
                    context.getBean(org.jooq.DSLContext::class.java),
                    tenants,
                    tenants as com.dynokore.platform.tenancykernel.PlatformTenantBinding,
                    context.getBean(com.dynokore.platform.tenancykernel.TransactionRunner::class.java),
                    "svc:tenancy-svc/test",
                )
            s.publishActivation(activatedCalendar("2026.2", "2026-10-01"))
            s.pollCalendarConsumers()
            seen.clear()
            fanOut.onActivated(CALENDAR_ID, "2026.2", LocalDate.parse("2026-10-01"))
            val byTenant = seen.groupBy({ it.first }, { it.second })
            assertThat(byTenant[s.t1]).describedAs("tenant 1 unit of work").containsExactly(listOf(e1.entityRef))
            assertThat(byTenant[s.t2]).describedAs("tenant 2 unit of work").containsExactly(listOf(e2.entityRef))
            assertThat(byTenant[TenantId.PLATFORM]).describedAs("no read under the platform binding").isNull()
        }
    }

    private companion object {
        val CONSUMERS =
            listOf(
                "rulePackStagedConsumer",
                "rulePackActivatedConsumer",
                "calendarPackStagedConsumer",
                "calendarPackActivatedConsumer",
            )
    }

    // ---- the read order of the activated versions (INV-T-30675, INV-Q-31765) ------------------------------------

    /** One calendar version and its activation as platform rows, inserted by the superuser fixture. */
    private data class ActivationFixture(
        val identifier: String,
        val version: String,
        val recordedAt: String,
    )

    /** Inserts the fixtures in the given (physical) order, all with the same effective date; returns the version in force. */
    private fun inForceAfterInserting(vararg rows: ActivationFixture): String? {
        var resolved: String? = null
        run { s ->
            BoundaryFixture.asSuperuser { c ->
                rows.forEach { r ->
                    c
                        .prepareStatement(
                            "insert into $CALENDAR_VERSION_TABLE (tenant_id, pack_identifier, pack_version, " +
                                "min_engine_version, payload, recorded_at) values (?::uuid, ?, ?, '1.0.0', ?, now())",
                        ).use {
                            it.setString(1, PLATFORM_ROWS.value.toString())
                            it.setString(2, r.identifier)
                            it.setString(3, r.version)
                            it.setString(4, stagedCalendar(r.version, calendarContents))
                            it.execute()
                        }
                    c
                        .prepareStatement(
                            "insert into $CALENDAR_ACTIVATION_TABLE (tenant_id, pack_identifier, pack_version, " +
                                "effective_from, recorded_at) values (?::uuid, ?, ?, date '2026-01-01', ?::timestamptz)",
                        ).use {
                            it.setString(1, PLATFORM_ROWS.value.toString())
                            it.setString(2, r.identifier)
                            it.setString(3, r.version)
                            it.setString(4, r.recordedAt)
                            it.execute()
                        }
                }
            }
            resolved = read(s, s.t1).calendarVersion
        }
        return resolved
    }

    @Test
    fun `INV-AC-30674 order case 1 equal dates resolve the activation with the earlier recorded_at`() {
        // physical and key order are the wrong answer: the later recorded_at has the smaller label and is inserted first
        assertThat(
            inForceAfterInserting(
                ActivationFixture("cal-a", "2026.1", "2026-02-01T00:00:00Z"),
                ActivationFixture("cal-a", "2026.2", "2026-01-01T00:00:00Z"),
            ),
        ).isEqualTo("2026.2")
    }

    @Test
    fun `INV-AC-30674 order case 2 equal recorded_at resolves the smaller pack_identifier`() {
        // two different version labels: the same label under two identifiers fails closed in the registry
        assertThat(
            inForceAfterInserting(
                ActivationFixture("cal-b", "2026.2", "2026-01-01T00:00:00Z"),
                ActivationFixture("cal-a", "2026.1", "2026-01-01T00:00:00Z"),
            ),
        ).isEqualTo("2026.1")
    }

    @Test
    fun `INV-AC-30674 order case 3 equal recorded_at and identifier resolves the smaller pack_version`() {
        assertThat(
            inForceAfterInserting(
                ActivationFixture("cal-a", "2026.2", "2026-01-01T00:00:00Z"),
                ActivationFixture("cal-a", "2026.1", "2026-01-01T00:00:00Z"),
            ),
        ).isEqualTo("2026.1")
    }

    private fun strings(rs: java.sql.ResultSet): List<String> =
        generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
}
