package com.dynokore.gst.rules.bootstrap

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.rules.adapters.persistence.JooqPackArmingStore
import com.dynokore.gst.rules.adapters.persistence.JooqPackOperationAudit
import com.dynokore.gst.rules.adapters.persistence.PackCallBinding
import com.dynokore.gst.rules.application.ActivationReview
import com.dynokore.gst.rules.application.ArmingWrite
import com.dynokore.gst.rules.application.DeltaAcknowledgement
import com.dynokore.gst.rules.application.PackEventEmitter
import com.dynokore.gst.rules.served.MovableClock
import com.dynokore.gst.rules.served.PolicyFixtures
import com.dynokore.gst.rules.served.workloadToken
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.productruntime.PlatformEventCatalogue
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.PolicyReplica
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val AUDIT_ARM = "armRegulatoryPack"
private const val AUDIT_ACK = "acknowledgePackDelta"
private const val AUDIT_ACK_KEY = "regulatory-pack.acknowledge"
private const val AUDIT_TYPE = "CALENDAR"
private const val PLATFORM_ARMER = "svc:rules-svc/op:arm-regulatory-pack"

/**
 * The audit entries of armRegulatoryPack and acknowledgePackDelta (INV-REQ-2588, INV-T-30770): over HTTP on real
 * PostgreSQL with the real audit writer, and on the store directly for the failing writer and the unbound call.
 */
@SpringBootTest(
    classes = [PolicyFixtures::class, ImportFixtures::class, ArmingFixtures::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@Suppress("TooManyFunctions", "LongParameterList") // one case per outcome; the beans are constructor-injected
class RulesArmingAuditTest(
    @LocalServerPort port: Int,
    @Autowired replica: AuthorityReplica,
    @Autowired clock: MovableClock,
    @Autowired context: ApplicationContext,
    @Autowired policy: PolicyReplica,
    @Autowired private val db: DSLContext,
    @Autowired private val tx: TransactionRunner,
    @Autowired private val tenants: TenantContext,
    @Autowired private val platform: PlatformTenantBinding,
    @Autowired private val emitter: PackEventEmitter,
) : ArmingHarness(port, replica, clock, context, policy) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            register(registry)
            registry.add("gst.form") { "saas" }
        }
    }

    private val mapper = JsonMapper()
    private val effective = LocalDate.parse("2027-01-01").toString()

    private fun post(
        path: String,
        user: String,
        key: UUID,
        body: String?,
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI("http://localhost:$port/internal/v1/rules/regulatory-packs/$path"))
                .header("Idempotency-Key", key.toString())
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $user|$tenant|")
                .header("X-Workload-Token", workloadToken("console-bff"))
                .POST(
                    if (body ==
                        null
                    ) {
                        HttpRequest.BodyPublishers.noBody()
                    } else {
                        HttpRequest.BodyPublishers.ofString(body)
                    },
                ).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun armWith(
        user: String,
        v: String,
        key: UUID,
    ) = post("$AUDIT_TYPE/$v/arming", user, key, """{"effectiveFrom":"$effective"}""")

    private fun ackWith(
        user: String,
        v: String,
        key: UUID,
    ) = post("$AUDIT_TYPE/$v/acknowledgement", user, key, null)

    /** The audit outbox rows of the pack: the tenant of the row and the payload. */
    private fun auditRows(v: String): List<Pair<String, tools.jackson.databind.JsonNode>> =
        superuser { c ->
            c
                .prepareStatement(
                    "select tenant_id::text, data::text from rules.outbox where type = ? and data->>'scope' = ? " +
                        "order by seq",
                ).use { ps ->
                    ps.setString(1, PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType)
                    ps.setString(2, "$AUDIT_TYPE@$v")
                    ps.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1) to mapper.readTree(rs.getString(2))) }
                    }
                }
        }

    private fun activatedRows(v: String) =
        scalar(
            "select count(*)::text from rules.outbox where type = 'com.dynokore.gst.platform.RulePackActivated.v1' " +
                "and subject = ?",
            "$AUDIT_TYPE@$v",
        )

    private fun armable(): String {
        val v = seedApproved(AUDIT_TYPE, effective)
        ackAll(AUDIT_TYPE, v)
        return v
    }

    private fun write(v: String) = ArmingWrite(AUDIT_TYPE, v, LocalDate.parse(effective), emptyList<ActivationReview>())

    private val failingWriter =
        object : AuditWriter {
            override fun record(
                entry: AuditEntry,
                context: EventContext,
            ): Envelope = throw AuditWriteFailed(IllegalStateException("down"))
        }

    private fun store(writer: AuditWriter = failingWriter) =
        JooqPackArmingStore(db, platform, tx, emitter, JooqPackOperationAudit(db, tenants, writer))

    @Test
    fun `INV-AC-30768 a successful arming adds one platform audit row with the calling user and the status before`() {
        val v = armable()
        grant("u-armer", armerOf(DeploymentForm.SAAS))
        val key = UUID.randomUUID()
        armWith("u-armer", v, key).statusCode() shouldBe 200
        val rows = auditRows(v)
        rows.size shouldBe 1
        val (rowTenant, entry) = rows.single()
        rowTenant shouldBe TenantId.PLATFORM.value.toString()
        entry.get("actor").asString() shouldBe "u-armer"
        (entry.get("actor").asString() == PLATFORM_ARMER) shouldBe false
        entry.get("action").asString() shouldBe AUDIT_ARM
        entry.get("scope").asString() shouldBe "$AUDIT_TYPE@$v"
        entry.get("reason").asString() shouldBe key.toString()
        entry.get("priorState").get("status").asString() shouldBe "APPROVED"
        entry.get("priorState").size() shouldBe 1
    }

    @Test
    fun `INV-AC-30768 an acknowledgement and its repeat each add one audit row of the calling tenant`() {
        val v = seedApproved(AUDIT_TYPE, effective)
        delta(tenant, AUDIT_TYPE, v, daysAgo = 3)
        grant("u-ack", roles(DeploymentForm.SAAS, AUDIT_ACK_KEY).single())
        grant("u-ack2", roles(DeploymentForm.SAAS, AUDIT_ACK_KEY).single())
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        ackWith("u-ack", v, first).statusCode() shouldBe 200
        auditRows(v).size shouldBe 1
        ackWith("u-ack2", v, second).statusCode() shouldBe 200
        val rows = auditRows(v)
        rows.size shouldBe 2
        listOf("u-ack" to first, "u-ack2" to second).forEachIndexed { i, (user, key) ->
            val (rowTenant, entry) = rows[i]
            rowTenant shouldBe tenant.value.toString()
            entry.get("actor").asString() shouldBe user
            entry.get("action").asString() shouldBe AUDIT_ACK
            entry.get("scope").asString() shouldBe "$AUDIT_TYPE@$v"
            entry.get("reason").asString() shouldBe key.toString()
            (entry.get("priorState")?.isNull ?: true) shouldBe true
        }
    }

    @Test
    fun `INV-AC-30768 a refused acknowledgement and a second arming add no audit row`() {
        val noDelta = seedApproved(AUDIT_TYPE, effective)
        grant("u-ack", roles(DeploymentForm.SAAS, AUDIT_ACK_KEY).single())
        val before = snapshot()
        ackWith("u-ack", noDelta, UUID.randomUUID()).statusCode() shouldBe 409
        snapshot() shouldBe before
        auditRows(noDelta) shouldBe emptyList()
        val v = armable()
        grant("u-armer", armerOf(DeploymentForm.SAAS))
        armWith("u-armer", v, UUID.randomUUID()).statusCode() shouldBe 200
        val armed = snapshot()
        (armWith("u-armer", v, UUID.randomUUID()).statusCode() == 200) shouldBe false
        snapshot() shouldBe armed
        auditRows(v).size shouldBe 1
    }

    @Test
    fun `INV-AC-30768 with a failing audit writer the arming fails and nothing changes`() {
        val v = armable()
        val before = snapshot()
        shouldThrow<AuditWriteFailed> { PackCallBinding.bind("u-armer", UUID.randomUUID()) { store().arm(write(v)) } }
        snapshot() shouldBe before
        status(AUDIT_TYPE, v) shouldBe "APPROVED"
        activatedRows(v) shouldBe "0"
    }

    @Test
    fun `INV-AC-30768 with a failing audit writer the acknowledgement fails and nothing changes`() {
        val v = seedApproved(AUDIT_TYPE, effective)
        val before = snapshot()
        shouldThrow<AuditWriteFailed> {
            tenants.bind(tenant, "u-ack") {
                PackCallBinding.bind("u-ack", UUID.randomUUID()) {
                    tx.inTransaction {
                        store().recordOnce(
                            DeltaAcknowledgement(tenant.toString(), AUDIT_TYPE, v, "u-ack", Instant.now()),
                        )
                    }
                }
            }
        }
        snapshot() shouldBe before
    }

    @Test
    fun `INV-AC-30768 arm and recordOnce without a bound call throw and write nothing, also after a call that threw`() {
        val v = armable()
        val before = snapshot()
        shouldThrow<IllegalStateException> { store().arm(write(v)) }
        shouldThrow<IllegalStateException> {
            tenants.bind(tenant, "u-ack") {
                tx.inTransaction {
                    store().recordOnce(DeltaAcknowledgement(tenant.toString(), AUDIT_TYPE, v, "u-ack", Instant.now()))
                }
            }
        }
        snapshot() shouldBe before
        shouldThrow<AuditWriteFailed> { PackCallBinding.bind("u-armer", UUID.randomUUID()) { store().arm(write(v)) } }
        shouldThrow<IllegalStateException> { store().arm(write(v)) }
        snapshot() shouldBe before
    }
}
