package com.dynokore.gst.transport.bootstrap

import com.dynokore.gst.transport.adapters.TransportDb
import com.dynokore.gst.transport.adapters.http.RouteCaller
import com.dynokore.gst.transport.adapters.persistence.jooq.tables.ApCredentialRotation.Companion.AP_CREDENTIAL_ROTATION
import com.dynokore.gst.transport.adapters.persistence.jooq.tables.ApCredentialState.Companion.AP_CREDENTIAL_STATE
import com.dynokore.gst.transport.application.ApProbe
import com.dynokore.gst.transport.application.ConnectionState
import com.dynokore.gst.transport.application.ConnectionStatusEvents
import com.dynokore.gst.transport.application.ProbeOutcome
import com.dynokore.gst.transport.application.TestClass
import com.dynokore.gst.transport.domain.AdapterId
import com.dynokore.gst.transport.domain.TenantRef
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.auditlog.OutboxAuditWriter
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.serviceruntime.identity.WorkloadToken
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.Grant
import com.dynokore.platform.serviceruntime.replica.ScopeLevel
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val AUDIT_BFF_SUBJECT = "system:serviceaccount:platform:console-bff"
private const val AUDIT_BFF_TOKEN = "W-bff"
private const val AUDIT_SECRET = "audit-test-secret-never-stored"
private const val AUDIT_EVENT_TYPE = "com.dynokore.gst.platform.AuditEntryRecorded.v1"

/*
 * The test's own audit writer: the outbox writer of the service in the open transaction of the caller. Not annotated:
 * a stereotype would let TransportApplication's scan add it to the contexts of other tests.
 */
internal class OwnAuditWriterConfig {
    @Bean
    @Primary
    fun ownAuditWriter(
        outbox: OutboxWriter,
        gate: AuditGate,
    ): AuditWriter = GatedAuditWriter(OutboxAuditWriter(outbox), gate)

    @Bean
    fun auditGate(): AuditGate = AuditGate()

    @Bean
    @Primary
    fun probeDouble(runner: TransactionRunner): ProbeDouble = ProbeDouble(runner)

    @Bean
    @Primary
    fun eventsDouble(runner: TransactionRunner): EventsDouble = EventsDouble(runner)
}

/** True where the calling thread has a transaction open: `afterCommit` refuses with no transaction open. */
private fun transactionOpen(runner: TransactionRunner): Boolean =
    try {
        runner.afterCommit {}
        true
    } catch (_: IllegalStateException) {
        false
    }

private fun scalar(
    sql: String,
    vararg args: Any,
): String? =
    TransportDb.superuser().use { connection ->
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { i, a -> statement.setObject(i + 1, a) }
            statement.executeQuery().use { rows ->
                rows.next()
                rows.getString(1)
            }
        }
    }

private fun storedStatus(
    tenant: UUID,
    adapter: String,
): String? =
    scalar(
        "select connection_state from transport.ap_connection where tenant_id = ? and adapter_id = ?",
        tenant,
        adapter,
    )

private fun committedAudit(
    tenant: UUID,
    action: String,
): Int =
    checkNotNull(
        scalar(
            "select count(*) from transport.outbox where tenant_id = ? and type = ? and data->>'action' = ?",
            tenant,
            AUDIT_EVENT_TYPE,
            action,
        ),
    ).toInt()

/** The access point double: answers the programmed outcome and records whether a transaction was open at the call. */
internal class ProbeDouble(
    private val runner: TransactionRunner,
) : ApProbe {
    @Volatile var outcome = ProbeOutcome(TestClass.SUCCESS)

    @Volatile var failure: RuntimeException? = null
    val openAtCall = CopyOnWriteArrayList<Boolean>()

    override fun probe(
        tenant: TenantRef,
        connectionRef: String,
    ): ProbeOutcome {
        openAtCall += transactionOpen(runner)
        failure?.let { throw it }
        return outcome
    }
}

/** What the announce step saw: transaction open, committed audit rows of the tenant, stored status, new state. */
internal class Announced(
    val transactionOpen: Boolean,
    val auditRows: Int,
    val stored: String?,
    val state: ConnectionState,
    val detail: String?,
)

internal class EventsDouble(
    private val runner: TransactionRunner,
) : ConnectionStatusEvents {
    val announced = CopyOnWriteArrayList<Announced>()

    override fun requestChanged(
        tenant: TenantRef,
        connectionRef: String,
        state: ConnectionState,
        lastFailureReason: String?,
    ) {
        val id = UUID.fromString(tenant.value)
        announced +=
            Announced(
                transactionOpen(runner),
                committedAudit(id, "testConnection"),
                storedStatus(id, connectionRef),
                state,
                lastFailureReason,
            )
    }
}

/** The gate of the audit writer; when armed it holds the first `testConnection` entry before its commit. */
internal class AuditGate {
    val armed = AtomicBoolean(false)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
}

internal class GatedAuditWriter(
    private val inner: AuditWriter,
    private val gate: AuditGate,
) : AuditWriter {
    override fun record(
        entry: AuditEntry,
        context: EventContext,
    ): Envelope {
        val written = inner.record(entry, context)
        if (entry.action == "testConnection" && gate.armed.compareAndSet(true, false)) {
            gate.entered.countDown()
            check(gate.release.await(GATE_SECONDS, TimeUnit.SECONDS)) { "the gate was not released" }
        }
        return written
    }

    private companion object {
        const val GATE_SECONDS = 60L
    }
}

/**
 * The audit entry of `rotateCredential` (INV-REQ-2588; INV-T-30469) and of `testConnection` (INV-T-30473) over real
 * HTTP and a real database: one
 * `AuditEntryRecorded` outbox row per successful call, committed with the rotation or not at all.
 */
@Suppress("LargeClass") // one composed-application harness shared by the cases of every audited operation
class AdministrationAuditEntryDbTest {
    private val http = HttpClient.newHttpClient()
    private val mapper = JsonMapper.builder().build()

    @BeforeEach
    fun reset() = ApSimulator.reset()

    private class Running(
        val context: ConfigurableApplicationContext,
        val harness: Harness,
        val port: Int,
        val vault: Path,
    ) {
        private val authority: AuthorityReplica = context.getBean(AuthorityReplica::class.java)
        val probe: ProbeDouble = context.getBean(ProbeDouble::class.java)
        val events: EventsDouble = context.getBean(EventsDouble::class.java)
        val gate: AuditGate = context.getBean(AuditGate::class.java)
        private var sequence = 0L
        lateinit var actor: String

        fun user(
            tenant: UUID,
            vararg keys: String,
        ): String {
            val header = TestPrincipals.register(tenant)
            if (keys.isNotEmpty()) {
                val since = Clock.systemUTC().instant().minusSeconds(60)
                val grants = keys.map { Grant(it, ScopeLevel.TENANT, "x", since) }
                val record = AuthorityRecord.GrantRecord("tenant-wide", grants)
                authority.accept(AuthorityChanged(TenantId(tenant), TestPrincipals.actorOf(header), ++sequence, record))
            }
            actor = TestPrincipals.actorOf(header)
            return header
        }

        fun hold(ref: String) {
            val file = vault.resolve(ref)
            Files.createDirectories(file.parent)
            Files.writeString(file, AUDIT_SECRET)
        }
    }

    private class Answer(
        val status: Int,
        val body: String,
    )

    private fun run(
        dir: Path,
        block: (Running) -> Unit,
    ) {
        TransportContext.secrets(dir)
        val primary = AdapterId("p-${UUID.randomUUID().toString().take(UNIQUE)}")
        val secondary = AdapterId("s-${UUID.randomUUID().toString().take(UNIQUE)}")
        val properties =
            TransportContext.propertyValues(dir, TransportDb.jdbcUrl) +
                listOf(
                    "transport.ap.sandbox-endpoint=${ApSimulator.baseUrl}",
                    "transport.ap.adapters[0].id=${primary.value}",
                    "transport.ap.adapters[0].path=primary",
                    "transport.ap.adapters[1].id=${secondary.value}",
                    "transport.ap.adapters[1].path=secondary",
                    "transport.ap.rotation-overlap=24h",
                    "service-runtime.workload-identity.callers[0].service=console-bff",
                    "service-runtime.workload-identity.callers[0].subject=$AUDIT_BFF_SUBJECT",
                )
        val context =
            SpringApplicationBuilder(
                TransportApplication::class.java,
                CallerTestConfig::class.java,
                OwnAuditWriterConfig::class.java,
            ).web(WebApplicationType.SERVLET)
                .properties(*properties.toTypedArray())
                .run("--server.port=0", "--management.server.port=0", "--transport.ap.breaker.failure-threshold=2")
        try {
            val port = checkNotNull((context as WebServerApplicationContext).webServer).port
            val running = Running(context, Harness(context, primary, secondary), port, dir)
            context.getBean(AuthorityReplica::class.java).onSnapshotComplete(0)
            block(running)
        } finally {
            context.close()
        }
    }

    private fun Running.rotate(
        adapter: String,
        credentialId: String,
        user: String,
        key: String = UUID.randomUUID().toString(),
    ): Answer {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$ADAPTERS/$adapter/credential-rotations"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header(WorkloadToken.HEADER_NAME, AUDIT_BFF_TOKEN)
                .header("Authorization", user)
                .POST(HttpRequest.BodyPublishers.ofString("""{"credentialId":"$credentialId"}"""))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.body())
    }

    private fun Running.test(
        adapter: String,
        user: String,
        key: String = UUID.randomUUID().toString(),
    ): Answer = send("$ADAPTERS/$adapter/connection-tests", user, key).get()

    private fun Running.send(
        path: String,
        user: String,
        key: String,
    ): CompletableFuture<Answer> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .header("Idempotency-Key", key)
                .header(WorkloadToken.HEADER_NAME, AUDIT_BFF_TOKEN)
                .header("Authorization", user)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()
        return http
            .sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenApply { Answer(it.statusCode(), it.body()) }
    }

    private fun Running.configurer(): Triple<UUID, String, String> {
        val tenant = UUID.randomUUID()
        harness.connect(tenant, harness.primary, "10")
        return Triple(tenant, harness.primary.value, user(tenant, RouteCaller.ADAPTER_CONFIGURE_PERMISSION))
    }

    private fun Running.prepared(): Triple<UUID, String, String> {
        val tenant = UUID.randomUUID()
        harness.connect(tenant, harness.primary, "10")
        harness.connect(tenant, harness.secondary, "10")
        return Triple(tenant, harness.primary.value, user(tenant, RouteCaller.AP_CREDENTIAL_MANAGE_PERMISSION))
    }

    /** The `AuditEntryRecorded` rows of the tenant (read as superuser: the outbox is tenant-isolated). */
    private fun entries(tenant: UUID): List<Pair<String, JsonNode>> =
        TransportDb.superuser().use { connection ->
            connection
                .prepareStatement(
                    "select entity_ref, data::text from transport.outbox where tenant_id = ? and type = ? order by seq",
                ).use { statement ->
                    statement.setObject(1, tenant)
                    statement.setString(2, AUDIT_EVENT_TYPE)
                    statement.executeQuery().use { rows ->
                        buildList { while (rows.next()) add(rows.getString(1) to mapper.readTree(rows.getString(2))) }
                    }
                }
        }

    private fun Running.rotationRows(
        tenant: UUID,
        adapter: String,
    ) = harness.asTenant(tenant) {
        harness.dsl.fetchCount(AP_CREDENTIAL_ROTATION, AP_CREDENTIAL_ROTATION.ADAPTER_ID.eq(adapter))
    }

    private fun Running.stateRows(
        tenant: UUID,
        adapter: String,
    ) = harness.asTenant(tenant) {
        harness.dsl.fetchCount(AP_CREDENTIAL_STATE, AP_CREDENTIAL_STATE.ADAPTER_ID.eq(adapter))
    }

    private fun keyRecords(
        tenant: UUID,
        key: String,
    ): Int =
        TransportDb.superuser().use { connection ->
            connection
                .prepareStatement(
                    "select count(*) from transport.idempotency_key where tenant_id = ? and idempotency_key = ?",
                ).use { statement ->
                    statement.setObject(1, tenant)
                    statement.setObject(2, UUID.fromString(key))
                    statement.executeQuery().use { rows ->
                        rows.next()
                        rows.getInt(1)
                    }
                }
        }

    @Test
    fun `INV-AC-30468 the first rotation writes one entry with actor, action, scope, reason and prior state`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.hold("vault/cred-c2")
        val key = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
        r.rotate(primary, "vault/cred-c2", user, key).status shouldBe 200
        val rows = entries(tenant)
        rows.size shouldBe 1
        val (entity, data) = rows.single()
        entity shouldBe "00000000-0000-0000-0000-000000000000"
        data.get("actor").asString() shouldBe r.actor
        data.get("action").asString() shouldBe "rotateCredential"
        data.get("scope").asString() shouldBe "connection:$primary"
        data.get("reason").asString() shouldBe "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val previous = data.get("priorState").get("previous")
        previous.get("currentRef").asString() shouldBe "ap/$primary"
        previous.get("previousRef").isNull shouldBe true
        previous.get("overlapEnd").isNull shouldBe true
        data.get("priorState").size() shouldBe 1
        r.rotationRows(tenant, primary) shouldBe 1
    }

    @Test
    fun `INV-AC-30468 the prior state of a second rotation holds the stored references and the overlap end`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.hold("vault/cred-c2")
        r.hold("vault/cred-c3")
        r.rotate(primary, "vault/cred-c2", user).status shouldBe 200
        // a second reference while the window is open is refused (SUB-028): no entry
        r.rotate(primary, "vault/cred-c3", user).status shouldBe 409
        entries(tenant).size shouldBe 1
        // the window ends (set in the past, as superuser): the next rotation records the stored state as prior state
        TransportDb.superuser().use { c ->
            c
                .prepareStatement(
                    "update transport.ap_credential_state set overlap_end = '2020-01-02T03:04:05Z' " +
                        "where tenant_id = ? and adapter_id = ?",
                ).use {
                    it.setObject(1, tenant)
                    it.setString(2, primary)
                    it.executeUpdate() shouldBe 1
                }
        }
        r.rotate(primary, "vault/cred-c3", user).status shouldBe 200
        val rows = entries(tenant)
        rows.size shouldBe 2
        val previous = rows[1].second.get("priorState").get("previous")
        previous.get("currentRef").asString() shouldBe "vault/cred-c2"
        previous.get("previousRef").asString() shouldBe "ap/$primary"
        previous.get("overlapEnd").asString() shouldBe "2020-01-02T03:04:05Z"
    }

    @Test
    fun `INV-AC-30468 a replay of the key writes one entry with no prior state`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.hold("vault/cred-c2")
        val key = UUID.randomUUID().toString()
        r.rotate(primary, "vault/cred-c2", user, key).status shouldBe 200
        r.rotate(primary, "vault/cred-c2", user, key).status shouldBe 200
        val rows = entries(tenant)
        rows.size shouldBe 2
        rows[1].second.get("reason").asString() shouldBe key
        rows[1].second.get("action").asString() shouldBe "rotateCredential"
        rows[1].second.has("priorState") shouldBe false
        r.rotationRows(tenant, primary) shouldBe 1
    }

    @Test
    fun `INV-AC-30468 the same reference under another key writes one entry with no prior state`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.hold("vault/cred-c2")
        r.rotate(primary, "vault/cred-c2", user).status shouldBe 200
        val other = UUID.randomUUID().toString()
        r.rotate(primary, "vault/cred-c2", user, other).status shouldBe 200
        val rows = entries(tenant)
        rows.size shouldBe 2
        rows[1].second.get("reason").asString() shouldBe other
        rows[1].second.has("priorState") shouldBe false
        r.rotationRows(tenant, primary) shouldBe 1
    }

    @Test
    fun `INV-AC-30468 a refusal with SUB-027 and a caller without the permission write no entry`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.rotate(primary, "ap/$primary", user).status shouldBe 422
        r.rotate(primary, "vault/absent", user).status shouldBe 422
        r.rotate(primary, "vault/cred-c2", r.user(tenant)).status shouldBe 403
        entries(tenant).size shouldBe 0
        r.rotationRows(tenant, primary) shouldBe 0
    }

    @Test
    fun `INV-AC-30468 an audit insert that fails leaves no success, no rotation, no state and no key record`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.hold("vault/cred-c2")
        val key = UUID.randomUUID().toString()
        val fault = "audit_fault_${UUID.randomUUID().toString().take(UNIQUE).replace("-", "")}"
        TransportDb.superuser().use { c ->
            c.createStatement().use {
                it.execute(
                    "create function transport.$fault() returns trigger language plpgsql as " +
                        "\$\$ begin if new.type = '$AUDIT_EVENT_TYPE' then " +
                        "raise exception 'audit insert refused'; end if; " +
                        "return new; end \$\$",
                )
                it.execute(
                    "create trigger $fault before insert on transport.outbox " +
                        "for each row execute function transport.$fault()",
                )
            }
        }
        try {
            r.rotate(primary, "vault/cred-c2", user, key).status shouldBe 500
            r.rotationRows(tenant, primary) shouldBe 0
            r.stateRows(tenant, primary) shouldBe 0
            keyRecords(tenant, key) shouldBe 0
            entries(tenant).size shouldBe 0
        } finally {
            TransportDb.superuser().use { c ->
                c.createStatement().use {
                    it.execute("drop trigger $fault on transport.outbox")
                    it.execute("drop function transport.$fault()")
                }
            }
        }
        // the fault removed: the same key now succeeds once
        r.rotate(primary, "vault/cred-c2", user, key).status shouldBe 200
        entries(tenant).size shouldBe 1
        r.rotationRows(tenant, primary) shouldBe 1
        keyRecords(tenant, key) shouldBe 1
    }

    @Test
    fun `INV-AC-30468 no outbox row holds the secret value`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, primary, user) = r.prepared()
        r.hold("vault/cred-c2")
        r.rotate(primary, "vault/cred-c2", user).status shouldBe 200
        r.rotate(primary, "vault/cred-c2", user).status shouldBe 200
        val all = entries(tenant).joinToString { it.second.toString() }
        (all.isNotEmpty()) shouldBe true
        all shouldNotContain AUDIT_SECRET
    }

    private fun JsonNode.members() = propertyNames().toSet()

    private fun Running.fail() {
        probe.outcome = ProbeOutcome(TestClass.UNREACHABLE, "AP_UNREACHABLE")
    }

    private fun Answer.field(name: String) = mapper.readTree(body).get(name).asString()

    @Test
    fun `INV-AC-30472 a status that stays writes one entry with actor, scope and reason and no prior state`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        val key = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
        val up = r.test(adapter, user, key)
        up.status shouldBe 200
        up.field("state") shouldBe "UP"
        up.field("resultClass") shouldBe "SUCCESS"
        storedStatus(tenant, adapter) shouldBe "UP"
        val (entity, data) = entries(tenant).single()
        entity shouldBe "00000000-0000-0000-0000-000000000000"
        data.get("actor").asString() shouldBe r.actor
        data.get("action").asString() shouldBe "testConnection"
        data.get("scope").asString() shouldBe "connection:$adapter"
        data.get("reason").asString() shouldBe "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        data.has("priorState") shouldBe false
        r.events.announced.size shouldBe 0
    }

    @Test
    fun `INV-AC-30472 a change from UP to DOWN records UP as prior state and answers the same observation`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        r.fail()
        // one failure stays UP (threshold 2): no prior state; the second makes it DOWN: the prior state is UP
        r.test(adapter, user).status shouldBe 200
        entries(tenant).single().second.has("priorState") shouldBe false
        val down = r.test(adapter, user)
        down.status shouldBe 200
        down.field("state") shouldBe "DOWN"
        down.field("resultClass") shouldBe "UNREACHABLE"
        down.field("detail") shouldBe "AP_UNREACHABLE"
        storedStatus(tenant, adapter) shouldBe "DOWN"
        val all = entries(tenant)
        all.size shouldBe 2
        all[1].second.get("action").asString() shouldBe "testConnection"
        all[1].second.get("priorState").members() shouldBe setOf("previous")
        all[1]
            .second
            .get("priorState")
            .get("previous")
            .asString() shouldBe "UP"
        r.events.announced.map { it.state } shouldBe listOf(ConnectionState.DOWN)
    }

    @Test
    fun `INV-AC-30472 a connection row just created holds the default UP and DOWN records UP as prior state`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        storedStatus(tenant, adapter) shouldBe "UP"
        r.fail()
        r.test(adapter, user).status shouldBe 200
        r.test(adapter, user).field("state") shouldBe "DOWN"
        val prior = entries(tenant)[1].second.get("priorState")
        prior.members() shouldBe setOf("previous")
        prior.get("previous").asString() shouldBe "UP"
        prior.toString() shouldBe "{\"previous\":\"UP\"}"
    }

    @Test
    fun `INV-AC-30472 a change from DEGRADED to UP records DEGRADED as prior state`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        TransportDb.superuser().use { c ->
            c
                .prepareStatement(
                    "update transport.ap_connection set connection_state = 'DEGRADED' " +
                        "where tenant_id = ? and adapter_id = ?",
                ).use {
                    it.setObject(1, tenant)
                    it.setString(2, adapter)
                    it.executeUpdate() shouldBe 1
                }
        }
        r.test(adapter, user).field("state") shouldBe "UP"
        storedStatus(tenant, adapter) shouldBe "UP"
        val prior = entries(tenant).single().second.get("priorState")
        prior.members() shouldBe setOf("previous")
        prior.get("previous").asString() shouldBe "DEGRADED"
    }

    @Test
    fun `INV-AC-30472 the entry holds no probe free text and the probe runs outside any transaction`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        r.probe.outcome = ProbeOutcome(TestClass.UNEXPECTED_RESPONSE, "secret free text $AUDIT_SECRET")
        val answer = r.test(adapter, user)
        answer.status shouldBe 200
        answer.field("detail") shouldBe "UNKNOWN"
        val text = entries(tenant).single().second.toString()
        text shouldNotContain "free text"
        text shouldNotContain AUDIT_SECRET
        r.probe.openAtCall.toList() shouldBe listOf(false)
    }

    @Test
    fun `INV-AC-30472 the status event is requested after the commit of status and entry, outside a transaction`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        r.fail()
        r.test(adapter, user).status shouldBe 200
        r.test(adapter, user).status shouldBe 200
        val seen = r.events.announced.single()
        seen.transactionOpen shouldBe false
        seen.auditRows shouldBe 2
        seen.stored shouldBe "DOWN"
        seen.state shouldBe ConnectionState.DOWN
        seen.detail shouldBe "AP_UNREACHABLE"
        committedAudit(tenant, "testConnection") shouldBe 2
    }

    @Test
    fun `INV-AC-30472 a refused caller, an unknown connection and a probe error write no entry`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        r.test(adapter, r.user(tenant)).status shouldBe 403
        r.test("nope", user).status shouldBe 404
        r.probe.openAtCall.size shouldBe 0
        r.probe.failure = IllegalStateException("probe failed")
        r.test(adapter, user).status shouldBe 500
        r.probe.openAtCall.toList() shouldBe listOf(false)
        entries(tenant).size shouldBe 0
        storedStatus(tenant, adapter) shouldBe "UP"
        r.events.announced.size shouldBe 0
    }

    @Test
    fun `INV-AC-30472 an audit insert that fails leaves no success, the status unchanged and no event`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        r.fail()
        r.test(adapter, user).status shouldBe 200
        val fault = "audit_fault_${UUID.randomUUID().toString().take(UNIQUE).replace("-", "")}"
        TransportDb.superuser().use { c ->
            c.createStatement().use {
                it.execute(
                    "create function transport.$fault() returns trigger language plpgsql as " +
                        "\$\$ begin if new.type = '$AUDIT_EVENT_TYPE' then " +
                        "raise exception 'audit insert refused'; end if; " +
                        "return new; end \$\$",
                )
                it.execute(
                    "create trigger $fault before insert on transport.outbox " +
                        "for each row execute function transport.$fault()",
                )
            }
        }
        try {
            // this call would change the status to DOWN
            r.test(adapter, user).status shouldBe 500
            storedStatus(tenant, adapter) shouldBe "UP"
            entries(tenant).size shouldBe 1
            r.events.announced.size shouldBe 0
        } finally {
            TransportDb.superuser().use { c ->
                c.createStatement().use {
                    it.execute("drop trigger $fault on transport.outbox")
                    it.execute("drop function transport.$fault()")
                }
            }
        }
        r.test(adapter, user).status shouldBe 200
        storedStatus(tenant, adapter) shouldBe "DOWN"
        entries(tenant).size shouldBe 2
        r.events.announced.size shouldBe 1
    }

    @Test
    fun `INV-AC-30472 of two concurrent calls only one records a prior state for the same change`(
        @TempDir dir: Path,
    ) = run(dir) { r ->
        val (tenant, adapter, user) = r.configurer()
        r.fail()
        r.test(adapter, user).status shouldBe 200
        r.gate.armed.set(true)
        val firstCall = r.send("$ADAPTERS/$adapter/connection-tests", user, UUID.randomUUID().toString())
        r.gate.entered.await(GATE_WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        // the first transaction holds its entry and its status row, uncommitted
        entries(tenant).size shouldBe 1
        val secondCall = r.send("$ADAPTERS/$adapter/connection-tests", user, UUID.randomUUID().toString())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GATE_WAIT_SECONDS)
        var waiting = "0"
        while (waiting == "0" && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            waiting =
                checkNotNull(
                    scalar(
                        "select count(*) from pg_stat_activity where wait_event_type = 'Lock' " +
                            "and query ilike '%ap_connection%'",
                    ),
                )
        }
        waiting shouldBe "1"
        secondCall.isDone shouldBe false
        r.gate.release.countDown()
        firstCall.get(GATE_WAIT_SECONDS, TimeUnit.SECONDS).status shouldBe 200
        secondCall.get(GATE_WAIT_SECONDS, TimeUnit.SECONDS).status shouldBe 200
        val rows = entries(tenant)
        rows.size shouldBe 3
        rows.count { it.second.has("priorState") } shouldBe 1
        val withPrior = rows.single { it.second.has("priorState") }.second
        withPrior.get("priorState").members() shouldBe setOf("previous")
        withPrior.get("priorState").get("previous").asString() shouldBe "UP"
        r.events.announced.size shouldBe 1
        storedStatus(tenant, adapter) shouldBe "DOWN"
    }

    private companion object {
        const val GATE_WAIT_SECONDS = 30L
        const val POLL_MILLIS = 100L
        const val UNIQUE = 12
        const val ADAPTERS = "/internal/v1/transport/adapters"
    }
}
