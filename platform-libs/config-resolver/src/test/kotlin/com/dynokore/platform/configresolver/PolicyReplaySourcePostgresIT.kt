package com.dynokore.platform.configresolver

import com.dynokore.platform.configresolver.ConfigSchema.EventMode
import com.dynokore.platform.configresolver.WriteCatalogue.DESPATCH
import com.dynokore.platform.configresolver.WriteCatalogue.DUE_DATE
import com.dynokore.platform.configresolver.WriteCatalogue.EVERY_LEVEL
import com.dynokore.platform.configresolver.WriteCatalogue.PLATFORM_MAXIMUM
import com.dynokore.platform.configresolver.WriteHarness.Companion.CAUSATION
import com.dynokore.platform.configresolver.WriteHarness.Companion.CORRELATION
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.outboxandqueue.JdbcReplayResponder
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.OutboxSchema
import com.dynokore.platform.outboxandqueue.ReplayAnswer
import com.dynokore.platform.outboxandqueue.ReplayJson
import com.dynokore.platform.outboxandqueue.ReplayMode
import com.dynokore.platform.outboxandqueue.ReplayProtocol
import com.dynokore.platform.outboxandqueue.ReplayRequest
import com.dynokore.platform.outboxandqueue.ReplayRequestTopic
import com.dynokore.platform.outboxandqueue.ReplayScope
import com.dynokore.platform.outboxandqueue.ReplayTopic
import com.dynokore.platform.outboxandqueue.ReplayedState
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancyjooq.TenancyJooq
import com.dynokore.platform.tenancykernel.TenantId
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * INV-T-30361 (INV-REQ-1241 behaviour 7, INV-AC-30360): the replay state source of the stored policy settings and the
 * platform-bound function that lists the tenants holding one. Every call of the source, of the function and of the
 * responder runs on the runtime login `config_app` (`NOSUPERUSER NOBYPASSRLS`); the generator output is applied as the
 * migration login `config_owner`. PostgreSQL 16, 17 and 18.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PolicyReplaySourcePostgresIT {
    private val worlds = mutableMapOf<String, World>()

    @AfterAll
    fun stop() = worlds.values.forEach { it.h.close() }

    private fun world(image: String) = worlds.getOrPut(image) { World(image) }

    private val mapper = JsonMapper.builder().build()

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 the listed tenants are T1, T2 and the platform tenant, never T3, and T1 and T2 without a value`(
        image: String,
    ) {
        val w = world(image)
        assertEquals(setOf(w.t1, w.t2, TenantId.PLATFORM), w.source.tenants().toSet())
        assertEquals(3, w.source.tenants().size, "each tenant once")
        assertFalse(w.t3 in w.source.tenants())
        assertEquals(setOf(w.t1, w.t2), w.tenantsBeforeInstallation.toSet(), "no installation value yet")
        assertEquals(JdbcPolicyWriter.POLICY_CHANGED, w.source.eventType)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 without scope one state per stored row in seq order, and limit 1 pages concatenate`(
        image: String,
    ) {
        val w = world(image)
        val t1 = w.all(w.t1, null, 100)
        assertEquals(w.rowsOf(w.t1).size, t1.size, "one state per stored row, superseded versions included")
        assertEquals(7, t1.size)
        assertEquals(t1, w.all(w.t1, null, 1), "pages of limit 1")
        assertEquals(t1, w.all(w.t1, null, 1000), "a limit above the row count")
        assertEquals(1, w.all(w.t2, null, 1).size)
        val platform = w.all(TenantId.PLATFORM, null, 1)
        assertEquals(1, platform.size, "one per installation row")
        assertEquals(platform, w.all(TenantId.PLATFORM, null, 100))
        val skew = w.skewPair
        val order = w.rowsOf(w.t1).map { it.id }
        assertTrue(order.indexOf(skew.first) < order.indexOf(skew.second), "seq order of the skew pair")
        assertTrue(w.recordedAt(skew.first).isAfter(w.recordedAt(skew.second)), "recorded_at order differs from seq")
        assertEquals(t1.map { it.aggregateKey }, w.liveRows(w.t1).map { it.subject }, "the seq order, not recorded_at")
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 every state equals the live PolicyChanged row, with no document fields`(image: String) {
        val w = world(image)
        listOf(w.t1, w.t2, TenantId.PLATFORM).forEach { tenant ->
            val states = w.all(tenant, null, 1)
            val live = w.liveRows(tenant)
            assertEquals(live.size, states.size, "tenant $tenant")
            states.zip(live).forEach { (state, row) ->
                assertEquals(row.type, state.type)
                assertEquals(row.subject, state.aggregateKey)
                assertEquals(row.entity, state.entity.value)
                assertEquals(mapper.readTree(row.data), mapper.readTree(state.dataJson), "data as JSON values")
                assertNull(state.docSequence)
                assertNull(state.docUuid)
                assertNull(state.transactionDate)
                assertFalse(state.testMode)
            }
        }
        val data = w.all(w.t1, null, 100).map { mapper.readTree(it.dataJson) }
        assertTrue(data.any { it["source"].asString() == "PROFILE" }, "a PROFILE state")
        assertTrue(data.any { it.has("relaxationAcknowledgementReference") }, "a relaxation state")
        assertTrue(data.all { it.has("value") }, "the value member")
        val entities = w.all(w.t1, null, 100).map { it.entity.value }.toSet()
        assertEquals(setOf(EntityRef.TENANT_WIDE.value, "E1", "E2"), entities)
        assertEquals(
            EntityRef.PLATFORM.value,
            w
                .all(TenantId.PLATFORM, null, 100)
                .single()
                .entity.value,
        )
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 a TENANT, an ENTITY and a PERIOD scope return the rows of the scope only`(image: String) {
        val w = world(image)
        val rows = w.rowsOf(w.t1)
        val full = w.all(w.t1, null, 100)
        assertEquals(full, w.all(w.t1, ReplayScope.Tenant(w.t1), 1), "TENANT: every row")

        val entity = w.all(w.t1, ReplayScope.Entity(w.t1, EntityRef("E1")), 1)
        val expectedEntity = full.filterIndexed { i, _ -> rows[i].entity == "E1" }
        assertEquals(expectedEntity, entity)
        assertEquals(3, entity.size)
        assertTrue(w.all(w.t1, ReplayScope.Entity(w.t1, EntityRef("E9")), 5).isEmpty())
        val installationRows = w.all(TenantId.PLATFORM, ReplayScope.Entity(w.t1, EntityRef("E1")), 5)
        assertTrue(installationRows.isEmpty(), "no installation row")

        val from = rows.single { it.id == w.skewPair.second }.recordedAt
        val to = rows[4].recordedAt
        assertTrue(from.isBefore(to))
        val period = w.all(w.t1, ReplayScope.Period(from, to), 1)
        val expectedPeriod =
            full.filterIndexed { i, _ -> !rows[i].recordedAt.isBefore(from) && rows[i].recordedAt.isBefore(to) }
        assertEquals(expectedPeriod, period)
        assertTrue(rows.any { it.recordedAt == from } && rows.any { it.recordedAt == to })
        assertEquals(4, period.size, "from is included, to is excluded")
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 the function is refused with 42501 under a tenant and with none, runs on the platform`(
        image: String,
    ) {
        val w = world(image)
        val call = "select count(*) from svc.config_setting_tenants()"
        val tenant = w.h.refusal { w.h.raw(w.t1.toString(), "probe") { fetchValue(call) } }
        assertEquals("42501", tenant.sqlState, "a tenant binding")
        val unbound = w.h.refusal { w.h.appProbe.unbound { fetchValue(call) } }
        assertEquals("42501", unbound.sqlState, "no tenant bound")
        val platform = w.h.raw(TenantId.PLATFORM.toString(), "probe") { fetchValue(call) }
        assertEquals(2L, platform, "T1 and T2, platform binding")
        val login = w.h.appProbe.fetchRows("select rolsuper, rolbypassrls from pg_roles where rolname = current_user")
        assertEquals(listOf(mapOf<String, Any?>("rolsuper" to false, "rolbypassrls" to false)), login)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 the function is a fixed-search-path definer of the sys role, run by the runtime login`(
        image: String,
    ) {
        val w = world(image)
        val meta =
            w.h.ownerProbe
                .unbound {
                    fetchRows(
                        """
                        select p.prosecdef as definer, r.rolname as owner, p.proconfig[1] as config,
                            coalesce(array_length(p.proconfig, 1), 0) as configs,
                            has_function_privilege('public', p.oid, 'execute') as public_exec,
                            (select coalesce(array_agg(distinct g.grantee::regrole::text
                                order by g.grantee::regrole::text), '{}')
                                from aclexplode(p.proacl) g
                                where g.privilege_type = 'EXECUTE' and g.grantee <> p.proowner)::text as grantees
                        from pg_proc p join pg_roles r on r.oid = p.proowner
                        where p.proname = 'config_setting_tenants' and p.pronamespace = 'svc'::regnamespace
                        """.trimIndent(),
                    )
                }.single()
        assertEquals(true, meta["definer"])
        assertEquals("config_sys", meta["owner"])
        assertEquals(1, meta["configs"])
        assertEquals("search_path=pg_catalog, svc, pg_temp", meta["config"])
        assertEquals(false, meta["public_exec"])
        assertEquals("{config_app}", meta["grantees"])
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 the generator changes no grant and no policy of the schema`(image: String) {
        val w = world(image)
        assertTrue(w.aclBefore.isNotEmpty() && w.policiesBefore.isNotEmpty(), "the snapshots are not empty")
        assertEquals(w.aclBefore, w.aclAfter, "access lists of the schema, tables and columns")
        assertEquals(w.policiesBefore, w.policiesAfter, "pg_policies")
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 without the function the listing throws and returns no list`(image: String) {
        val w = world(image)
        assertNotNull(w.listingWithoutFunction, "the listing threw")
        assertNull(w.listedWithoutFunction, "no list was returned")
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:16", "postgres:17", "postgres:18"])
    fun `INV-AC-30360 the responder answers a full sync with one replayed event per state and a ReplayCompleted`(
        image: String,
    ) {
        val w = world(image)
        val answers = w.answerFullSync()
        val states = w.rowsOf(w.t1).size + w.rowsOf(w.t2).size + 1
        assertEquals(1, answers.size)
        assertEquals(states.toLong(), answers.single().eventsReplayed)
        assertEquals(World.REPLAY_TOPIC, answers.single().replayTopic)
        val replayed = w.replayRows("type = '${JdbcPolicyWriter.POLICY_CHANGED}'")
        assertEquals(states, replayed.size, "one replayed event per listed state")
        assertEquals(
            mapOf(w.t1 to 7, w.t2 to 1, TenantId.PLATFORM to 1),
            replayed.groupingBy { it.tenant }.eachCount(),
        )
        val marker = w.replayRows("type = '${ReplayProtocol.REPLAY_COMPLETED}'").single()
        val data = mapper.readTree(marker.data)
        assertEquals(mapper.readTree("[\"${JdbcPolicyWriter.POLICY_CHANGED}\"]"), data["sourcedEventTypes"])
        assertEquals(states.toLong(), data["eventsReplayed"].asLong())
    }

    /** One database with the fixture tenants, seeded in a fixed order so that each stage's state is recorded once. */
    private class World(
        image: String,
    ) {
        val h = WriteHarness(image, EventMode.OUTBOX)
        private val mapper = JsonMapper.builder().build()
        val t1 = TenantId(UUID.randomUUID())
        val t2 = TenantId(UUID.randomUUID())
        val t3 = TenantId(UUID.randomUUID())
        private val admin = RoleGrants.actor("admin", "tenant.admin")
        private val approver = RoleGrants.actor("ta", "tax.approver")
        private val operator = RoleGrants.actor("op", "deployment.operator")
        private val base = Instant.parse("2026-10-01T00:00:00Z")
        private val today = LocalDate.of(2026, 10, 1)

        val source =
            PolicyReplayStateSource(
                h.dsl,
                WriteHarness.SCHEMA,
                object : PlatformRead {
                    override fun <T> read(block: () -> T): T =
                        h.tenants.bindPlatform("svc:test/replay") { h.app.inTransaction { block() } }
                },
            )

        lateinit var skewPair: Pair<UUID, UUID>
        val tenantsBeforeInstallation: List<TenantId>
        var listingWithoutFunction: Throwable? = null
        var listedWithoutFunction: List<TenantId>? = null
        val aclBefore: Set<String>
        val aclAfter: Set<String>
        val policiesBefore: Set<String>
        val policiesAfter: Set<String>

        init {
            listingWithoutFunction =
                runCatching { listedWithoutFunction = source.tenants() }.exceptionOrNull()
            aclBefore = acl()
            policiesBefore = policies()
            h.ownerProbe.unbound { fetchRows(ConfigSchema.settingTenantsDdl("svc", "config_app", "config_sys")) }
            aclAfter = acl()
            policiesAfter = policies()
            seedTenants()
            tenantsBeforeInstallation = source.tenants()
            seedInstallation()
        }

        private fun acl(): Set<String> =
            h.ownerProbe.unbound {
                val schema =
                    fetchRows(
                        "select 'schema' as k, coalesce(g.grantee::regrole::text, '') || ':' || " +
                            "g.privilege_type as v " +
                            "from pg_namespace n, aclexplode(n.nspacl) g where n.nspname = 'svc'",
                    )
                val tables =
                    fetchRows(
                        "select 'rel:' || c.relname as k, g.grantee::regrole::text || ':' || g.privilege_type as v " +
                            "from pg_class c, aclexplode(c.relacl) g where c.relnamespace = 'svc'::regnamespace",
                    )
                val columns =
                    fetchRows(
                        "select 'col:' || c.relname || '.' || a.attname as k, " +
                            "g.grantee::regrole::text || ':' || g.privilege_type as v " +
                            "from pg_attribute a join pg_class c on c.oid = a.attrelid, aclexplode(a.attacl) g " +
                            "where c.relnamespace = 'svc'::regnamespace and a.attacl is not null",
                    )
                (schema + tables + columns).map { "${it["k"]}=${it["v"]}" }.toSet()
            }

        private fun policies(): Set<String> =
            h.ownerProbe.unbound {
                fetchRows(
                    "select tablename || '/' || policyname || '/' || cmd || '/' || roles::text || '/' || " +
                        "coalesce(qual, '') || '/' || coalesce(with_check, '') as p " +
                        "from pg_policies where schemaname = 'svc'",
                ).map { it["p"] as String }.toSet()
            }

        private fun writer(
            clock: Clock,
            platform: Boolean = false,
        ) = if (platform) {
            h.writer(form = DeploymentForm.PRIVATE, platform = true, clock = clock)
        } else {
            JdbcPolicyWriter(
                dsl = h.dsl,
                catalogue = WriteCatalogue.catalogue,
                form = DeploymentForm.SAAS,
                schema = WriteHarness.SCHEMA,
                audit = h.audit(),
                outbox = h.installationOutbox(h.app, clock),
                clock = clock,
                delegation = WriterPorts().delegation,
                backdating = null,
                constraints = null,
                permission = RoleGrants.permission,
            )
        }

        private fun at(minutes: Long): Clock = Clock.fixed(base.plusSeconds(minutes * 60), ZoneOffset.UTC)

        private fun cmd(
            key: VariationPointKey,
            scope: PolicyScope,
            level: ScopeLevel,
            option: String,
            actor: Actor,
            source: SettingSource = SettingSource.OVERRIDE,
            profile: Pair<String, String>? = null,
            relaxation: RelaxationId? = null,
        ) = SetPolicyCommand(
            key,
            scope,
            level,
            listOf(SelectedOption(option)),
            today,
            "because",
            actor,
            CORRELATION,
            CAUSATION,
            source,
            profile?.first,
            profile?.second,
            relaxation,
        )

        private fun put(
            tenant: TenantId,
            minutes: Long,
            command: SetPolicyCommand,
        ) = h.inTenant(tenant) { writer(at(minutes)).setPolicy(command) }

        private fun seedTenants() {
            val e1 = PolicyScope.entity(t1, "E1")
            val e2 = PolicyScope.entity(t1, "E2")
            val tenant = PolicyScope.tenant(t1)
            put(t1, 0, cmd(EVERY_LEVEL, tenant, ScopeLevel.TENANT, "A", admin))
            put(t1, 2, cmd(EVERY_LEVEL, tenant, ScopeLevel.TENANT, "B", admin)) // second version, same scope and date
            put(t1, 4, cmd(EVERY_LEVEL, e1, ScopeLevel.ENTITY, "A", admin))
            put(
                t1,
                6,
                cmd(DESPATCH, e1, ScopeLevel.ENTITY, "DAILY_WINDOW", approver, SettingSource.PROFILE, "PRF-1" to "3"),
            )
            putRelaxed(PolicyScope.entity(t1, "E1"))
            // The row stored later (greater seq) was written by a writer with an earlier clock.
            val first = put(t1, 30, cmd(EVERY_LEVEL, e2, ScopeLevel.ENTITY, "A", admin))
            val second = put(t1, 1, cmd(EVERY_LEVEL, e2, ScopeLevel.ENTITY, "B", admin))
            skewPair = first.version.id to second.version.id
            put(t2, 3, cmd(EVERY_LEVEL, PolicyScope.tenant(t2), ScopeLevel.TENANT, "A", admin))
        }

        /** A control relaxation acknowledged by one approver, then the value it backs, on [scope]. */
        private fun putRelaxed(scope: PolicyScope) {
            val move = listOf(SelectedOption("NEXT_WORKING_DAY"))
            val acknowledged =
                h.inTenant(t1) {
                    writer(at(7)).acknowledgeControlRelaxation(
                        AcknowledgeRelaxationCommand(
                            DUE_DATE,
                            scope,
                            ScopeLevel.ENTITY,
                            move,
                            today,
                            approver,
                            "tax.approver",
                            CORRELATION,
                            CAUSATION,
                            null,
                            "accepted risk",
                        ),
                    )
                }
            put(
                t1,
                8,
                cmd(
                    DUE_DATE,
                    scope,
                    ScopeLevel.ENTITY,
                    "NEXT_WORKING_DAY",
                    approver,
                    relaxation = acknowledged.relaxation,
                ),
            )
        }

        private fun seedInstallation() {
            val command =
                SetPolicyCommand(
                    PLATFORM_MAXIMUM,
                    PolicyScope.installation(),
                    ScopeLevel.INSTALLATION,
                    listOf(SelectedOption("SMALLER", "1048576")),
                    LocalDate.of(2026, 11, 1),
                    "platform maximum",
                    operator,
                    CORRELATION,
                    CAUSATION,
                    SettingSource.OVERRIDE,
                    null,
                    null,
                    null,
                )
            h.putInstallation(writer(at(0), platform = true), command)
        }

        /** Every state of [tenant] within [scope], page by page, each page in a transaction bound to the tenant. */
        fun all(
            tenant: TenantId,
            scope: ReplayScope?,
            limit: Int,
        ): List<ReplayedState> {
            val states = mutableListOf<ReplayedState>()
            var cursor: String? = null
            var pages = 0
            do {
                assertTrue(++pages <= MAX_PAGES, "the cursor does not advance: more than $MAX_PAGES pages")
                val page =
                    if (tenant.isPlatform) {
                        h.inPlatform("svc:test/replay") { source.page(scope, cursor, limit) }
                    } else {
                        h.inTenant(tenant, "svc:test/replay") { source.page(scope, cursor, limit) }
                    }
                assertTrue(page.items.size <= limit)
                states += page.items
                cursor = page.next
            } while (cursor != null)
            return states
        }

        class Row(
            val id: UUID,
            val entity: String?,
            val recordedAt: Instant,
        )

        /** The stored rows of [tenant] in seq order, read on the migration login under the tenant's binding. */
        fun rowsOf(tenant: TenantId): List<Row> =
            h.ownerProbe
                .inTenant(tenant) {
                    fetchRows(
                        "select id, entity_id, recorded_at from svc.config_setting " +
                            "where tenant_id = ?::uuid order by seq",
                        tenant.toString(),
                    )
                }.map {
                    Row(it["id"] as UUID, it["entity_id"] as String?, (it["recorded_at"] as OffsetDateTime).toInstant())
                }

        fun recordedAt(id: UUID): Instant = rowsOf(t1).single { it.id == id }.recordedAt

        class LiveRow(
            val type: String,
            val subject: String,
            val entity: String,
            val data: String,
        )

        /** The live `PolicyChanged` rows [tenant] has in the outbox, in seq order, taken before any replay. */
        fun liveRows(tenant: TenantId): List<LiveRow> =
            h.ownerProbe
                .inTenant(tenant) {
                    fetchRows(
                        "select type, subject, entity_ref, data::text as data from svc.outbox " +
                            "where tenant_id = ?::uuid and topic = ? order by seq",
                        tenant.toString(),
                        WriteHarness.POLICY_CHANGED_TOPIC,
                    )
                }.map {
                    LiveRow(
                        it["type"] as String,
                        it["subject"] as String,
                        it["entity_ref"] as String,
                        it["data"] as String,
                    )
                }

        class Replayed(
            val tenant: TenantId,
            val data: String,
        )

        fun replayRows(condition: String): List<Replayed> =
            (listOf(t1, t2, TenantId.PLATFORM)).flatMap { tenant ->
                h.ownerProbe
                    .inTenant(tenant) {
                        fetchRows(
                            "select data::text as data from svc.outbox where tenant_id = ?::uuid and topic = ? " +
                                "and $condition order by seq",
                            tenant.toString(),
                            REPLAY_TOPIC,
                        )
                    }.map { Replayed(tenant, it["data"] as String) }
            }

        private val catalogue =
            EventCatalogue(
                WriteHarness.CATALOGUE.entries(),
                listOf(
                    ReplayTopic(
                        REPLAY_TOPIC,
                        setOf(JdbcPolicyWriter.POLICY_CHANGED, ReplayProtocol.REPLAY_COMPLETED),
                        CatalogueEntry.EVERY_SERVICE,
                        CONSUMER,
                        contentTopic = false,
                    ),
                ),
                listOf(ReplayRequestTopic(REQUEST_TOPIC, CONSUMER, setOf(CatalogueEntry.EVERY_SERVICE))),
            )

        /** The responder of the service, given [source], answers one full-sync request addressed to every service. */
        fun answerFullSync(): List<ReplayAnswer> {
            val reader = requestReader()
            val dsl = TenancyJooq.dslContext(OutboxSchema.jooqTables(WriteHarness.SCHEMA), h.tenants, h.app)
            val scope = TenantScope(h.tenants, h.app, h.app, "svc:test/replay")
            val writer =
                JdbcOutboxWriter(
                    dsl,
                    WriteHarness.SCHEMA,
                    WriteHarness.SERVICE,
                    WriteHarness.INSTANCE,
                    catalogue,
                    WriteHarness.CLOCK,
                )
            return JdbcReplayResponder(
                WriteHarness.SERVICE,
                WriteHarness.SCHEMA,
                catalogue,
                reader,
                scope,
                dsl,
                writer,
                listOf(source),
                { },
            ).runOnce()
        }

        /** An event log holding one ReplayRequested of the consumer, a full sync addressed to every service. */
        private fun requestReader(): EventLogReader {
            val request = ReplayRequest(UUID.randomUUID(), CatalogueEntry.EVERY_SERVICE, ReplayMode.FULL_SYNC, null)
            val envelope =
                Envelope(
                    id = EventId(UUID.randomUUID().toString()),
                    source = "/gst/$CONSUMER",
                    type = ReplayProtocol.REPLAY_REQUESTED,
                    subject = "replay/${request.replayId}",
                    time = base,
                    tenant = TenantId.PLATFORM,
                    entity = EntityRef.PLATFORM,
                    docUuid = null,
                    transactionDate = null,
                    docSequence = null,
                    instanceId = "$CONSUMER-1",
                    correlation = CorrelationId("c-${request.replayId}"),
                    causation = CausationId("o-${request.replayId}"),
                    dataJson = ReplayJson().writeRequest(request),
                )
            val record = LogRecord(1, EnvelopeJson().write(envelope))
            val reader =
                object : EventLogReader {
                    override fun read(
                        topic: String,
                        afterOffset: Long,
                        limit: Int,
                    ): List<LogRecord> = if (topic == REQUEST_TOPIC && afterOffset < 1) listOf(record) else emptyList()
                }
            return reader
        }

        companion object {
            const val MAX_PAGES = 200
            const val CONSUMER = "reconciliation-svc"
            const val REQUEST_TOPIC = "gst.reconciliation.replay-requested.v1"
            const val REPLAY_TOPIC = "gst.platform.replay-reconciliation.v1"
        }
    }
}
