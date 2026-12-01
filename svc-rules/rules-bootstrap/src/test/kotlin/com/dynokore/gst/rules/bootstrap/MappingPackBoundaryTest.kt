package com.dynokore.gst.rules.bootstrap

import com.dynokore.gst.rules.adapters.clients.AccessSvcClient
import com.dynokore.gst.rules.adapters.packs.EngineVersion
import com.dynokore.gst.rules.adapters.packs.RefusingPackActionAuthority
import com.dynokore.gst.rules.adapters.packs.ReplicaRateSourcePort
import com.dynokore.gst.rules.adapters.packs.ServiceKeyHolderCopyWriter
import com.dynokore.gst.rules.adapters.persistence.ArmedPackLookup
import com.dynokore.gst.rules.adapters.persistence.JooqMappingPackStore
import com.dynokore.gst.rules.adapters.persistence.JooqRateSourceAcceptanceStore
import com.dynokore.gst.rules.adapters.persistence.jooq.tables.references.RATE_SOURCE_ACCEPTANCE
import com.dynokore.gst.rules.application.AcceptanceWithdrawal
import com.dynokore.gst.rules.application.AcceptanceWithdrawalAudit
import com.dynokore.gst.rules.application.HolderCopyPort
import com.dynokore.gst.rules.application.HolderCopyRequest
import com.dynokore.gst.rules.application.HolderCopyResult
import com.dynokore.gst.rules.application.MappingPackAuthoring
import com.dynokore.gst.rules.application.PackActionAuthority
import com.dynokore.gst.rules.application.PackApprovalDecision
import com.dynokore.gst.rules.application.PackApprovalDecisionPort
import com.dynokore.gst.rules.application.PackEvent
import com.dynokore.gst.rules.application.PackEventEmitter
import com.dynokore.gst.rules.application.RateSourceAcceptance
import com.dynokore.gst.rules.application.RateSourcePort
import com.dynokore.gst.rules.application.WithdrawalOutcome
import com.dynokore.gst.rules.served.TENANT_A
import com.dynokore.gst.rules.served.USER_A_TOKEN
import com.dynokore.gst.rules.served.workloadToken
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.productruntime.PlatformEventCatalogue
import com.dynokore.platform.rulepackkernel.PackType
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.identity.WorkloadToken
import com.dynokore.platform.serviceruntime.identity.WorkloadTokenVerifier
import com.dynokore.platform.serviceruntime.identity.WorkloadVerification
import com.dynokore.platform.serviceruntime.replica.EntityProfileChanged
import com.dynokore.platform.serviceruntime.replica.ProfileEntry
import com.dynokore.platform.serviceruntime.replica.StructureNode
import com.dynokore.platform.serviceruntime.replica.StructureNodeKind
import com.dynokore.platform.serviceruntime.replica.StructureReplica
import com.dynokore.platform.tenancyjooq.TenancyProbe
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.info.BuildProperties
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val PLATFORM = "ffffffff-ffff-ffff-ffff-ffffffffffff"
private const val CONSOLE = "console-bff"
private const val ALT = "-alt"
private const val PACKS = "/internal/v1/rules/mapping-packs"
private const val RATE_SOURCES = "/internal/v1/rules/rate-sources"
private const val ENTITY = "E-1"
private const val WAIT_NANOS = 20_000_000_000L
private const val WAIT_SECONDS = 30L
private const val POLL_MILLIS = 50L
private const val ENGINE_VERSION = "2026.11.1"
private const val MAPPING_ACTIVATED = "com.dynokore.gst.rules.MappingPackActivated.v1"

private fun buildPropertiesOf(version: String) =
    BuildProperties(java.util.Properties().apply { setProperty("version", version) })

private const val USER_B_TOKEN = "Bearer token-user-b"
private const val TENANT_B_TOKEN = "Bearer token-tenant-b"
private const val SUPPLEMENTARY = "\uD83D\uDE00" // U+1F600: one code point, two UTF-16 units
private const val GENERATED = "com.dynokore.gst.rules.contract.model"
const val USER_A_UPPER_TOKEN = "Bearer token-user-a-upper"
private val TENANT_B = TenantId.of("0b000000-0000-0000-0000-00000000000b")

/** Counts and switches of the allowing fakes (probe only). */
object MappingPortProbe {
    val authorityCalls = AtomicInteger()
    val holderRequests = CopyOnWriteArrayList<HolderCopyRequest>()

    @Volatile var writeOutboxRow = false

    @Volatile var denyAuthority = false

    @Volatile var decisionUnavailable = false

    @Volatile var holderUnavailable = false

    @Volatile var rateUnavailable = false

    @Volatile var rateBlocking = false

    fun reset() {
        denyAuthority = false
        decisionUnavailable = false
        holderUnavailable = false
        rateUnavailable = false
        rateBlocking = false
        authorityCalls.set(0)
        holderRequests.clear()
        writeOutboxRow = false
    }
}

/** Two end users of tenant A and the workload tokens of the test: `user-a` authors, `user-b` approves. */
@TestConfiguration(proxyBeanMethods = false)
class MappingDoubles {
    @Bean
    fun mappingEndUserPrincipalResolver(): EndUserPrincipalResolver =
        EndUserPrincipalResolver { authorization ->
            when (authorization) {
                USER_A_TOKEN -> EndUserPrincipal("user-a", TENANT_A, emptySet())
                USER_B_TOKEN -> EndUserPrincipal("user-b", TENANT_A, emptySet())
                USER_A_UPPER_TOKEN -> EndUserPrincipal("USER-A", TENANT_A, emptySet())
                TENANT_B_TOKEN -> EndUserPrincipal("user-a", TENANT_B, emptySet())
                else -> null
            }
        }

    @Bean
    fun mappingWorkloadTokenVerifier(): WorkloadTokenVerifier =
        WorkloadTokenVerifier { token: WorkloadToken? ->
            val value = token?.value
            if (value != null && value.startsWith("wl-")) {
                WorkloadVerification.Verified("subject-of-" + value.removePrefix("wl-"))
            } else {
                WorkloadVerification.Refused("no test token")
            }
        }
}

/** The allowing fakes that replace the four refusing defaults by bean name; registered before the service. */
@TestConfiguration(proxyBeanMethods = false)
class MappingAllowingPortsWithoutBuild {
    @Bean
    fun packActionAuthority(emitter: PackEventEmitter): PackActionAuthority =
        PackActionAuthority { _, _, _ ->
            MappingPortProbe.authorityCalls.incrementAndGet()
            if (MappingPortProbe.writeOutboxRow) {
                emitter.emit(
                    listOf(PackEvent.RulePackActivated("p", "v", LocalDate.of(2026, 1, 1))),
                    EventContext(
                        TENANT_A,
                        EntityRef("entity-1"),
                        null,
                        null,
                        "agg",
                        null,
                        CorrelationId("corr"),
                        CausationId("corr"),
                    ),
                )
            }
            !MappingPortProbe.denyAuthority
        }

    @Bean
    fun packApprovalDecisionPort(): PackApprovalDecisionPort =
        PackApprovalDecisionPort { request ->
            if (MappingPortProbe.decisionUnavailable) {
                PackApprovalDecision.Unavailable
            } else if (request.authorRef == request.approverRef) {
                PackApprovalDecision.Deny("SOLE")
            } else {
                PackApprovalDecision.Allow(false, null, "OPTION-1", emptySet())
            }
        }

    @Bean
    fun rateSourcePort(): RateSourcePort =
        RateSourcePort { _, _ ->
            when {
                MappingPortProbe.rateUnavailable -> null
                MappingPortProbe.rateBlocking -> listOf("RS-1")
                else -> emptyList()
            }
        }

    @Bean
    fun holderCopyPort(): HolderCopyPort =
        HolderCopyPort { request ->
            MappingPortProbe.holderRequests.add(request)
            if (MappingPortProbe.holderUnavailable) HolderCopyResult.Unavailable else HolderCopyResult.Written
        }
}

/** The allowing fakes and a build version, for the contexts that do not vary the version. */
@TestConfiguration(proxyBeanMethods = false)
@Import(MappingAllowingPortsWithoutBuild::class)
class MappingAllowingPorts {
    /** The build version of the test context (the `BuildProperties` that `buildInfo()` would generate). */
    @Bean
    fun buildProperties(): BuildProperties = buildPropertiesOf(ENGINE_VERSION)
}

/** What the two test classes share: the HTTP calls, the table snapshot and the fixtures of the probe login. */
open class MappingPackSupport(
    private val port: Int,
) {
    protected val mapper = JsonMapper()
    private val client = HttpClient.newHttpClient()
    private val probe: TenancyProbe =
        TenancyProbe.connect(PostgresRules.pg.jdbcUrl, "rules_runtime", "rules_runtime_pw")

    protected fun call(
        method: String,
        path: String,
        body: String? = null,
        user: String? = USER_A_TOKEN,
        workload: String? = workloadToken(CONSOLE),
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
        builder.header("Content-Type", "application/json")
        if (method == "POST") builder.header("Idempotency-Key", UUID.randomUUID().toString())
        val publisher = body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        builder.method(method, publisher)
        workload?.let { builder.header("X-Workload-Token", it) }
        user?.let { builder.header("Authorization", it) }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    protected fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

    protected fun ok(
        response: HttpResponse<String>,
        status: Int = 200,
    ): JsonNode {
        withClue(response.body()) { response.statusCode() shouldBe status }
        return json(response)
    }

    private inline fun withClue(
        clue: String,
        block: () -> Unit,
    ) = io.kotest.assertions.withClue(clue, block)

    protected fun draft(
        label: String,
        user: String = USER_A_TOKEN,
    ): String {
        val body = """{"label":"$label","entityRef":"$ENTITY"}"""
        return ok(call("POST", PACKS, body, user), 201).get("packId").asString()
    }

    protected fun mapCode(
        packId: String,
        code: String = "STD",
        iras: String = "SR",
        sourceClass: String = "PRIMARY",
    ) = call(
        "POST",
        "$PACKS/$packId/entries",
        """{"internalTaxCode":"$code","irasCode":"$iras","sourceClass":"$sourceClass","entityRef":"$ENTITY"}""",
    )

    /** An APPROVED pack whose activation is refused 503 SRT-013 because the build version is unusable. */
    fun refusedActivation() {
        MappingPortProbe.reset()
        val version = "ev-${UUID.randomUUID().toString().take(6)}"
        val packId = seedPack(version, "APPROVED")
        val before = snapshot()
        val answer = activate(packId, "2026-01-01")
        io.kotest.assertions.withClue(answer.body()) {
            answer.statusCode() shouldBe 503
            json(answer).get("code").asString() shouldBe "SRT-013"
        }
        snapshot() shouldBe before
    }

    protected fun submit(packId: String) = call("POST", "$PACKS/$packId/submissions?entityRef=$ENTITY")

    protected fun approve(
        packId: String,
        user: String = USER_B_TOKEN,
    ) = call("POST", "$PACKS/$packId/approval?entityRef=$ENTITY", user = user)

    protected fun activate(
        packId: String,
        from: String,
        user: String = USER_B_TOKEN,
    ) = call("POST", "$PACKS/$packId/activation", """{"effectiveFrom":"$from","entityRef":"$ENTITY"}""", user)

    /** Draft, map one PRIMARY entry, dry run (fixture), submit, approve by another user, activate. */
    protected fun fullFlow(
        label: String,
        from: String,
    ): String {
        val packId = draft(label)
        ok(mapCode(packId), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        ok(approve(packId))
        ok(activate(packId, from))
        return packId
    }

    // ---- fixtures of the probe login (rules_runtime on the same database) ----

    protected fun value(
        tenant: TenantId,
        sql: String,
        vararg binds: Any?,
    ): Any? = probe.inTenant(tenant) { fetchValue(sql, *binds) }

    /**
     * Inserts a row in a transaction that stays open, starts [request] on another thread, waits until a statement of
     * the service is blocked on a lock, then commits and returns the answer of [request].
     */
    protected fun <T> holdRowUntilInsertWaits(
        tenant: TenantId,
        insert: String,
        vararg binds: Any?,
        request: () -> T,
    ): T =
        probe
            .inTenant(tenant) {
                fetchValue(insert, *binds)
                val answer =
                    java.util.concurrent.CompletableFuture
                        .supplyAsync(request)
                val deadline = System.nanoTime() + WAIT_NANOS

                fun waiting() =
                    (fetchValue("select count(*) from pg_stat_activity where wait_event_type = 'Lock'") as Number)
                        .toInt() > 0
                while (System.nanoTime() < deadline && !waiting()) Thread.sleep(POLL_MILLIS)
                check(waiting()) { "the insert of the call never waited on the competing row" }
                answer
            }.get(WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)

    protected fun rows(
        tenant: TenantId,
        sql: String,
    ): List<Map<String, Any?>> = probe.inTenant(tenant) { fetchRows(sql) }

    /** A dry-run delta row the fixture inserts, because `dryRun` is INV-T-4974. */
    protected fun deltaRow(
        tenant: TenantId,
        version: String,
        state: String,
    ): String =
        value(
            tenant,
            "insert into rules.dry_run_delta (id, tenant_id, pack_type, pack_version, state, started_by, " +
                "completed_at, " +
                "changed_count, unavailable_reason) values (?::uuid, ?::uuid, 'MAPPING', ?, ?, 'user-a', " +
                "case when ? = 'COMPLETE' then clock_timestamp() end, " +
                "case when ? = 'COMPLETE' then 3 end, " +
                "case when ? = 'SAMPLE_UNAVAILABLE' then 'sample incomplete' end) returning id",
            UUID.randomUUID().toString(),
            tenant.toString(),
            version,
            state,
            state,
            state,
            state,
        ).toString()

    /** A pack of tenant A as a draft, SUBMITTED or APPROVED, with one PRIMARY entry; returns its pack id. */
    protected fun seedPack(
        version: String,
        status: String = "DRAFT",
        tenant: TenantId = TENANT_A,
    ): String {
        val packId = "MAP-$version"
        value(
            tenant,
            "insert into rules.pack_registry (id, tenant_id, pack_id, pack_type, pack_version, layer, status, " +
                "min_engine_version, registered_by, label, entity_ref) values (?::uuid, ?::uuid, ?, 'MAPPING', ?, " +
                "'TENANT_MAPPING', 'DRAFT', '1.0.0', 'tenancy-probe', ?, '$ENTITY') returning id",
            UUID.randomUUID().toString(),
            tenant.toString(),
            packId,
            version,
            version,
        )
        value(
            tenant,
            "insert into rules.pack_entry_source (id, tenant_id, pack_type, pack_version, entry_id, source_class, " +
                "internal_tax_code, iras_code) values (?::uuid, ?::uuid, 'MAPPING', ?, 'STD', 'PRIMARY', " +
                "'STD', 'SR') " +
                "returning id",
            UUID.randomUUID().toString(),
            tenant.toString(),
            version,
        )
        listOf("SUBMITTED", "APPROVED")
            .takeWhile { status != "DRAFT" }
            .forEach { step ->
                value(
                    tenant,
                    "update rules.pack_registry set status = '$step' where pack_version = ? returning id",
                    version,
                )
                if (step == status) return packId
            }
        return packId
    }

    /**
     * Every table of the schema as tenant A and the platform see it under row-level security. The scheduled
     * pack-currency tick (every 30 s) is the one background writer: it writes `pack_currency_state` and the
     * `PackCurrencyChanged` outbox rows for the staged platform packs that other tests register, so both are left out.
     */
    protected fun snapshot(): Map<String, List<String>> {
        val platform = TenantId(UUID.fromString(PLATFORM))
        // one probe.inTenant call per tenant: the table list and every table are read on that one connection
        val perTenant =
            listOf(TENANT_A, platform).associateWith { tenant ->
                probe.inTenant(tenant) {
                    val tables =
                        fetchRows(
                            "select table_name from information_schema.tables " +
                                "where table_schema = 'rules' and table_type = 'BASE TABLE' " +
                                "and table_name <> 'lane_rate_window' order by 1",
                        ).map { it["table_name"] as String }
                            .filter { it != "pack_currency_state" }
                    tables.associateWith { table ->
                        val rows =
                            if (table == "outbox") {
                                "select t::text as r from rules.outbox t where t.type <> " +
                                    "'com.dynokore.gst.platform.PackCurrencyChanged.v1' order by 1"
                            } else {
                                "select t::text as r from rules.\"$table\" t order by 1"
                            }
                        fetchRows(rows).map { "$tenant ${it["r"]}" }
                    }
                }
            }
        return perTenant.getValue(TENANT_A).keys.associateWith { table ->
            listOf(TENANT_A, platform).flatMap { perTenant.getValue(it).getValue(table) }
        }
    }

    /**
     * The one permitted difference around a successful call of an operation of INV-T-30769: exactly one added outbox
     * row of type AuditEntryRecorded whose action is [action]; every other row of every table is equal.
     */
    protected fun shouldDifferOnlyByAudit(
        before: Map<String, List<String>>,
        after: Map<String, List<String>>,
        action: String,
    ) {
        val added = after.getValue("outbox").toMutableList()
        before.getValue("outbox").forEach { added.remove(it) }
        added.size shouldBe 1
        // the row text is "<tenant> (<seq>,...": its type and action are read by that key and compared by equality
        val seq = added.single().substringAfter('(').substringBefore(',')
        val row =
            rows(TENANT_A, "select type, data->>'action' as action from rules.outbox where seq = ${seq.toLong()}")
                .single()
        row["type"] shouldBe PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType
        row["action"] shouldBe action
        after.filterKeys { it != "outbox" } shouldBe before.filterKeys { it != "outbox" }
        after.getValue("outbox") - added.toSet() shouldBe before.getValue("outbox")
    }

    protected fun registryRow(packId: String): List<Map<String, Any?>> =
        rows(TENANT_A, "select * from rules.pack_registry where pack_id = '$packId'")

    companion object {
        fun registerCatalogue(registry: DynamicPropertyRegistry) {
            PostgresRules.register(registry)
            val codes =
                listOf("SR", "ZR").joinToString(",") {
                    """{"code":"$it","group":"SUPPLY_STANDARD_RATED","side":"SUPPLY","annexERate":"9",""" +
                        """"sourceClass":"PRIMARY","sourceReference":"invented"}"""
                }
            val probe = TenancyProbe.connect(PostgresRules.pg.jdbcUrl, "rules_runtime", "rules_runtime_pw")
            val platform = TenantId(UUID.fromString(PLATFORM))
            // the database is shared by the test classes of the JVM: the catalogue is registered once
            val held = "select count(*) from rules.pack_registry where pack_version = 'cat-4972'"
            if (probe.inTenant(platform) { fetchValue(held) } == 1L) return
            probe.inTenant(platform) {
                fetchValue(
                    "select rules.register_platform_pack(?::uuid, 'code-catalogue-pack', 'CODE_CATALOGUE', " +
                        "'cat-4972', " +
                        "'ARMED', '2025-01-01'::date, null, '1.0.0', null)",
                    UUID.randomUUID().toString(),
                )
                fetchValue(
                    "select rules.register_platform_pack(?::uuid, 'code-catalogue-pack', 'CODE_CATALOGUE', " +
                        "'cat-4972', " +
                        "'2025-01-01'::date, null, '1.0.0', ?::jsonb, ?::jsonb, ?, ?::jsonb, 'anchor')",
                    UUID.randomUUID().toString(),
                    "{}",
                    "{}",
                    byteArrayOf(1),
                    """{"complete":true,"codes":[$codes]}""",
                )
            }
        }
    }
}

/**
 * The mapping pack operations at the service boundary, on real PostgreSQL, with the allowing fakes in place of the four
 * refusing defaults (INV-REQ-380, INV-REQ-381, INV-REQ-499; INV-AC-1509, INV-AC-1652, INV-AC-1653, INV-AC-1654).
 */
@SpringBootTest(
    classes = [MappingDoubles::class, MappingAllowingPorts::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
class MappingPackBoundaryTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
    @Autowired private val tenants: TenantContext,
    @Autowired private val tx: TransactionRunner,
    @Autowired private val db: org.jooq.DSLContext,
    @Autowired private val clock: java.time.Clock,
    @Autowired private val context: ApplicationContext,
) : MappingPackSupport(port) {
    private var counter = 0

    @org.junit.jupiter.api.BeforeEach
    fun resetProbe() = MappingPortProbe.reset()

    private fun label() = "2026.${++counter}-${UUID.randomUUID().toString().take(6)}"

    @Test
    fun `DEP-001 is evaluated at the activation of a pack, not only at the daily tick`() {
        value(
            TenantId.PLATFORM,
            "update rules.pack_currency_state set evaluated_on = date '2000-01-01' returning 1",
        )
        fullFlow(label(), "2026-01-01")
        value(TenantId.PLATFORM, "select evaluated_on from rules.pack_currency_state").toString() shouldBe
            java.time.LocalDate
                .now(clock)
                .toString()
    }

    @Test
    @Suppress("MaxLineLength", "ktlint:standard:max-line-length") // INV-T-25772: the task fixes this 124-char test name
    fun `INV-AC-1652 INV-AC-15988 a version signed off by another user is activated and its approval record is exported`() {
        val label = label()
        val packId = fullFlow(label, "2026-01-01")
        val pack = ok(call("GET", "$PACKS/$packId?entityRef=$ENTITY"))
        pack.get("status").asString() shouldBe "ACTIVE"
        pack.get("effectiveFrom").asString() shouldBe "2026-01-01"
        val approval = pack.get("approvals").last()
        approval.get("approvedBy").asString() shouldBe "user-b" // the user ID of the verified token, never a role
        val stored = rows(TENANT_A, "select * from rules.mapping_pack_approval where pack_version = '$label'").single()
        stored["approved_by"] shouldBe "user-b"
        stored["dry_run_delta_id"].toString() shouldBe
            value(TENANT_A, "select id from rules.dry_run_delta where pack_version = ?", label).toString()
        stored["approved_at"].toString().take(MINUTE) shouldBe
            approval
                .get("approvedAt")
                .asString()
                .let {
                    java.time.OffsetDateTime
                        .parse(it)
                        .toInstant()
                        .toString()
                }.take(MINUTE)
        value(TENANT_A, "select registered_by from rules.pack_registry where pack_id = ?", packId) shouldBe "user-a"
        value(TENANT_A, "select activated_by from rules.pack_registry where pack_id = ?", packId) shouldBe "user-b"
        MappingPortProbe.holderRequests.last().versionLabel shouldBe label
    }

    @Test
    fun `INV-AC-15988 the author is refused as approver and nothing is stored`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        val before = snapshot()
        val answer = approve(packId, USER_A_TOKEN)
        answer.statusCode() shouldBe 403
        answer.body() shouldContain "SRT-004"
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-1653 INV-AC-15988 activating a draft or a submitted version is refused and its row is unchanged`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId), 201)
        val draftRow = registryRow(packId)
        activate(packId, "2026-01-01").statusCode() shouldBe 409
        registryRow(packId) shouldBe draftRow
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        val submittedRow = registryRow(packId)
        activate(packId, "2026-01-01").statusCode() shouldBe 409
        registryRow(packId) shouldBe submittedRow
        // look-alike that must pass: the same call after approval
        ok(approve(packId))
        ok(activate(packId, "2026-01-01")).get("status").asString() shouldBe "ACTIVE"
    }

    private fun refusedWithoutQualifyingDelta(
        version: String,
        arrange: (String) -> Unit,
    ) {
        val draftPack = seedPack("$version-s")
        val submitted = seedPack("$version-a", "SUBMITTED")
        arrange("$version-s")
        arrange("$version-a")
        val before = snapshot()
        withClueOf("submitForApproval") { submit(draftPack).statusCode() shouldBe 409 }
        withClueOf("approvePack") { approve(submitted).statusCode() shouldBe 409 }
        snapshot() shouldBe before
    }

    private fun withClueOf(
        clue: String,
        block: () -> Unit,
    ) = io.kotest.assertions.withClue(clue, block)

    @Test
    fun `INV-AC-1654 INV-AC-15988 no delta row refuses submit and approve`() = refusedWithoutQualifyingDelta("n0") {}

    @Test
    fun `INV-AC-1654 a RUNNING delta refuses submit and approve`() =
        refusedWithoutQualifyingDelta("n1") { deltaRow(TENANT_A, it, "RUNNING") }

    @Test
    fun `INV-AC-1654 a SAMPLE_UNAVAILABLE delta refuses submit and approve`() =
        refusedWithoutQualifyingDelta("n2") { deltaRow(TENANT_A, it, "SAMPLE_UNAVAILABLE") }

    @Test
    fun `INV-AC-1654 a COMPLETE delta of another pack version refuses submit and approve`() =
        refusedWithoutQualifyingDelta("2026.3") {
            deltaRow(TENANT_A, it.replace("2026.3", "2026.30"), "COMPLETE") // look-alike version 2026.30 for 2026.3
        }

    @Test
    fun `INV-AC-1654 a COMPLETE delta of another tenant refuses submit and approve`() =
        refusedWithoutQualifyingDelta("n4") { deltaRow(TENANT_B, it, "COMPLETE") }

    @Test
    fun `INV-AC-1654 a COMPLETE delta older than the last entry change refuses submit and approve`() =
        refusedWithoutQualifyingDelta("n5") {
            deltaRow(TENANT_A, it, "COMPLETE")
            value(
                TENANT_A,
                "update rules.pack_registry set content_changed_at = clock_timestamp() " +
                    "where pack_version = ? returning id",
                it,
            )
        }

    @Test
    fun `INV-AC-1654 a qualifying COMPLETE delta is accepted and the approval stores its id`() {
        val draftPack = seedPack("q1-s")
        val submitted = seedPack("q1-a", "SUBMITTED")
        deltaRow(TENANT_A, "q1-s", "COMPLETE")
        val delta = deltaRow(TENANT_A, "q1-a", "COMPLETE")
        ok(submit(draftPack)).get("status").asString() shouldBe "SUBMITTED"
        ok(approve(submitted)).get("status").asString() shouldBe "APPROVED"
        val stored = "select dry_run_delta_id from rules.mapping_pack_approval where pack_version = 'q1-a'"
        value(TENANT_A, stored).toString() shouldBe delta
    }

    @Test
    @Suppress("MaxLineLength", "ktlint:standard:max-line-length") // INV-T-25794: the task fixes this long test name
    fun `INV-AC-1509 INV-AC-15991 a drafted pack is stored as a MAPPING pack and nothing here changes a severity override pack`() {
        val packId = draft(label())
        value(TENANT_A, "select pack_type from rules.pack_registry where pack_id = ?", packId) shouldBe "MAPPING"
        value(TENANT_A, "select layer from rules.pack_registry where pack_id = ?", packId) shouldBe "TENANT_MAPPING"
        val others = "select pack_id from rules.pack_registry where pack_type <> 'MAPPING' and registered_by = 'user-a'"
        rows(TENANT_A, others) shouldBe emptyList()
    }

    @Test
    fun `getMappingPack counts the entries and listMappingPackEntries pages them with their source class`() {
        val packId = draft(label())
        ok(mapCode(packId, "A", "SR", "PRIMARY"), 201)
        ok(mapCode(packId, "B", "SR", "SECONDARY"), 201)
        ok(mapCode(packId, "C", "ZR", "INFERRED"), 201)
        val pack = ok(call("GET", "$PACKS/$packId?entityRef=$ENTITY"))
        val counts = listOf("entryCount", "nonPrimaryCount", "unacceptedNonPrimaryCount")
        counts.map { pack.get(it).asInt() } shouldBe listOf(3, 2, 2)
        ok(
            call(
                "POST",
                "$PACKS/$packId/entries/B/source-class-acceptance",
                """{"rationale":"seen","expiresOn":"2099-01-01","entityRef":"$ENTITY"}""",
                USER_B_TOKEN,
            ),
        ).get("accepted").asBoolean() shouldBe true
        ok(call("GET", "$PACKS/$packId?entityRef=$ENTITY")).get("unacceptedNonPrimaryCount").asInt() shouldBe 1
        val first = ok(call("GET", "$PACKS/$packId/entries?limit=2&entityRef=$ENTITY"))
        entryIds(first) shouldBe listOf("A", "B")
        first.get("nextCursor").asString() shouldBe "B"
        val second = ok(call("GET", "$PACKS/$packId/entries?limit=2&cursor=B"))
        entryIds(second) shouldBe listOf("C")
        second.has("nextCursor") shouldBe false
        ok(call("GET", "$PACKS/$packId/entries?sourceClass=INFERRED")).get("items").size() shouldBe 1
        entryIds(ok(call("GET", "$PACKS/$packId/entries?accepted=true"))) shouldBe listOf("B")
        call("GET", "$PACKS/$packId?entityRef=E-2").statusCode() shouldBe 403
    }

    private fun entryIds(page: JsonNode): List<String> =
        page.get("items").let { items -> (0 until items.size()).map { items.get(it).get("entryId").asString() } }

    private fun resolvedVersionAt(date: String): String? =
        tenants.bind(TENANT_A, "mapping-test") {
            tx.inTransaction {
                ArmedPackLookup(db)
                    .resolve(PackType("MAPPING"), TENANT_A, LocalDate.parse(date))
                    ?.manifest
                    ?.version
                    ?.value
            }
        }

    private fun entryRows(label: String) =
        rows(TENANT_A, "select * from rules.pack_entry_source where pack_version = '$label' order by entry_id")

    private fun reproducible(year: Int) {
        val v1 = "repro-v1-${UUID.randomUUID().toString().take(6)}"
        val v2 = "repro-v2-${UUID.randomUUID().toString().take(6)}"
        fullFlow(v1, "$year-01-01")
        val entriesBefore = entryRows(v1)
        val v1Row = rows(TENANT_A, "select * from rules.pack_registry where pack_version = '$v1'")
        fullFlow(v2, "$year-07-01")
        value(TENANT_A, "select supersedes from rules.pack_registry where pack_version = ?", v2) shouldBe v1
        // v1 is not modified
        rows(TENANT_A, "select * from rules.pack_registry where pack_version = '$v1'") shouldBe v1Row
        resolvedVersionAt("$year-03-01") shouldBe v1
        entryRows(v1) shouldBe entriesBefore
        resolvedVersionAt("$year-07-01") shouldBe v2
    }

    @Test
    fun `INV-AC-395 INV-AC-15989 re-applying the recorded version after a newer one is active gives the same codes`() =
        reproducible(2027)

    @Test
    fun `INV-AC-1655 regeneration part - the recorded version stays resolvable and unchanged after a newer one`() =
        reproducible(2028)

    // ---- refused caller leaves nothing stored (INV-Q-12122) ----

    private fun refusedLeavesNothing(
        method: String,
        path: String,
        body: String?,
        usesCase: Boolean = true,
    ) {
        val before = snapshot()
        val calls = MappingPortProbe.authorityCalls.get()
        val wrong = call(method, path, body, workload = workloadToken(CONSOLE + ALT))
        wrong.statusCode() shouldBe 403
        wrong.body() shouldContain "SRT-004"
        call(method, path, body, workload = null).statusCode() shouldBe 401
        MappingPortProbe.authorityCalls.get() shouldBe calls
        snapshot() shouldBe before
        // the named caller is admitted and reaches the use case: the refusal is specific to the caller
        val named = call(method, path, body)
        if (usesCase) {
            MappingPortProbe.authorityCalls.get() shouldBe calls + 1
        } else {
            (named.statusCode() != 403 && named.statusCode() != 401) shouldBe true
        }
    }

    private fun entryBody(code: String) =
        """{"internalTaxCode":"$code","irasCode":"SR","sourceClass":"PRIMARY","entityRef":"$ENTITY"}"""

    @Test
    fun `draftMappingPack refuses a caller the edge does not name and leaves nothing stored`() =
        refusedLeavesNothing("POST", PACKS, """{"label":"${label()}","entityRef":"$ENTITY"}""")

    @Test
    fun `getMappingPack refuses a caller the edge does not name and leaves nothing stored`() =
        refusedLeavesNothing("GET", "$PACKS/${draft(label())}", null, usesCase = false)

    @Test
    fun `listMappingPackEntries refuses a caller the edge does not name and leaves nothing stored`() =
        refusedLeavesNothing("GET", "$PACKS/${draft(label())}/entries", null, usesCase = false)

    @Test
    fun `mapTaxCode refuses a caller the edge does not name and leaves nothing stored`() =
        refusedLeavesNothing("POST", "$PACKS/${draft(label())}/entries", entryBody("ALT1"))

    @Test
    fun `acceptSourceClassEntry refuses a caller the edge does not name and leaves nothing stored`() {
        val packId = draft(label())
        ok(mapCode(packId, "S1", "SR", "SECONDARY"), 201)
        refusedLeavesNothing(
            "POST",
            "$PACKS/$packId/entries/S1/source-class-acceptance",
            """{"rationale":"seen","expiresOn":"2099-01-01","entityRef":"$ENTITY"}""",
        )
    }

    @Test
    fun `submitForApproval refuses a caller the edge does not name and leaves nothing stored`() {
        val packId = seedPack("rc-s")
        deltaRow(TENANT_A, "rc-s", "COMPLETE")
        refusedLeavesNothing("POST", "$PACKS/$packId/submissions?entityRef=$ENTITY", null)
    }

    @Test
    fun `approvePack refuses a caller the edge does not name and leaves nothing stored`() {
        val packId = seedPack("rc-a", "SUBMITTED")
        deltaRow(TENANT_A, "rc-a", "COMPLETE")
        refusedLeavesNothing("POST", "$PACKS/$packId/approval?entityRef=$ENTITY", null)
    }

    @Test
    fun `activateMappingPack refuses a caller the edge does not name and leaves nothing stored`() {
        val packId = seedPack("rc-v", "APPROVED")
        val body = """{"effectiveFrom":"2026-01-01","entityRef":"$ENTITY"}"""
        refusedLeavesNothing("POST", "$PACKS/$packId/activation", body)
    }

    @Test
    fun `probe - the comparison can fail around a call of the named caller that writes one outbox row`() {
        val before = snapshot()
        MappingPortProbe.writeOutboxRow = true
        try {
            ok(call("POST", PACKS, """{"label":"${label()}","entityRef":"$ENTITY"}"""), 201)
        } finally {
            MappingPortProbe.writeOutboxRow = false
        }
        val after = snapshot()
        (after == before) shouldBe false
        after.getValue("outbox").size shouldBe before.getValue("outbox").size + 1
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }

    /** [sql] as the container's superuser, so rows of every tenant are seen; the first two columns joined by `|`. */
    private fun superuserRows(sql: String): List<String> =
        superuser().use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use {
                    buildList { while (it.next()) add("${it.getString(1)}|${it.getString(2)}") }
                }
            }
        }

    private fun superuser() =
        java.sql.DriverManager
            .getConnection(PostgresRules.pg.jdbcUrl, PostgresRules.pg.username, PostgresRules.pg.password)

    private fun superuserExecute(vararg statements: String) =
        superuser().use { c -> c.createStatement().use { st -> statements.forEach { st.execute(it) } } }

    private fun activatedEvents(packId: String): List<JsonNode> =
        superuserRows(
            "select json_build_object('tenant', tenant_id, 'entity', entity_ref, 'data', data), 1 from rules.outbox " +
                "where type = '$MAPPING_ACTIVATED' and data->>'packId' = '$packId'",
        ).map { mapper.readTree(it.substringBeforeLast('|')) }

    @Test
    fun `INV-AC-26738 one activation over HTTP appends one outbox row of the pack's tenant and entity`() {
        val packId = fullFlow(label(), "2026-01-01")
        val registry =
            superuser().use { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "select tenant_id, activated_at from rules.pack_registry where pack_id = '$packId'",
                        ).use {
                            it.next() shouldBe true
                            val row =
                                it.getString(1) to
                                    it.getObject(2, java.time.OffsetDateTime::class.java).toInstant()
                            it.next() shouldBe false
                            row
                        }
                }
            }
        val event = activatedEvents(packId).single()
        event.get("tenant").asString() shouldBe registry.first
        event.get("entity").asString() shouldBe ENTITY
        java.time.Instant.parse(event.get("data").get("activatedAt").asString()) shouldBe registry.second
        // a repeated request answers the state already reached and appends nothing more
        ok(activate(packId, "2026-01-01"))
        activatedEvents(packId).size shouldBe 1
    }

    @Test
    fun `INV-AC-26738 a failing outbox append rolls the activation back`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        ok(approve(packId))
        try {
            superuserExecute(
                "create function rules.test_refuse_mapping_activated() returns trigger language plpgsql as " +
                    "'begin raise exception ''the test refuses this outbox row''; end'",
                "create trigger test_refuse_mapping_activated before insert on rules.outbox for each row " +
                    "when (new.type = '$MAPPING_ACTIVATED') execute function rules.test_refuse_mapping_activated()",
            )
            val before = snapshot()
            val answer = activate(packId, "2026-01-01")
            io.kotest.assertions.withClue(answer.body()) { answer.statusCode() shouldBe 500 }
            snapshot() shouldBe before
        } finally {
            superuserExecute(
                "drop trigger if exists test_refuse_mapping_activated on rules.outbox",
                "drop function if exists rules.test_refuse_mapping_activated()",
            )
        }
        // control: without the trigger the same activation passes, so the failure came from the trigger
        ok(activate(packId, "2026-01-01"))
        activatedEvents(packId).size shouldBe 1
    }

    @Test
    fun `INV-AC-28443 the validator of the running service has no constraint on clientNote and keeps rationale's`() {
        val validator = context.getBean("defaultValidator", jakarta.validation.Validator::class.java)

        fun annotationsOf(
            simpleName: String,
            property: String,
            getter: String,
        ): List<Class<*>> {
            val type = Class.forName("$GENERATED.$simpleName")
            // a missing or renamed property cannot pass
            type.getMethod(getter).returnType shouldBe String::class.java
            return validator
                .getConstraintsForClass(type)
                .getConstraintsForProperty(property)
                ?.constraintDescriptors
                .orEmpty()
                .map { it.annotation.annotationClass.java }
        }

        annotationsOf("SubmitForApprovalRequest", "clientNote", "getClientNote") shouldBe emptyList()
        annotationsOf("AcceptSourceClassEntryRequest", "rationale", "getRationale") shouldContain
            jakarta.validation.constraints.Size::class.java
    }
}

/**
 * The client note given at submission, over HTTP and in the store (INV-T-28439; INV-AC-28443). The same context
 * configuration as [MappingPackBoundaryTest], so Spring's test context cache gives both classes one service.
 */
@SpringBootTest(
    classes = [MappingDoubles::class, MappingAllowingPorts::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
class MappingPackClientNoteBoundaryTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
    @Autowired private val tenants: TenantContext,
    @Autowired private val tx: TransactionRunner,
    @Autowired private val db: org.jooq.DSLContext,
    @Autowired private val clock: java.time.Clock,
    @Autowired private val audit: AuditWriter,
) : MappingPackSupport(port) {
    private var counter = 0

    @org.junit.jupiter.api.BeforeEach
    fun resetProbe() = MappingPortProbe.reset()

    private fun label() = "2026.${++counter}-${UUID.randomUUID().toString().take(6)}"

    // ---- the client note given at submission (INV-T-28439; INV-AC-28443) ----

    private fun submitWith(
        packId: String,
        body: String?,
        user: String = USER_A_TOKEN,
    ) = call("POST", "$PACKS/$packId/submissions?entityRef=$ENTITY", body, user)

    private fun noteBody(note: String?): String = mapper.writeValueAsString(mapOf("clientNote" to note))

    private fun readPack(
        packId: String,
        user: String = USER_A_TOKEN,
    ): JsonNode = ok(call("GET", "$PACKS/$packId?entityRef=$ENTITY", user = user))

    private fun noteOf(answer: JsonNode): String? = answer.get("clientNote")?.takeUnless { it.isNull }?.asString()

    private fun storedNote(
        packId: String,
        tenant: TenantId = TENANT_A,
    ): Any? = value(tenant, "select client_note from rules.pack_registry where pack_id = ?", packId)

    /** A draft of tenant A with a qualifying dry run, ready to submit. */
    private fun submittable(version: String = label()): String {
        val packId = seedPack(version)
        deltaRow(TENANT_A, version, "COMPLETE")
        return packId
    }

    private fun storedAndReturned(note: String) {
        val packId = submittable()
        val answer = ok(submitWith(packId, noteBody(note)))
        answer.get("status").asString() shouldBe "SUBMITTED"
        noteOf(answer) shouldBe note
        noteOf(readPack(packId)) shouldBe note
        storedNote(packId) shouldBe note
    }

    @Test
    fun `INV-AC-28443 submitForApproval stores and returns a clientNote, and a body without a note stores none`() {
        fun freshDraft(): String {
            val version = "cn-${UUID.randomUUID().toString().take(8)}"
            val packId = seedPack(version)
            deltaRow(TENANT_A, version, "COMPLETE")
            return packId
        }

        fun submitWith(
            packId: String,
            body: String?,
        ) = call("POST", "$PACKS/$packId/submissions?entityRef=$ENTITY", body)

        fun storedNote(packId: String) =
            value(TENANT_A, "select client_note from rules.pack_registry where pack_id = ?", packId)

        fun answeredNote(answer: HttpResponse<String>) = json(answer).get("clientNote")?.takeUnless { it.isNull }

        fun readBack(packId: String) = call("GET", "$PACKS/$packId?entityRef=$ENTITY", null)

        val noted = freshDraft()
        val answer = submitWith(noted, """{"clientNote":"please review"}""")
        answer.statusCode() shouldBe 200
        json(answer).get("status").asString() shouldBe "SUBMITTED"
        answeredNote(answer)?.asString() shouldBe "please review"
        answeredNote(readBack(noted))?.asString() shouldBe "please review"
        storedNote(noted) shouldBe "please review"

        listOf(null, "{}", """{"clientNote":null}""").forEach { body ->
            val packId = freshDraft()
            val accepted = submitWith(packId, body)
            io.kotest.assertions.withClue("body $body: ${accepted.body()}") {
                accepted.statusCode() shouldBe 200
                json(accepted).get("status").asString() shouldBe "SUBMITTED"
                answeredNote(accepted) shouldBe null
                answeredNote(readBack(packId)) shouldBe null
                storedNote(packId) shouldBe null
            }
        }
    }

    @Test
    fun `INV-AC-28443 a note of 1 and of 1000 characters is stored and returned as given`() {
        storedAndReturned("a")
        storedAndReturned("x".repeat(1000))
        storedAndReturned("  <b>not parsed</b> & 'kept' \u00e9  ")
    }

    @Test
    fun `INV-AC-28443 no body, an empty object and a null note store nothing and the field is absent`() {
        listOf(null, "{}", noteBody(null)).forEach { body ->
            val packId = submittable()
            val answer = ok(submitWith(packId, body))
            answer.get("status").asString() shouldBe "SUBMITTED"
            answer.has("clientNote") shouldBe false
            readPack(packId).has("clientNote") shouldBe false
            storedNote(packId) shouldBe null
        }
    }

    private fun refusedStoringNothing(
        packId: String,
        note: String,
        status: Int = 400,
        code: String = "SRT-001",
    ) {
        val before = snapshot()
        val answer = submitWith(packId, noteBody(note))
        io.kotest.assertions.withClue("${note.length} units: ${answer.body()}") {
            answer.statusCode() shouldBe status
            json(answer).get("code").asString() shouldBe code
            snapshot() shouldBe before
        }
    }

    @Test
    fun `INV-AC-28443 a 1001-character, a blank and a control-character note are refused with nothing stored`() {
        val packId = submittable()
        listOf(
            "x".repeat(1001),
            "",
            " ",
            "   \u2003\u3000",
            "\u00A0\u2007\u202F",
            "two\nlines",
            "a\tb",
            "nul\u0000",
            "del\u007f",
            "c1\u0085",
        ).forEach { refusedStoringNothing(packId, it) }
        readPack(packId).has("clientNote") shouldBe false
        // a valid note on a pack refused for another reason (no dry run) is not stored either
        refusedStoringNothing(seedPack(label()), "a valid note", 409, "SRT-008")
    }

    @Test
    fun `INV-AC-28443 over HTTP a note of 1000 times U+1F600 is accepted and 1001 times is refused`() {
        val packId = submittable()
        refusedStoringNothing(packId, SUPPLEMENTARY.repeat(1001))
        val note = SUPPLEMENTARY.repeat(1000)
        note.length shouldBe 2000
        noteOf(ok(submitWith(packId, noteBody(note)))) shouldBe note
        noteOf(readPack(packId)) shouldBe note
        storedNote(packId) shouldBe note
    }

    @Test
    fun `INV-AC-28443 over HTTP an escaped lone surrogate is refused and nothing is stored`() {
        listOf("""ok\ud800x""", """ok\udc00x""").forEach { escaped ->
            val packId = submittable()
            val before = snapshot()
            val answer = submitWith(packId, """{"clientNote":"$escaped"}""")
            io.kotest.assertions.withClue("$escaped: ${answer.body()}") {
                answer.statusCode() shouldBe 400
                json(answer).get("code").asString() shouldBe "SRT-001"
            }
            snapshot() shouldBe before
            storedNote(packId) shouldBe null
        }
    }

    @Test
    fun `INV-AC-28443 over HTTP an escaped surrogate pair is stored and returned as one character`() {
        val packId = submittable()
        val grinning = String(Character.toChars(0x1F600))
        val answer = ok(submitWith(packId, """{"clientNote":"\ud83d\ude00"}"""))
        noteOf(answer) shouldBe grinning
        noteOf(readPack(packId)) shouldBe grinning
        storedNote(packId) shouldBe grinning
        value(TENANT_A, "select char_length(client_note) from rules.pack_registry where pack_id = ?", packId) shouldBe 1
    }

    @Test
    fun `INV-AC-29715 over HTTP a number or boolean clientNote is refused 400 SRT-001 and nothing is stored`() {
        listOf("5", "1.5", "true").forEach { literal ->
            val packId = submittable()
            val before = snapshot()
            val answer = submitWith(packId, """{"clientNote":$literal}""")
            io.kotest.assertions.withClue("clientNote $literal: ${answer.body()}") {
                answer.statusCode() shouldBe 400
                json(answer).get("code").asString() shouldBe "SRT-001"
            }
            snapshot() shouldBe before
            storedNote(packId) shouldBe null
            readPack(packId).get("status").asString() shouldBe "DRAFT"
        }
    }

    @Test
    fun `INV-AC-29715 over HTTP the string 5 as clientNote is accepted and returned and stored as 5`() {
        val packId = submittable()
        val answer = ok(submitWith(packId, """{"clientNote":"5"}"""))
        answer.get("status").asString() shouldBe "SUBMITTED"
        answer.get("clientNote").isString shouldBe true
        noteOf(answer) shouldBe "5"
        noteOf(readPack(packId)) shouldBe "5"
        storedNote(packId) shouldBe "5"
    }

    @Test
    fun `INV-AC-28443 a repeat of the submission leaves the first note`() {
        val packId = submittable()
        ok(submitWith(packId, noteBody("the first note")))
        val before = snapshot()
        listOf(noteBody("another note"), noteBody(null), null).forEach { body ->
            val answer = ok(submitWith(packId, body))
            answer.get("status").asString() shouldBe "SUBMITTED"
            noteOf(answer) shouldBe "the first note"
        }
        snapshot() shouldBe before
        noteOf(readPack(packId)) shouldBe "the first note"
    }

    @Test
    fun `INV-AC-28443 the store writes the note only with the move from DRAFT, so a lost race changes nothing`() {
        val packId = submittable()
        ok(submitWith(packId, noteBody("the first note")))
        val before = snapshot()
        // what a second submission does that passed the lifecycle check while the pack was still a draft
        tenants.bind(TENANT_A, "user-a") { tx.inTransaction { store(db, tenants).submit(packId, "the late note") } }
        snapshot() shouldBe before
        storedNote(packId) shouldBe "the first note"
    }

    private fun store(
        dsl: org.jooq.DSLContext,
        context: TenantContext,
    ) = JooqMappingPackStore(dsl, context, EngineVersion(null), clock, audit)

    /** The store's read as the superuser, whom row-level security does not bind: only its own filter is left. */
    private fun noteReadWithoutRowSecurity(
        packId: String,
        tenant: TenantId,
    ): String? =
        java.sql.DriverManager
            .getConnection(PostgresRules.pg.jdbcUrl, PostgresRules.pg.username, PostgresRules.pg.password)
            .use { connection ->
                val unbound =
                    org.jooq.impl.DSL
                        .using(connection, org.jooq.SQLDialect.POSTGRES)
                store(unbound, boundTo(tenant)).view(packId)?.clientNote
            }

    private fun boundTo(tenant: TenantId): TenantContext =
        object : TenantContext {
            override fun current() = tenant

            override fun currentActor() = "user-a"

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    @Test
    fun `INV-AC-28443 the note of one pack is not read for another pack or tenant`() {
        val version = label()
        val packId = submittable(version)
        ok(submitWith(packId, noteBody("the note of tenant A")))
        // another pack of the same tenant
        val other = submittable()
        ok(submitWith(other, null)).has("clientNote") shouldBe false
        readPack(other).has("clientNote") shouldBe false
        // the other tenant holds no such pack yet: the read finds nothing, not the row of tenant A
        noteReadWithoutRowSecurity(packId, TENANT_B) shouldBe null
        // look-alike: the same pack id in the other tenant
        seedPack(version, tenant = TENANT_B) shouldBe packId
        readPack(packId, TENANT_B_TOKEN).has("clientNote") shouldBe false
        noteReadWithoutRowSecurity(packId, TENANT_B) shouldBe null
        noteReadWithoutRowSecurity(packId, TENANT_A) shouldBe "the note of tenant A"
        deltaRow(TENANT_B, version, "COMPLETE")
        noteOf(ok(submitWith(packId, noteBody("the note of tenant B"), TENANT_B_TOKEN))) shouldBe "the note of tenant B"
        noteOf(readPack(packId, TENANT_B_TOKEN)) shouldBe "the note of tenant B"
        noteOf(readPack(packId)) shouldBe "the note of tenant A"
        noteReadWithoutRowSecurity(packId, TENANT_B) shouldBe "the note of tenant B"
        storedNote(packId, TENANT_B) shouldBe "the note of tenant B"
        storedNote(packId) shouldBe "the note of tenant A"
    }

    private fun storeRefuses(
        packId: String,
        note: String,
    ) {
        val refused =
            shouldThrow<Exception> {
                value(
                    TENANT_A,
                    "update rules.pack_registry set client_note = ? where pack_id = ? returning id",
                    note,
                    packId,
                )
            }
        generateSequence<Throwable>(refused) { it.cause }
            .joinToString { it.message.orEmpty() } shouldContain "pack_registry_client_note_text"
    }

    @Test
    fun `INV-AC-28443 the store checks the length in code points, blankness and control characters`() {
        val packId = seedPack(label())
        listOf(
            "x".repeat(1001),
            SUPPLEMENTARY.repeat(1001),
            "",
            " ",
            "\u00A0",
            "a\nb",
        ).forEach { storeRefuses(packId, it) }
        value(
            TENANT_A,
            "update rules.pack_registry set client_note = ? where pack_id = ? returning id",
            SUPPLEMENTARY.repeat(1000),
            packId,
        )
        storedNote(packId) shouldBe SUPPLEMENTARY.repeat(1000)
    }

    @Test
    fun `INV-AC-28443 the store accepts each one-character note of the basic plane exactly when the code does`() {
        val definition =
            rows(
                TENANT_A,
                "select pg_get_constraintdef(oid) as d from pg_constraint " +
                    "where conname = 'pack_registry_client_note_text'",
            ).single()["d"] as String
        // the live expression of the constraint, applied to every code point but U+0000 and the surrogates
        val stored =
            rows(
                TENANT_A,
                "select g.cp from (select cp, chr(cp) as client_note from generate_series(1, 65535) s(cp) " +
                    "where cp not between 55296 and 57343) g where " + definition.removePrefix("CHECK ") +
                    " order by 1",
            ).map { (it["cp"] as Number).toInt() }
        val code =
            (1..0xFFFF)
                .filterNot { it in 0xD800..0xDFFF }
                .filter { MappingPackAuthoring.clientNoteValid(it.toChar().toString()) }
        stored shouldBe code
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

/** The declared refusals, the repeats and the engine version at the service boundary (INV-T-19085, INV-REQ-380). */
@SpringBootTest(
    classes = [MappingDoubles::class, MappingAllowingPorts::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
class MappingPackOutcomesTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
    @Autowired private val context: ApplicationContext,
) : MappingPackSupport(port) {
    private var counter = 0

    @org.junit.jupiter.api.BeforeEach
    fun resetProbe() = MappingPortProbe.reset()

    private fun label() = "2026.${++counter}-${UUID.randomUUID().toString().take(6)}"

    private fun withClueOf(
        clue: String,
        block: () -> Unit,
    ) = io.kotest.assertions.withClue(clue, block)

    // ---- the refusals the contract declares: status and closed code (INV-T-19085) ----

    private fun codeOf(response: HttpResponse<String>): String = json(response).get("code").asString()

    private fun refusal(
        response: HttpResponse<String>,
        status: Int,
        code: String,
    ) {
        withClueOf(response.body()) {
            response.statusCode() shouldBe status
            codeOf(response) shouldBe code
        }
    }

    @Test
    fun `a lifecycle conflict answers 409 SRT-008 and stores nothing`() {
        val packId = seedPack(label())
        val before = snapshot()
        refusal(activate(packId, "2026-01-01"), 409, "SRT-008")
        snapshot() shouldBe before
    }

    @Test
    fun `a missing dry-run delta answers 409 SRT-008 and stores nothing`() {
        val packId = seedPack(label())
        val before = snapshot()
        refusal(submit(packId), 409, "SRT-008")
        snapshot() shouldBe before
    }

    @Test
    fun `an accepted PRIMARY entry answers 409 SRT-008 and stores nothing`() {
        val packId = draft(label())
        ok(mapCode(packId, "P1", "SR", "PRIMARY"), 201)
        val before = snapshot()
        refusal(accept(packId, "P1"), 409, "SRT-008")
        snapshot() shouldBe before
    }

    @Test
    fun `an unknown pack answers 404 SRT-005 and stores nothing`() {
        val before = snapshot()
        refusal(submit("MAP-NOPE"), 404, "SRT-005")
        snapshot() shouldBe before
    }

    @Test
    fun `INV-REQ-380 a taken draft label answers 409 SRT-008 and stores nothing`() {
        val taken = label()
        draft(taken)
        val before = snapshot()
        refusal(call("POST", PACKS, """{"label":"$taken","entityRef":"$ENTITY"}"""), 409, "SRT-008")
        snapshot() shouldBe before
        // look-alikes: another label of the tenant is accepted, and a label held only by another tenant is accepted
        draft(label())
        val held = label()
        seedPack(held, tenant = TENANT_B)
        draft(held)
    }

    @Test
    fun `INV-REQ-380 a unique violation of the lineage key during the insert answers 409 SRT-008`() {
        // A competing writer holds the label in an open transaction: the existence check cannot see it, the insert of
        // the call waits on the unique index and fails with 23505 once the writer commits.
        val raced = label()
        val before = snapshot()
        val answer =
            holdRowUntilInsertWaits(
                TENANT_A,
                "insert into rules.pack_registry (id, tenant_id, pack_id, pack_type, pack_version, layer, status, " +
                    "min_engine_version, registered_by, label, entity_ref) values " +
                    "(?::uuid, ?::uuid, ?, 'MAPPING', ?, " +
                    "'TENANT_MAPPING', 'DRAFT', '1.0.0', 'tenancy-probe', ?, '$ENTITY') returning id",
                UUID.randomUUID().toString(),
                TENANT_A.toString(),
                "MAP-$raced",
                raced,
                raced,
            ) { call("POST", PACKS, """{"label":"$raced","entityRef":"$ENTITY"}""") }
        refusal(answer, 409, "SRT-008")
        val after = snapshot()
        after.filterKeys { it != "pack_registry" } shouldBe before.filterKeys { it != "pack_registry" }
        after.getValue("pack_registry").size shouldBe before.getValue("pack_registry").size + 1
    }

    @Test
    fun `INV-REQ-380 an unknown sourceClass in mapTaxCode answers 400 SRT-001 and stores nothing`() {
        val packId = draft(label())
        val before = snapshot()
        refusal(mapCode(packId, "U1", "SR", "TERTIARY"), 400, "SRT-001")
        snapshot() shouldBe before
        ok(mapCode(packId, "U2", "SR", "SECONDARY"), 201)
    }

    @Test
    fun `INV-REQ-380 an unknown sourceClass filter answers 400 SRT-001`() {
        val packId = draft(label())
        refusal(call("GET", "$PACKS/$packId/entries?sourceClass=TERTIARY"), 400, "SRT-001")
        ok(call("GET", "$PACKS/$packId/entries?sourceClass=SECONDARY"))
    }

    @Test
    fun `an unknown entry answers 404 SRT-005 and stores nothing`() {
        val packId = draft(label())
        val before = snapshot()
        refusal(accept(packId, "NOPE"), 404, "SRT-005")
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-15993 a sign-off refusal for an unaccepted entry answers 422 RUL-007 and stores nothing`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId, "S1", "SR", "SECONDARY"), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        val before = snapshot()
        val answer = approve(packId)
        withClueOf(answer.body()) { answer.statusCode() shouldBe 422 }
        codeOf(answer) shouldBe "RUL-007"
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-15990 a code absent from the catalogue answers 422 RUL-009 at sign-off and stores nothing`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId, "Z1", "ZZ", "PRIMARY"), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        val before = snapshot()
        val answer = approve(packId)
        withClueOf(answer.body()) { answer.statusCode() shouldBe 422 }
        codeOf(answer) shouldBe "RUL-009"
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-15990 a namespaced IRAS code answers 422 RUL-010 and not SRT-005 and stores nothing`() {
        val packId = draft(label())
        val before = snapshot()
        val answer = mapCode(packId, "BAD", "X:SR")
        withClueOf(answer.body()) { answer.statusCode() shouldBe 422 }
        codeOf(answer) shouldBe "RUL-010"
        snapshot() shouldBe before
    }

    @Test
    fun `a blocked rate source answers 422 RUL-007 and stores nothing`() {
        val label = label()
        val packId = seedPack(label, "SUBMITTED")
        deltaRow(TENANT_A, label, "COMPLETE")
        val before = snapshot()
        MappingPortProbe.rateBlocking = true
        val answer = approve(packId)
        answer.statusCode() shouldBe 422
        codeOf(answer) shouldBe "RUL-007"
        snapshot() shouldBe before
    }

    private fun unavailable(response: HttpResponse<String>) {
        refusal(response, 503, "SRT-013")
        (codeOf(response) == "SRT-010") shouldBe false // look-alike: HTTP 500 in the catalogue
    }

    @Test
    fun `an unavailable approval decision answers 503 SRT-013 and stores nothing`() {
        val label = label()
        val packId = seedPack(label, "SUBMITTED")
        deltaRow(TENANT_A, label, "COMPLETE")
        val before = snapshot()
        MappingPortProbe.decisionUnavailable = true
        unavailable(approve(packId))
        snapshot() shouldBe before
    }

    @Test
    fun `an unavailable rate source answers 503 SRT-013 and stores nothing`() {
        val label = label()
        val packId = seedPack(label, "SUBMITTED")
        deltaRow(TENANT_A, label, "COMPLETE")
        val before = snapshot()
        MappingPortProbe.rateUnavailable = true
        unavailable(approve(packId))
        snapshot() shouldBe before
    }

    @Test
    fun `an unavailable holder copy answers 503 SRT-013 and stores nothing`() {
        val packId = seedPack(label(), "APPROVED")
        val before = snapshot()
        MappingPortProbe.holderUnavailable = true
        unavailable(activate(packId, "2026-01-01"))
        snapshot() shouldBe before
    }

    // ---- repeats are a 200 and store nothing (contract repeatKey, INV-REQ-380) ----

    private fun accept(
        packId: String,
        entryId: String,
        expiresOn: String = "2099-01-01",
        user: String = USER_B_TOKEN,
    ) = call(
        "POST",
        "$PACKS/$packId/entries/$entryId/source-class-acceptance",
        """{"rationale":"seen","expiresOn":"$expiresOn","entityRef":"$ENTITY"}""",
        user,
    )

    @Test
    @DisplayName(
        "INV-REQ-380 a repeat of acceptSourceClassEntry" +
            " for an unexpired acceptance answers 200 and stores no new row",
    )
    fun `INV-REQ-380 repeat of acceptSourceClassEntry`() {
        val packId = draft(label())
        ok(mapCode(packId, "S1", "SR", "SECONDARY"), 201)
        ok(accept(packId, "S1"))
        val before = snapshot()
        ok(accept(packId, "S1", "2098-06-01")).get("accepted").asBoolean() shouldBe true
        shouldDifferOnlyByAudit(before, snapshot(), "acceptSourceClassEntry")
        MappingPortProbe.denyAuthority = true
        accept(packId, "S1").statusCode() shouldBe 403
        shouldDifferOnlyByAudit(before, snapshot(), "acceptSourceClassEntry")
    }

    @Test
    fun `acceptSourceClassEntry with an expired acceptance stores the new acceptance`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId, "S1", "SR", "SECONDARY"), 201)
        value(
            TENANT_A,
            "insert into rules.mapping_entry_acceptance (tenant_id, pack_type, pack_version, entry_id, rationale, " +
                "expires_on, accepted_by, accepted_iras_code, accepted_source_class) values (?::uuid, 'MAPPING', ?, " +
                "'S1', 'old', '2020-01-01', 'user-b', 'SR', 'SECONDARY') returning entry_id",
            TENANT_A.toString(),
            label,
        )
        ok(accept(packId, "S1"))
        value(
            TENANT_A,
            "select expires_on from rules.mapping_entry_acceptance where pack_version = ?",
            label,
        ).toString() shouldBe "2099-01-01"
    }

    @Test
    @DisplayName(
        "INV-REQ-380 a repeat of submitForApproval" +
            " for a SUBMITTED pack answers 200 and stores no new row",
    )
    fun `INV-REQ-380 repeat of submitForApproval`() {
        val label = label()
        val packId = seedPack(label)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        val before = snapshot()
        ok(submit(packId)).get("status").asString() shouldBe "SUBMITTED"
        snapshot() shouldBe before
        MappingPortProbe.denyAuthority = true
        submit(packId).statusCode() shouldBe 403
    }

    @Test
    fun `submitForApproval for an APPROVED pack answers 409 SRT-008 and stores nothing`() {
        val packId = seedPack(label(), "APPROVED")
        val before = snapshot()
        refusal(submit(packId), 409, "SRT-008")
        snapshot() shouldBe before
    }

    @Test
    @DisplayName(
        "INV-REQ-380 a repeat of approvePack" +
            " for an APPROVED pack answers 200 and stores no new row",
    )
    fun `INV-REQ-380 repeat of approvePack`() {
        val label = label()
        val packId = seedPack(label, "SUBMITTED")
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(approve(packId))
        val before = snapshot()
        ok(approve(packId)).get("status").asString() shouldBe "APPROVED"
        snapshot() shouldBe before
        MappingPortProbe.denyAuthority = true
        approve(packId).statusCode() shouldBe 403
    }

    @Test
    fun `approvePack for a DRAFT pack answers 409 SRT-008 and stores nothing`() {
        val label = label()
        val packId = seedPack(label)
        deltaRow(TENANT_A, label, "COMPLETE")
        val before = snapshot()
        refusal(approve(packId), 409, "SRT-008")
        snapshot() shouldBe before
    }

    @Test
    @DisplayName(
        "INV-REQ-380 a repeat of activateMappingPack" +
            " for an ARMED pack answers 200 and stores no new row",
    )
    fun `INV-REQ-380 repeat of activateMappingPack`() {
        val packId = fullFlow(label(), "2026-01-01")
        val before = snapshot()
        ok(activate(packId, "2027-03-01")).get("status").asString() shouldBe "ACTIVE"
        shouldDifferOnlyByAudit(before, snapshot(), "activateMappingPack")
        MappingPortProbe.denyAuthority = true
        activate(packId, "2026-01-01").statusCode() shouldBe 403
    }

    @Test
    fun `activateMappingPack for a SUBMITTED pack answers 409 SRT-008 and stores nothing`() {
        val packId = seedPack(label(), "SUBMITTED")
        val before = snapshot()
        refusal(activate(packId, "2026-01-01"), 409, "SRT-008")
        snapshot() shouldBe before
    }

    // ---- the engine version at activation ----

    @Test
    fun `the engine version of the build reaches the registry row and the holder copy`() {
        val label = label()
        val packId = draft(label)
        value(TENANT_A, "select min_engine_version from rules.pack_registry where pack_id = ?", packId) shouldBe "0.0.0"
        val active = fullFlow(label(), "2026-01-01")
        val stored = value(TENANT_A, "select min_engine_version from rules.pack_registry where pack_id = ?", active)
        stored shouldBe ENGINE_VERSION
        MappingPortProbe.holderRequests.last().minEngineVersion shouldBe ENGINE_VERSION
        context.getBean(BuildProperties::class.java).version shouldBe ENGINE_VERSION
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

/**
 * The withdrawal of an acceptance before the pack is approved, over HTTP and on the real store (INV-T-28440,
 * INV-REQ-729 behaviour 4, owner ruling UI-14 A): `user-b` accepts and withdraws, `user-a` is the other user of the
 * same tenant. Same configuration as [MappingPackBoundaryTest], so Spring's test context cache gives one service.
 */
@SpringBootTest(
    classes = [MappingDoubles::class, MappingAllowingPorts::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
class MappingPackWithdrawalTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
    @Autowired private val tenants: TenantContext,
    @Autowired private val tx: TransactionRunner,
    @Autowired private val db: org.jooq.DSLContext,
    @Autowired private val clock: java.time.Clock,
    @Autowired private val audit: AuditWriter,
) : MappingPackSupport(port) {
    private var counter = 0

    @org.junit.jupiter.api.BeforeEach
    fun resetProbe() = MappingPortProbe.reset()

    private fun label() = "2026.${++counter}-${UUID.randomUUID().toString().take(6)}"

    private fun codeOf(response: HttpResponse<String>): String = json(response).get("code").asString()

    private fun accept(
        packId: String,
        entryId: String,
        user: String = USER_B_TOKEN,
    ) = call(
        "POST",
        "$PACKS/$packId/entries/$entryId/source-class-acceptance",
        """{"rationale":"seen","expiresOn":"2099-01-01","entityRef":"$ENTITY"}""",
        user,
    )

    private fun withdraw(
        packId: String,
        entryId: String,
        user: String = USER_B_TOKEN,
        body: String = """{"entityRef":"$ENTITY"}""",
    ) = call("POST", "$PACKS/$packId/entries/$entryId/source-class-acceptance/withdrawal", body, user)

    /** A DRAFT pack with the given SECONDARY entries, each accepted by `user-b`; returns the pack id and its label. */
    private fun accepted(vararg entries: String): Pair<String, String> {
        val label = label()
        val packId = draft(label)
        entries.forEach {
            ok(mapCode(packId, it, "SR", "SECONDARY"), 201)
            ok(accept(packId, it)).get("accepted").asBoolean() shouldBe true
        }
        return packId to label
    }

    private fun withdrawals(label: String) =
        rows(
            TENANT_A,
            "select * from rules.mapping_acceptance_withdrawal where pack_version = '$label' order by entry_id",
        )

    private fun acceptanceRows(
        label: String,
        columns: String,
    ) = rows(TENANT_A, "select $columns from rules.mapping_entry_acceptance where pack_version = '$label'")

    private fun audits(packId: String) =
        rows(
            TENANT_A,
            "select data::text as payload, entity_ref, doc_uuid, subject from rules.outbox where tenant_id = " +
                "'$TENANT_A' and type = '${PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType}' order by seq",
        ).filter {
            mapper.readTree(it["payload"] as String).let { e ->
                e.get("action").asString() == WITHDRAWN && e.get("scope").asString().startsWith("$packId:")
            }
        }

    private fun items(packId: String): List<JsonNode> =
        ok(call("GET", "$PACKS/$packId/entries?entityRef=$ENTITY")).get("items").let { all ->
            (0 until all.size()).map { all.get(it) }
        }

    private fun acceptedIds(packId: String): List<String> =
        items(packId).filter { it.get("accepted").asBoolean() }.map { it.get("entryId").asString() }

    private fun unaccepted(packId: String): Int =
        ok(call("GET", "$PACKS/$packId?entityRef=$ENTITY")).get("unacceptedNonPrimaryCount").asInt()

    private fun refusal(
        response: HttpResponse<String>,
        status: Int,
        code: String,
    ) {
        io.kotest.assertions.withClue(response.body()) {
            response.statusCode() shouldBe status
            codeOf(response) shouldBe code
        }
    }

    private fun directStore(writer: AuditWriter) = JooqMappingPackStore(db, tenants, EngineVersion(null), clock, writer)

    private fun direct(
        writer: AuditWriter,
        packId: String,
        entryId: String,
        acceptedBy: String,
    ): WithdrawalOutcome =
        tenants.bind(TENANT_A, "user-b") {
            tx.inTransaction {
                directStore(writer).withdrawAcceptance(
                    AcceptanceWithdrawal(packId, entryId, acceptedBy, "user-b", java.time.Instant.now()),
                    AcceptanceWithdrawalAudit(WITHDRAWN, "user-b", packId, entryId, java.time.Instant.now()),
                )
            }
        }

    @Test
    fun `INV-AC-28444 the accepting user withdraws, the entry leaves the accepted set, approve gives RUL-007`() {
        val (packId, label) = accepted("S1", "S2")
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        acceptedIds(packId) shouldBe listOf("S1", "S2")
        val answer = ok(withdraw(packId, "S1"))
        answer.get("entryId").asString() shouldBe "S1"
        answer.get("accepted").asBoolean() shouldBe false
        acceptedIds(packId) shouldBe listOf("S2")
        withdrawals(label).map { it["entry_id"] to it["withdrawn_by"] } shouldBe listOf("S1" to "user-b")
        acceptanceRows(label, "entry_id").size shouldBe 2
        refusal(approve(packId), 422, "RUL-007")
    }

    @Test
    fun `INV-AC-28444 the audit entry holds the user ID, the references and the prior acceptance, and no role`() {
        val (packId, label) = accepted("S1")
        audits(packId) shouldBe emptyList()
        ok(withdraw(packId, "S1"))
        val row = audits(packId).single()
        val entry = mapper.readTree(row["payload"] as String)
        entry.get("actor").asString() shouldBe "user-b"
        entry.get("action").asString() shouldBe WITHDRAWN
        entry.get("scope").asString() shouldBe "$packId:S1"
        entry.get("reason").asString() shouldBe "$packId:S1"
        val prior = entry.get("priorState")
        prior.get("acceptedBy").asString() shouldBe "user-b"
        val priorAt = java.time.Instant.parse(prior.get("acceptedAt").asString())
        val storedMicros = acceptanceRows(label, "(extract(epoch from accepted_at) * 1000000)::bigint as micros")
        (priorAt.epochSecond * MICROS + priorAt.nano / NANOS_PER_MICRO).toString() shouldBe
            storedMicros.single()["micros"].toString()
        row["entity_ref"] shouldBe ENTITY
        row["doc_uuid"] shouldBe null
        row["subject"].toString() shouldContain "$packId:S1"
        entry.toString() shouldNotContain "tax.approver"
    }

    @Test
    fun `INV-AC-28444 another user of the tenant who holds the key is refused 403 SRT-004 and nothing changes`() {
        val (packId, _) = accepted("S1")
        val before = snapshot()
        val answer = withdraw(packId, "S1", USER_A_TOKEN)
        refusal(answer, 403, "SRT-004")
        answer.body() shouldNotContain "user-b"
        snapshot() shouldBe before
        audits(packId) shouldBe emptyList()
    }

    @Test
    fun `INV-AC-28444 a pack in APPROVED answers 409 SRT-008 and nothing changes`() {
        val (packId, label) = accepted("S1")
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        ok(approve(packId))
        val before = snapshot()
        refusal(withdraw(packId, "S1"), 409, "SRT-008")
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-28444 a repeat of the withdrawal answers 200, writes no second row and one audit entry in total`() {
        val (packId, label) = accepted("S1")
        ok(withdraw(packId, "S1"))
        val before = snapshot()
        ok(withdraw(packId, "S1")).get("accepted").asBoolean() shouldBe false
        snapshot() shouldBe before
        withdrawals(label).size shouldBe 1
        audits(packId).size shouldBe 1
    }

    @Test
    fun `INV-AC-28444 a withdrawal with no acceptance in force answers 200 and changes nothing`() {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId, "S1", "SR", "SECONDARY"), 201)
        val before = snapshot()
        ok(withdraw(packId, "S1")).get("accepted").asBoolean() shouldBe false
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-28444 an accept after a withdrawal puts the entry back into the accepted set`() {
        val (packId, label) = accepted("S1", "S2")
        ok(withdraw(packId, "S1"))
        acceptedIds(packId) shouldBe listOf("S2")
        ok(accept(packId, "S1")).get("accepted").asBoolean() shouldBe true
        acceptedIds(packId) shouldBe listOf("S1", "S2")
        withdrawals(label).size shouldBe 1
        // and the new acceptance is itself in force: it can be withdrawn again, as a second withdrawal of its own
        ok(withdraw(packId, "S1"))
        withdrawals(label).size shouldBe 2
        audits(packId).size shouldBe 2
    }

    @Test
    fun `INV-AC-28444 the entry list shows the withdrawn entry unaccepted and the unaccepted count one higher`() {
        val (packId, _) = accepted("S1", "S2")
        unaccepted(packId) shouldBe 0
        ok(withdraw(packId, "S1"))
        unaccepted(packId) shouldBe 1
        items(packId).associate { it.get("entryId").asString() to it.get("accepted").asBoolean() } shouldBe
            mapOf("S1" to false, "S2" to true)
        ok(accept(packId, "S1"))
        unaccepted(packId) shouldBe 0
        items(packId).all { it.get("accepted").asBoolean() } shouldBe true
    }

    @Test
    fun `INV-AC-28444 an unexpired acceptance of a replaced entry with another IRAS code is stored anew`() {
        val (packId, label) = accepted("S1")
        val first = acceptanceRows(label, "accepted_at")
        ok(mapCode(packId, "S1", "ZR", "SECONDARY"), 201)
        ok(accept(packId, "S1")).get("accepted").asBoolean() shouldBe true
        val stored = acceptanceRows(label, "accepted_iras_code, accepted_at")
        stored.single()["accepted_iras_code"] shouldBe "ZR"
        stored.single()["accepted_at"] shouldNotBe first.single()["accepted_at"]
        acceptedIds(packId) shouldBe listOf("S1")
    }

    @Test
    fun `INV-AC-28444 the real store records a withdrawal and the controller answers 200, one row each time`() {
        val (packId, label) = accepted("S1", "S2")
        direct(audit, packId, "S1", "user-b") shouldBe WithdrawalOutcome.RECORDED
        withdrawals(label).size shouldBe 1
        direct(audit, packId, "S1", "user-b") shouldBe WithdrawalOutcome.RECORDED
        withdrawals(label).size shouldBe 1
        audits(packId).size shouldBe 1
        ok(withdraw(packId, "S2")).get("accepted").asBoolean() shouldBe false
        withdrawals(label).map { it["entry_id"] } shouldBe listOf("S1", "S2")
    }

    @Test
    fun `INV-AC-28491 the port has no default body and the adapter path no longer answers UNAVAILABLE`() {
        val defaults =
            runCatching { Class.forName("com.dynokore.gst.rules.application.MappingPackStore\$DefaultImpls") }
                .getOrNull()
                ?.declaredMethods
                ?.map { it.name }
                .orEmpty()
        defaults.contains("withdrawAcceptance") shouldBe false
        val (packId, _) = accepted("S1")
        direct(audit, packId, "S1", "user-b") shouldBe WithdrawalOutcome.RECORDED
    }

    @Test
    fun `INV-AC-28444 a store call naming another acceptedBy than the row's answers UNAVAILABLE and changes nothing`() {
        val (packId, _) = accepted("S1")
        val before = snapshot()
        direct(audit, packId, "S1", "user-a") shouldBe WithdrawalOutcome.UNAVAILABLE
        direct(audit, packId, "S9", "user-b") shouldBe WithdrawalOutcome.UNAVAILABLE
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-28444 a failing audit writer leaves no withdrawal row and the accepted flag true`() {
        val (packId, label) = accepted("S1")
        val failing =
            object : AuditWriter {
                override fun record(
                    entry: AuditEntry,
                    context: EventContext,
                ): Envelope = throw AuditWriteFailed(IllegalStateException("down"))
            }
        val before = snapshot()
        shouldThrow<AuditWriteFailed> { direct(failing, packId, "S1", "user-b") }
        snapshot() shouldBe before
        withdrawals(label) shouldBe emptyList()
        acceptedIds(packId) shouldBe listOf("S1")
    }

    @Test
    fun `INV-AC-28444 a permission answer DENY, no entityRef, an unknown pack or entry are refusals`() {
        val (packId, _) = accepted("S1")
        val before = snapshot()
        MappingPortProbe.denyAuthority = true
        refusal(withdraw(packId, "S1"), 403, "SRT-004")
        MappingPortProbe.denyAuthority = false
        refusal(withdraw(packId, "S1", body = "{}"), 403, "SRT-004")
        refusal(withdraw("MAP-none", "S1"), 404, "SRT-005")
        refusal(withdraw(packId, "S9"), 404, "SRT-005")
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-28444 the withdrawal grants are select and insert, its key is unique, update and delete fail`() {
        val (packId, label) = accepted("S1")
        ok(withdraw(packId, "S1"))
        rows(
            TENANT_A,
            "select privilege_type from information_schema.role_table_grants where table_schema = 'rules' and " +
                "table_name = 'mapping_acceptance_withdrawal' and grantee = 'rules_runtime'",
        ).map { it["privilege_type"] }.toSet() shouldBe setOf("SELECT", "INSERT")
        val existing = withdrawals(label).single()
        shouldThrow<Exception> {
            value(
                TENANT_A,
                "insert into rules.mapping_acceptance_withdrawal (tenant_id, pack_type, pack_version, entry_id, " +
                    "accepted_at, withdrawn_by) values (?::uuid, 'MAPPING', ?, 'S1', ?::timestamptz, 'user-b') " +
                    "returning entry_id",
                TENANT_A.toString(),
                label,
                existing["accepted_at"].toString(),
            )
        }
        shouldThrow<Exception> {
            value(TENANT_A, "update rules.mapping_acceptance_withdrawal set withdrawn_by = 'x' returning entry_id")
        }
        shouldThrow<Exception> {
            value(TENANT_A, "delete from rules.mapping_acceptance_withdrawal returning entry_id")
        }
        withdrawals(label).size shouldBe 1
    }

    companion object {
        private const val WITHDRAWN = "MAPPING_ACCEPTANCE_WITHDRAWN"
        private const val MICROS = 1_000_000L
        private const val NANOS_PER_MICRO = 1_000L

        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

/**
 * With only the refusing defaults in place the four commands are refused and every table of the schema is equal
 * before and after; the allowing fakes of [MappingPackBoundaryTest] make the same calls succeed, so the refusal is the
 * default and not a defect of the path (INV-Q-14647 A, INV-Q-14650 A, INV-Q-14651 A, INV-Q-14652 A).
 */
@SpringBootTest(
    classes = [MappingDoubles::class, VersionedBuild::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
class MappingPackDefaultsTest(
    @Autowired private val context: ApplicationContext,
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
) : MappingPackSupport(port) {
    @Test
    fun `the refusing defaults, the replica rate source and the service key holder copy are the beans`() {
        context.getBean(PackActionAuthority::class.java)::class.java shouldBe RefusingPackActionAuthority::class.java
        // INV-T-10700: the decision port is the production adapter over the one access-svc client
        context.getBean(AccessSvcEdge::class.java).client::class.java shouldBe AccessSvcClient::class.java
        // INV-T-16546: with a StructureReplica bean the default is the replica port (RateSourceBlockBoundaryTest)
        context.getBean(RateSourcePort::class.java)::class.java shouldBe ReplicaRateSourcePort::class.java
        // INV-T-16544: the holder copy default is the signing adapter, which answers Unavailable without secrets
        context.getBean(HolderCopyPort::class.java)::class.java shouldBe ServiceKeyHolderCopyWriter::class.java
    }

    @Test
    fun `INV-AC-24949 acceptRateSource is refused with only the default authority and nothing is stored`() {
        val before = snapshot()
        val answer = call("POST", "$RATE_SOURCES/RS-1/acceptance", """{"rationale":"seen","expiresOn":"2099-01-01"}""")
        answer.statusCode() shouldBe 403
        json(answer).get("code").asString() shouldBe "SRT-004"
        snapshot() shouldBe before
    }

    @Test
    fun `draftMappingPack and mapTaxCode are refused with only the defaults and nothing is stored`() {
        val before = snapshot()
        call("POST", PACKS, """{"label":"d-1","entityRef":"$ENTITY"}""").statusCode() shouldBe 403
        val packId = seedPack("df-m")
        val seeded = snapshot()
        val answer =
            call(
                "POST",
                "$PACKS/$packId/entries",
                """{"internalTaxCode":"X","irasCode":"SR",""" +
                    """"sourceClass":"PRIMARY","entityRef":"$ENTITY"}""",
            )
        answer.statusCode() shouldBe 403
        snapshot() shouldBe seeded
        (seeded == before) shouldBe false // the fixture itself changed the tables: the comparison is not vacuous
    }

    @Test
    fun `INV-AC-15988 approvePack and activateMappingPack are refused with only the defaults and nothing is stored`() {
        val submitted = seedPack("df-a", "SUBMITTED")
        val approved = seedPack("df-v", "APPROVED")
        deltaRow(TENANT_A, "df-a", "COMPLETE")
        val before = snapshot()
        approve(submitted).statusCode() shouldBe 403
        activate(approved, "2026-01-01").statusCode() shouldBe 403
        snapshot() shouldBe before
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

/** The triggers, checks, isolation and grants of the mapping pack tables (INV-Q-14648 A, INV-Q-14646 A). */
@SpringBootTest(
    classes = [MappingDoubles::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["service-runtime.idempotency.schema=rules"],
)
class MappingPackSchemaTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
) : MappingPackSupport(port) {
    private val tenantA = TenantId(UUID.randomUUID())
    private val tenantB = TenantId(UUID.randomUUID())
    private val statuses =
        listOf("DRAFT", "SUBMITTED", "APPROVED", "STAGED", "ACKNOWLEDGED", "ARMED", "SUPERSEDED", "ABORTED")
    private val allowed =
        setOf(
            "DRAFT" to "SUBMITTED",
            "SUBMITTED" to "APPROVED",
            "APPROVED" to "ARMED",
            "ARMED" to "SUPERSEDED",
            "ARMED" to "ABORTED",
        )

    private fun registry(
        tenant: TenantId,
        version: String,
        status: String,
        from: String?,
    ) = value(
        tenant,
        "insert into rules.pack_registry (id, tenant_id, pack_id, pack_type, pack_version, layer, status, " +
            "effective_from, min_engine_version, registered_by, entity_ref) " +
            "values (?::uuid, ?::uuid, ?, 'MAPPING', ?, 'TENANT_MAPPING', ?, ?::date, '1.0.0', " +
            "'tenancy-probe', '$ENTITY') returning id",
        UUID.randomUUID().toString(),
        tenant.toString(),
        "MAP-$version",
        version,
        status,
        from,
    )

    private fun status(
        tenant: TenantId,
        version: String,
        to: String,
    ) = value(tenant, "update rules.pack_registry set status = '$to' where pack_version = ? returning id", version)

    @Test
    fun `a tenant mapping row moves only along the allowed pairs and every other of the 56 pairs is refused`() {
        var n = 0
        for (from in statuses) {
            for (to in statuses.filter { it != from }) {
                val version = "mv-${n++}"
                registry(tenantA, version, from, "2026-01-01")
                if (from to to in allowed) {
                    val current = "select id from rules.pack_registry where pack_version = ?"
                    status(tenantA, version, to) shouldBe value(tenantA, current, version)
                } else {
                    shouldThrow<Exception> { status(tenantA, version, to) }
                    val stored = "select status from rules.pack_registry where pack_version = ?"
                    value(tenantA, stored, version) shouldBe from
                }
            }
        }
        n shouldBe 56
    }

    private fun withEntityRef(
        version: String,
        entityRef: String?,
    ) = value(
        tenantA,
        "insert into rules.pack_registry (id, tenant_id, pack_id, pack_type, pack_version, layer, status, " +
            "min_engine_version, registered_by, entity_ref) values (?::uuid, ?::uuid, ?, 'MAPPING', ?, " +
            "'TENANT_MAPPING', 'DRAFT', '1.0.0', 'tenancy-probe', ?) returning id",
        UUID.randomUUID().toString(),
        tenantA.toString(),
        "ER-$version",
        version,
        entityRef,
    )

    @Test
    fun `entity_ref of a MAPPING row is refused as a database error when null`() {
        shouldThrow<Exception> { withEntityRef("er-null", null) }
    }

    @Test
    fun `entity_ref of a MAPPING row is refused as a database error when blank`() {
        shouldThrow<Exception> { withEntityRef("er-blank", "  ") }
    }

    @Test
    fun `entity_ref of a MAPPING row is refused as a database error with 65 characters`() {
        shouldThrow<Exception> { withEntityRef("er-65", "e".repeat(65)) }
    }

    @Test
    fun `entity_ref of a MAPPING row is accepted with 64 characters`() {
        withEntityRef("er-64", "e".repeat(64)) shouldNotBe null
    }

    @Test
    fun `entity_ref of a regulatory row is accepted with null`() {
        value(
            TenantId.PLATFORM,
            "select rules.register_platform_pack(?::uuid, 'p', 'SCOPE', 'er-reg', 'ARMED', " +
                "'2026-01-01'::date, null, '1.0.0', null)",
            UUID.randomUUID().toString(),
        ) shouldNotBe null
        value(tenantA, "select entity_ref from rules.pack_registry where pack_version = 'er-reg'") shouldBe null
    }

    @Test
    fun `effective_from null is refused for status ARMED and accepted for DRAFT`() {
        registry(tenantA, "nf-draft", "DRAFT", null)
        shouldThrow<Exception> { registry(tenantA, "nf-armed", "ARMED", null) }
    }

    private fun entry(
        tenant: TenantId,
        version: String,
        entry: String,
    ) = value(
        tenant,
        "insert into rules.pack_entry_source (id, tenant_id, pack_type, pack_version, entry_id, source_class, " +
            "internal_tax_code, iras_code) values (?::uuid, ?::uuid, 'MAPPING', ?, ?, 'PRIMARY', ?, 'SR') returning id",
        UUID.randomUUID().toString(),
        tenant.toString(),
        version,
        entry,
        entry,
    )

    private fun change(set: String) =
        value(
            tenantA,
            "update rules.pack_entry_source set $set where pack_version = 'lk-1' and entry_id = 'E1' returning id",
        )

    private fun classedEntry(
        version: String,
        entry: String,
        sourceClass: String,
    ) = value(
        tenantA,
        "insert into rules.pack_entry_source (id, tenant_id, pack_type, pack_version, entry_id, source_class, " +
            "internal_tax_code, iras_code) values (?::uuid, ?::uuid, 'MAPPING', ?, ?, $sourceClass, ?, 'SR') " +
            "returning id",
        UUID.randomUUID().toString(),
        tenantA.toString(),
        version,
        entry,
        entry,
    )

    private fun entryCount() =
        value(tenantA, "select count(*) from rules.pack_entry_source where tenant_id = ?::uuid", tenantA.toString())

    @Test
    fun `INV-AC-15993 an entry with no source class or the lower-case class secondary is refused by the database`() {
        registry(tenantA, "sc-1", "DRAFT", "2026-01-01")
        val before = entryCount()
        shouldThrow<Exception> { classedEntry("sc-1", "NULLCLASS", "null") }
        entryCount() shouldBe before
        shouldThrow<Exception> { classedEntry("sc-1", "LOWER", "'secondary'") }
        entryCount() shouldBe before
        // the look-alike with a valid class is stored, so the refusal above is specific to the class
        classedEntry("sc-1", "OK", "'PRIMARY'") shouldNotBe null
        entryCount() shouldBe (before as Long) + 1L
    }

    @Test
    fun `the entries of a SUBMITTED pack change only in accepted and those of an APPROVED pack not at all`() {
        registry(tenantA, "lk-1", "DRAFT", "2026-01-01")
        entry(tenantA, "lk-1", "E1")
        change("iras_code = 'ZR'")
        status(tenantA, "lk-1", "SUBMITTED")
        change("accepted = true")
        shouldThrow<Exception> { change("iras_code = 'SR'") }
        shouldThrow<Exception> { change("source_class = 'INFERRED'") }
        shouldThrow<Exception> { entry(tenantA, "lk-1", "E2") }
        status(tenantA, "lk-1", "APPROVED")
        shouldThrow<Exception> { change("accepted = false") }
        shouldThrow<Exception> { entry(tenantA, "lk-1", "E3") }
    }

    @Test
    fun `a COMPLETE dry-run delta is never updated, a RUNNING one completes, and the state and counts agree`() {
        val complete = deltaRow(tenantA, "d-1", "COMPLETE")
        shouldThrow<Exception> {
            value(tenantA, "update rules.dry_run_delta set changed_count = 4 where id = ?::uuid returning id", complete)
        }
        val running = deltaRow(tenantA, "d-2", "RUNNING")
        value(
            tenantA,
            "update rules.dry_run_delta set state = 'COMPLETE', completed_at = clock_timestamp(), changed_count = 1 " +
                "where id = ?::uuid returning id",
            running,
        ).toString() shouldBe running
        shouldThrow<Exception> {
            value(
                tenantA,
                "insert into rules.dry_run_delta (id, tenant_id, pack_type, pack_version, state, started_by) " +
                    "values (?::uuid, ?::uuid, 'MAPPING', 'd-3', 'COMPLETE', 'user-a') returning id",
                UUID.randomUUID().toString(),
                tenantA.toString(),
            )
        }
        deltaRow(tenantA, "d-4", "SAMPLE_UNAVAILABLE")
    }

    @Test
    fun `a second tenant sees none of the new rows and cannot insert a row for the first`() {
        val delta = deltaRow(tenantA, "iso-1", "COMPLETE")
        value(tenantA, "select count(*) from rules.dry_run_delta where id = ?::uuid", delta) shouldBe 1L
        value(tenantB, "select count(*) from rules.dry_run_delta where id = ?::uuid", delta) shouldBe 0L
        shouldThrow<Exception> {
            value(
                tenantB,
                "insert into rules.dry_run_delta (id, tenant_id, pack_type, pack_version, state, started_by) " +
                    "values (?::uuid, ?::uuid, 'MAPPING', 'iso-3', 'RUNNING', 'user-a') returning id",
                UUID.randomUUID().toString(),
                tenantA.toString(),
            )
        }
        deltaRow(tenantB, "iso-2", "COMPLETE") // the same call for its own tenant works: the refusal is specific
    }

    private fun columnsOf(table: String): Set<String> =
        rows(
            tenantA,
            "select column_name from information_schema.columns where table_schema = 'rules' and table_name = '$table'",
        ).map { it["column_name"] as String }.toSet()

    @Test
    fun `the mapping pack tables have their columns`() {
        columnsOf("mapping_entry_acceptance") shouldBe
            setOf(
                "tenant_id",
                "pack_type",
                "pack_version",
                "entry_id",
                "rationale",
                "expires_on",
                "accepted_by",
                "accepted_at",
                "accepted_iras_code",
                "accepted_source_class",
            )
        columnsOf("mapping_pack_approval") shouldBe
            setOf(
                "tenant_id",
                "pack_type",
                "pack_version",
                "approved_by",
                "approved_at",
                "dry_run_delta_id",
                "sole_operator",
                "sole_operator_ack_ref",
                "option_key",
                "outstanding_client_acknowledgement",
                "outstanding_client_approval",
            )
    }

    @Test
    fun `the dry-run delta table has its columns`() {
        columnsOf("dry_run_delta") shouldBe
            setOf(
                "id",
                "tenant_id",
                "pack_type",
                "pack_version",
                "state",
                "started_by",
                "started_at",
                "completed_at",
                "changed_count",
                "unavailable_reason",
                "first_version",
            )
    }

    private fun grants(table: String): Set<String> =
        rows(
            tenantA,
            "select privilege_type as p from information_schema.role_table_grants " +
                "where table_schema = 'rules' and table_name = '$table' and grantee = 'rules_runtime'",
        ).map { it["p"] as String }.toSet()

    @Test
    fun `the grants of the runtime login on the new tables are the answer's set and PUBLIC has none`() {
        grants("mapping_pack_approval") shouldBe setOf("SELECT", "INSERT")
        grants("dry_run_delta") shouldBe setOf("SELECT", "INSERT", "UPDATE")
        grants("mapping_entry_acceptance") shouldBe setOf("SELECT", "INSERT", "UPDATE")
        rows(
            tenantA,
            "select table_name from information_schema.role_table_grants where table_schema = 'rules' " +
                "and table_name in ('dry_run_delta', 'mapping_entry_acceptance', 'mapping_pack_approval') " +
                "and grantee = 'PUBLIC'",
        ) shouldBe emptyList()
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = PostgresRules.register(registry)
    }
}

private const val MINUTE = 16

@SpringBootTest(
    classes =
        [MappingDoubles::class, MappingAllowingPortsWithoutBuild::class, BlankBuild::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        [
            "service-runtime.idempotency.schema=rules",
            "service-runtime.workload-identity.callers[0].service=$CONSOLE",
            "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        ],
)
class MappingPackBlankVersionTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
) : MappingPackSupport(port) {
    @Test
    fun `a blank build version refuses the activation with 503 SRT-013 and stores nothing`() = refusedActivation()

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

@SpringBootTest(
    classes =
        [
            MappingDoubles::class,
            MappingAllowingPortsWithoutBuild::class,
            UnspecifiedBuild::class,
            RulesApplication::class,
        ],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        [
            "service-runtime.idempotency.schema=rules",
            "service-runtime.workload-identity.callers[0].service=$CONSOLE",
            "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        ],
)
class MappingPackUnspecifiedVersionTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
) : MappingPackSupport(port) {
    @Test
    fun `the Gradle placeholder unspecified refuses the activation with 503 SRT-013 and stores nothing`() =
        refusedActivation()

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

@SpringBootTest(
    classes = [MappingDoubles::class, MappingAllowingPortsWithoutBuild::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.info.ProjectInfoAutoConfiguration",
    ],
)
class MappingPackNoBuildInfoTest(
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
    @Autowired private val context: ApplicationContext,
) : MappingPackSupport(port) {
    @Test
    fun `no BuildProperties bean refuses the activation with 503 SRT-013 and stores nothing`() {
        context.getBeansOfType(BuildProperties::class.java).isEmpty() shouldBe true
        refusedActivation()
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

private const val RA_USER_PREFIX = "Bearer ra-user-"
private const val RATIONALE_LIMIT = 500
private const val RA_SCOPE_INSERT_PACK =
    "insert into rules.pack_registry (id, tenant_id, pack_id, pack_type, pack_version, layer, status, " +
        "effective_from, min_engine_version, registered_by) values (?::uuid, ?::uuid, ?, 'SCOPE', ?, " +
        "'TENANT_MAPPING', 'ARMED', '2020-01-01'::date, '1.0.0', 'tenancy-probe') returning id"
private const val RA_SCOPE_INSERT_ARTEFACT =
    "insert into rules.pack_artefact (id, pack_id, pack_type, pack_version, tenant_id, effective_from, " +
        "min_engine_version, manifest, checksums, signature, contents, trusted_anchor, registered_by) " +
        "values (?::uuid, ?, 'SCOPE', ?, ?::uuid, '2020-01-01'::date, '1.0.0', '{}'::jsonb, '{}'::jsonb, ?, " +
        "?::jsonb, 'anchor', 'tenancy-probe') returning id"

/** What the tenant-scope authority of the acceptance tests was asked, and its switch (probe only). */
object RateAuthorityProbe {
    val tenantAsks = CopyOnWriteArrayList<Triple<String, TenantId, String>>()

    @Volatile var denyTenant = false

    fun reset() {
        tenantAsks.clear()
        denyTenant = false
    }
}

/**
 * The end user is the user and tenant the token names, so every test owns a tenant. The authority is an object that
 * overrides `holdsTenant` (a lambda keeps the refusing default). The `RateSourcePort` is not a double: the bean of the
 * context, with its acceptance store, is under test.
 */
@TestConfiguration(proxyBeanMethods = false)
class RateSourceAcceptanceDoubles {
    @Bean
    fun raEndUserPrincipalResolver(): EndUserPrincipalResolver =
        EndUserPrincipalResolver { authorization ->
            val rest = authorization?.takeIf { it.startsWith(RA_USER_PREFIX) }?.removePrefix(RA_USER_PREFIX)
            rest?.split(":")?.takeIf { it.size == 2 }?.let { EndUserPrincipal(it[0], TenantId.of(it[1]), emptySet()) }
        }

    @Bean
    fun raWorkloadTokenVerifier(): WorkloadTokenVerifier =
        WorkloadTokenVerifier { token: WorkloadToken? ->
            val value = token?.value
            if (value != null && value.startsWith("wl-")) {
                WorkloadVerification.Verified("subject-of-" + value.removePrefix("wl-"))
            } else {
                WorkloadVerification.Refused("no test token")
            }
        }

    @Bean
    fun packActionAuthority(): PackActionAuthority =
        object : PackActionAuthority {
            override fun holds(
                actor: String,
                entityRef: String,
                permission: String,
            ): Boolean = true

            override fun holdsTenant(
                actor: String,
                tenant: TenantId,
                permission: String,
            ): Boolean {
                RateAuthorityProbe.tenantAsks.add(Triple(actor, tenant, permission))
                return !RateAuthorityProbe.denyTenant && permission == "mapping-pack.approve"
            }
        }

    @Bean
    fun packApprovalDecisionPort(): PackApprovalDecisionPort =
        PackApprovalDecisionPort { PackApprovalDecision.Allow(false, null, "OPTION-1", emptySet()) }

    @Bean
    fun holderCopyPort(): HolderCopyPort = HolderCopyPort { HolderCopyResult.Written }
}

/** The requests, fixtures and audit reads of [RateSourceAcceptanceBoundaryTest]. */
open class RateSourceAcceptanceSupport(
    private val replica: StructureReplica,
    protected val clock: java.time.Clock,
    protected val context: ApplicationContext,
    port: Int,
) : MappingPackSupport(port) {
    protected val tenant = newTenant()
    protected val today get() = LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC)

    @org.junit.jupiter.api.BeforeEach
    fun arrange() {
        RateAuthorityProbe.reset()
        replica.onSnapshotComplete(1)
    }

    protected fun newTenant() = TenantId(UUID.randomUUID())

    protected fun user(
        who: String,
        of: TenantId = tenant,
    ) = "$RA_USER_PREFIX$who:$of"

    protected fun scopePack(
        vararg sources: Pair<String, String>,
        of: TenantId = tenant,
    ) {
        val version = "ra-${UUID.randomUUID().toString().take(8)}"
        val packId = "ra-scope-$version"
        val list =
            sources.joinToString(",") {
                """{"sourceId":"${it.first}","name":"n","bases":["b"],"sourceClass":"${it.second}",""" +
                    """"sourceReference":"invented"}"""
            }
        value(of, RA_SCOPE_INSERT_PACK, UUID.randomUUID().toString(), of.toString(), packId, version)
        value(
            of,
            RA_SCOPE_INSERT_ARTEFACT,
            UUID.randomUUID().toString(),
            packId,
            version,
            of.toString(),
            byteArrayOf(1),
            """{"exchangeRateSources":[$list]}""",
        )
    }

    protected fun elect(source: String) =
        replica.accept(
            EntityProfileChanged(
                tenant,
                "ra-entity",
                StructureNode(
                    StructureNodeKind.ENTITY,
                    null,
                    false,
                    "E",
                    "ra-entity",
                    listOf(ProfileEntry("exchangeRateSource", source, LocalDate.of(2026, 1, 1))),
                    1,
                ),
            ),
        )

    protected fun submitted(): Pair<String, String> {
        val version = "ra-v-${UUID.randomUUID().toString().take(8)}"
        val packId = seedPack(version, "SUBMITTED", tenant)
        deltaRow(tenant, version, "COMPLETE")
        return packId to version
    }

    protected fun approveOwn(packId: String) = approve(packId, user("user-b"))

    protected fun body(
        rationale: String = "seen",
        expiresOn: LocalDate = today.plusDays(1),
    ) = """{"rationale":"$rationale","expiresOn":"$expiresOn"}"""

    protected fun acceptSource(
        sourceId: String,
        body: String = body(),
        by: String = "user-c",
        of: TenantId = tenant,
        workload: String = CONSOLE,
    ) = call("POST", "$RATE_SOURCES/$sourceId/acceptance", body, user(by, of), workloadToken(workload))

    protected fun stored(of: TenantId = tenant) =
        rows(of, "select * from rules.rate_source_acceptance order by source_id")

    protected fun assertBlocked(
        packId: String,
        sourceId: String,
    ) {
        val answer = approveOwn(packId)
        io.kotest.assertions.withClue(answer.body()) {
            answer.statusCode() shouldBe 422
            json(answer).get("code").asString() shouldBe "RUL-007"
            json(answer).get("detail").asString() shouldBe "entries: $sourceId"
        }
    }

    /** The audit entries of the tenant in the outbox, oldest first. */
    protected fun auditRows() =
        rows(
            tenant,
            "select data::text as payload, tenant_id::text as tenant_ref, entity_ref, doc_uuid, subject, " +
                "correlation_id, causation_id from rules.outbox where tenant_id = '$tenant' and type = " +
                "'${PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType}' order by seq",
        )

    /** The entry of [row], compared field by field; returns its prior state. */
    protected fun assertEntry(
        row: Map<String, Any?>,
        actor: String,
        reason: String,
    ): JsonNode {
        val entry = mapper.readTree(row["payload"] as String)
        entry.get("actor").asString() shouldBe actor
        entry.get("action").asString() shouldBe "acceptRateSource"
        entry.get("scope").asString() shouldBe "S1"
        entry.get("reason").asString() shouldBe reason
        row["tenant_ref"] shouldBe tenant.toString()
        row["entity_ref"] shouldBe EntityRef.TENANT_WIDE.value
        row["doc_uuid"] shouldBe null
        row["subject"].toString() shouldContain "S1"
        (row["correlation_id"] as String).isNotBlank() shouldBe true
        (row["causation_id"] as String).isNotBlank() shouldBe true
        return entry.get("priorState")
    }

    /** The prior state holds exactly the four members, each equal to the value given. */
    protected fun assertPriorState(
        priorState: JsonNode,
        rationale: String,
        expiresOn: LocalDate,
        acceptedBy: String,
        acceptedAt: String,
    ) {
        assertSameJson(
            priorState,
            mapper
                .createObjectNode()
                .put("rationale", rationale)
                .put("expiresOn", expiresOn.toString())
                .put("acceptedBy", acceptedBy)
                .put("acceptedAt", acceptedAt),
        )
    }

    /** Node equality, names included; `shouldBe` on a node compares only its child values, as an iterable. */
    protected fun assertSameJson(
        actual: JsonNode,
        expected: JsonNode,
    ) = io.kotest.assertions.withClue("expected $expected but was $actual") { (actual == expected) shouldBe true }

    protected fun instantOf(text: String) =
        java.time.OffsetDateTime
            .parse(text)
            .toInstant()
            .toString()

    protected fun acceptanceOf(
        rationale: String,
        by: String,
    ) = RateSourceAcceptance(tenant, "S1", rationale, today.plusDays(1), by)

    protected fun <T> inOwnTransaction(block: () -> T): T =
        context.getBean(TenantContext::class.java).bind(tenant, "rate-source-test") {
            context.getBean(TransactionRunner::class.java).inTransaction { block() }
        }

    protected fun awaitLockWait(call: CompletableFuture<*>) {
        val deadline = System.nanoTime() + WAIT_NANOS

        fun waiting() =
            (
                value(
                    tenant,
                    "select count(*) from pg_stat_activity where wait_event_type = 'Lock' " +
                        "and query ilike '%rate_source_acceptance%'",
                ) as Number
            ).toInt() > 0
        while (System.nanoTime() < deadline && !call.isDone && !waiting()) Thread.sleep(POLL_MILLIS)
        check(waiting()) { "the second call never waited on the uncommitted row" }
    }
}

/**
 * `acceptRateSource` through the wired service on real PostgreSQL, and its effect on the rate-source block of
 * `approvePack` (INV-T-24951; INV-REQ-504, INV-AC-24949). Its context is closed after the class: a cached context
 * keeps its connection pool open on the PostgreSQL the test JVM shares, which has a fixed number of connection slots.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [RateSourceAcceptanceDoubles::class, VersionedBuild::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
class RateSourceAcceptanceBoundaryTest(
    @Autowired replica: StructureReplica,
    @Autowired clock: java.time.Clock,
    @Autowired context: ApplicationContext,
    @org.springframework.boot.test.web.server.LocalServerPort port: Int,
) : RateSourceAcceptanceSupport(replica, clock, context, port) {
    private val db get() = context.getBean(org.jooq.DSLContext::class.java)
    private val acceptanceStore get() = context.getBean(JooqRateSourceAcceptanceStore::class.java)

    @Test
    fun `a first acceptance writes one audit entry and a repeat one more with the replaced values`() {
        scopePack("S1" to "INFERRED")
        auditRows() shouldBe emptyList()
        val first = ok(acceptSource("S1", body(rationale = "first")))
        val firstEntries = auditRows()
        firstEntries.size shouldBe 1
        assertSameJson(assertEntry(firstEntries.single(), "user-c", "first"), mapper.createObjectNode())

        ok(acceptSource("S1", body(rationale = "second", expiresOn = today.plusDays(30)), by = "user-d"))
        val entries = auditRows()
        entries.size shouldBe 2
        entries.first() shouldBe firstEntries.single()
        assertPriorState(
            assertEntry(entries.last(), "user-d", "second"),
            "first",
            today.plusDays(1),
            "user-c",
            instantOf(first.get("acceptedAt").asString()),
        )
    }

    @Test
    fun `a refused acceptance writes no audit entry`() {
        fun refused(
            status: Int,
            answer: () -> HttpResponse<String>,
        ) {
            val response = answer()
            io.kotest.assertions.withClue(response.body()) { response.statusCode() shouldBe status }
            auditRows() shouldBe emptyList()
        }

        refused(503) { acceptSource("S1") }
        scopePack("S1" to "INFERRED")
        refused(400) { acceptSource("S1", body(expiresOn = today)) }
        refused(404) { acceptSource("S10") }
        RateAuthorityProbe.denyTenant = true
        refused(403) { acceptSource("S1") }
        stored() shouldBe emptyList()
    }

    @Test
    fun `a failing audit writer leaves no new row and leaves the earlier row unchanged`() {
        val writer =
            object : AuditWriter {
                override fun record(
                    entry: AuditEntry,
                    context: EventContext,
                ): Envelope = throw AuditWriteFailed(IllegalStateException("down"))
            }
        val failing = JooqRateSourceAcceptanceStore(db, clock, writer)
        shouldThrow<AuditWriteFailed> { inOwnTransaction { failing.replace(acceptanceOf("first", "user-c")) } }
        stored() shouldBe emptyList()
        auditRows() shouldBe emptyList()

        inOwnTransaction { acceptanceStore.replace(acceptanceOf("kept", "user-c")) }
        val earlier = stored()
        earlier.size shouldBe 1
        val entries = auditRows()
        entries.size shouldBe 1
        shouldThrow<AuditWriteFailed> { inOwnTransaction { failing.replace(acceptanceOf("lost", "user-d")) } }
        stored() shouldBe earlier
        auditRows() shouldBe entries
    }

    @Test
    fun `of two first calls at once the second waits for the first and records its values as the prior state`() {
        val written = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstAcceptedAt = AtomicReference<String>()
        val first =
            CompletableFuture.supplyAsync {
                inOwnTransaction {
                    acceptanceStore.replace(acceptanceOf("first", "user-c"))
                    firstAcceptedAt.set(acceptanceStore.acceptedAt(tenant, "S1").toInstant().toString())
                    written.countDown()
                    check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the first call was never released" }
                }
            }
        val second: CompletableFuture<Unit>
        try {
            check(written.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the first call never wrote" }
            second =
                CompletableFuture.supplyAsync {
                    inOwnTransaction { acceptanceStore.replace(acceptanceOf("second", "user-d")) }
                }
            awaitLockWait(second)
            second.isDone shouldBe false
            stored() shouldBe emptyList()
        } finally {
            release.countDown()
        }
        first.get(WAIT_SECONDS, TimeUnit.SECONDS)
        second.get(WAIT_SECONDS, TimeUnit.SECONDS)
        stored().single()["rationale"] shouldBe "second"
        val entries = auditRows()
        entries.size shouldBe 2
        assertSameJson(assertEntry(entries.first(), "user-c", "first"), mapper.createObjectNode())
        assertPriorState(
            assertEntry(entries.last(), "user-d", "second"),
            "first",
            today.plusDays(1),
            "user-c",
            firstAcceptedAt.get(),
        )
    }

    /** Takes only the row lock, so a second call's insert does not wait; replaces the row once released. */
    private fun lockThenReplace(
        locked: CountDownLatch,
        release: CountDownLatch,
        acceptedAt: AtomicReference<String>,
    ): CompletableFuture<Unit> =
        CompletableFuture.supplyAsync {
            inOwnTransaction {
                db
                    .selectFrom(RATE_SOURCE_ACCEPTANCE)
                    .forUpdate()
                    .fetch()
                    .size shouldBe 1
                locked.countDown()
                check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the first call was never released" }
                acceptanceStore.replace(acceptanceOf("first", "user-d"))
                acceptedAt.set(acceptanceStore.acceptedAt(tenant, "S1").toInstant().toString())
            }
        }

    @Test
    fun `over a stored row the second call waits for the row lock and records the values it replaces`() {
        scopePack("S1" to "INFERRED")
        inOwnTransaction { acceptanceStore.replace(acceptanceOf("kept", "user-c")) }
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstAcceptedAt = AtomicReference<String>()
        val first = lockThenReplace(locked, release, firstAcceptedAt)
        val second: CompletableFuture<Unit>
        try {
            if (!locked.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                // surfaces the failure of the first call, if it ended with one
                first.getNow(Unit)
                error("the first call never locked the row")
            }
            second =
                CompletableFuture.supplyAsync {
                    inOwnTransaction { acceptanceStore.replace(acceptanceOf("second", "user-e")) }
                }
            awaitLockWait(second)
            second.isDone shouldBe false
        } finally {
            release.countDown()
        }
        first.get(WAIT_SECONDS, TimeUnit.SECONDS)
        second.get(WAIT_SECONDS, TimeUnit.SECONDS)
        stored().single()["rationale"] shouldBe "second"
        val entries = auditRows()
        entries.size shouldBe 3
        assertPriorState(
            assertEntry(entries.last(), "user-e", "second"),
            "first",
            today.plusDays(1),
            "user-d",
            firstAcceptedAt.get(),
        )
    }

    @Test
    fun `INV-AC-24949 an accepted source stops blocking approvePack and the row names the accepting user`() {
        scopePack("S1" to "INFERRED", "S2" to "INFERRED")
        elect("S1")
        val (packId, _) = submitted()
        assertBlocked(packId, "S1")
        val expiresOn = today.plusDays(1)
        // a body member that names another user is not read: the accepting user is the authenticated one
        val request = """{"rationale":"checked","expiresOn":"$expiresOn","acceptedBy":"mallory"}"""
        val answer = ok(acceptSource("S1", request))
        answer.get("sourceId").asString() shouldBe "S1"
        answer.get("rationale").asString() shouldBe "checked"
        answer.get("expiresOn").asString() shouldBe expiresOn.toString()
        answer.get("acceptedBy").asString() shouldBe "user-c"
        val row = stored().single()
        row["accepted_by"] shouldBe "user-c"
        row["source_id"] shouldBe "S1"
        row["rationale"] shouldBe "checked"
        row["expires_on"].toString() shouldBe expiresOn.toString()
        value(
            tenant,
            "select accepted_at = ?::timestamptz from rules.rate_source_acceptance",
            answer.get("acceptedAt").asString(),
        ) shouldBe true
        RateAuthorityProbe.tenantAsks.toList() shouldBe listOf(Triple("user-c", tenant, "mapping-pack.approve"))
        ok(approveOwn(packId)).get("status").asString() shouldBe "APPROVED"
    }

    @Test
    fun `INV-AC-24949 an acceptance of the other source leaves approvePack blocked`() {
        scopePack("S1" to "INFERRED", "S2" to "INFERRED")
        elect("S1")
        ok(acceptSource("S2"))
        assertBlocked(submitted().first, "S1")
    }

    @Test
    fun `INV-AC-24949 a bad rationale or an expiry that is not after today is refused and nothing is stored`() {
        scopePack("S1" to "INFERRED")
        val before = snapshot()
        listOf(
            body(rationale = "y".repeat(RATIONALE_LIMIT + 1)),
            body(rationale = "   "),
            body(rationale = ""),
            body(expiresOn = today),
            body(expiresOn = today.minusDays(1)),
        ).forEach {
            val answer = acceptSource("S1", it)
            io.kotest.assertions.withClue(it) {
                answer.statusCode() shouldBe 400
                json(answer).get("code").asString() shouldBe "SRT-001"
            }
        }
        stored() shouldBe emptyList()
        snapshot() shouldBe before
        // look-alike that must pass: the longest rationale and the first day after today
        ok(acceptSource("S1", body(rationale = "y".repeat(RATIONALE_LIMIT))))
        stored().size shouldBe 1
    }

    @Test
    fun `INV-AC-24949 a caller without mapping-pack approve is refused 403 and nothing is stored`() {
        scopePack("S1" to "INFERRED")
        RateAuthorityProbe.denyTenant = true
        val answer = acceptSource("S1")
        answer.statusCode() shouldBe 403
        json(answer).get("code").asString() shouldBe "SRT-004"
        stored() shouldBe emptyList()
        RateAuthorityProbe.tenantAsks.toList() shouldBe listOf(Triple("user-c", tenant, "mapping-pack.approve"))
    }

    @Test
    fun `a caller outside the sync edge is refused 403 SRT-004 and nothing is stored`() {
        scopePack("S1" to "INFERRED")
        val answer = acceptSource("S1", workload = "$CONSOLE$ALT")
        answer.statusCode() shouldBe 403
        json(answer).get("code").asString() shouldBe "SRT-004"
        stored() shouldBe emptyList()
        RateAuthorityProbe.tenantAsks.toList() shouldBe emptyList()
    }

    @Test
    fun `a source that is unknown or not INFERRED is 404 with its own detail, unlike a missing mapping entry`() {
        scopePack("S1" to "INFERRED", "P1" to "PRIMARY")
        listOf("P1", "S10", "s1").forEach { id ->
            val answer = acceptSource(id)
            answer.statusCode() shouldBe 404
            json(answer).get("code").asString() shouldBe "SRT-005"
            json(answer).get("detail").asString() shouldBe "no such inferred rate source: $id"
        }
        stored() shouldBe emptyList()
        val packId = seedPack("ra-e-${UUID.randomUUID().toString().take(8)}", "DRAFT", tenant)
        val entry =
            call(
                "POST",
                "$PACKS/$packId/entries/S10/source-class-acceptance",
                """{"rationale":"seen","expiresOn":"2099-01-01","entityRef":"$ENTITY"}""",
                user("user-c"),
            )
        entry.statusCode() shouldBe 404
        json(entry).get("code").asString() shouldBe "SRT-005"
        json(entry).get("detail").asString() shouldBe "no such entry: S10"
    }

    @Test
    fun `without a scope pack in force the acceptance is 503 and nothing is stored`() {
        val answer = acceptSource("S1")
        answer.statusCode() shouldBe 503
        json(answer).get("code").asString() shouldBe "SRT-013"
        stored() shouldBe emptyList()
    }

    @Test
    fun `a repeat for the same tenant and source replaces the row`() {
        scopePack("S1" to "INFERRED")
        ok(acceptSource("S1", body(rationale = "first")))
        val later = today.plusDays(30)
        ok(acceptSource("S1", body(rationale = "second", expiresOn = later), by = "user-d"))
        val row = stored().single()
        row["rationale"] shouldBe "second"
        row["expires_on"].toString() shouldBe later.toString()
        row["accepted_by"] shouldBe "user-d"
    }

    @Test
    fun `a tenant session reads no row of another tenant`() {
        val foreign = newTenant()
        scopePack("S1" to "INFERRED", of = foreign)
        ok(acceptSource("S1", of = foreign))
        val ofForeign = "select count(*) from rules.rate_source_acceptance where tenant_id = '$foreign'"
        value(foreign, ofForeign) shouldBe 1L
        value(tenant, ofForeign) shouldBe 0L
        stored() shouldBe emptyList()
    }

    @Test
    fun `the acceptance of a mapping-pack entry with the same text id does not clear the source`() {
        // the seeded pack holds the entry STD; the scope pack lists a rate source of the same text id
        scopePack("STD" to "INFERRED")
        elect("STD")
        val (packId, version) = submitted()
        value(
            tenant,
            "insert into rules.mapping_entry_acceptance (tenant_id, pack_type, pack_version, entry_id, rationale, " +
                "expires_on, accepted_by, accepted_iras_code, accepted_source_class) values (?::uuid, 'MAPPING', ?, " +
                "'STD', 'seen', '2099-01-01', 'user-c', 'SR', 'PRIMARY') returning entry_id",
            tenant.toString(),
            version,
        )
        assertBlocked(packId, "STD")
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}

@TestConfiguration(proxyBeanMethods = false)
class BlankBuild {
    @Bean
    fun buildProperties(): BuildProperties = buildPropertiesOf("  ")
}

@TestConfiguration(proxyBeanMethods = false)
class UnspecifiedBuild {
    @Bean
    fun buildProperties(): BuildProperties = buildPropertiesOf("unspecified")
}

/** A usable build version, so that the refusing defaults (and not the engine version) decide the answer. */
@TestConfiguration(proxyBeanMethods = false)
class VersionedBuild {
    @Bean
    fun buildProperties(): BuildProperties = buildPropertiesOf(ENGINE_VERSION)
}
