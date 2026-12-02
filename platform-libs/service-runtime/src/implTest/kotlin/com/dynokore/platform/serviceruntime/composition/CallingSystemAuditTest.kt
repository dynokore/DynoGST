package com.dynokore.platform.serviceruntime.composition

import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditStager
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.auditlog.StagedAuditEntry
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.ServiceRuntimeConfiguration
import com.dynokore.platform.serviceruntime.datasource.withBindingKey
import com.dynokore.platform.serviceruntime.identity.CurrentMachinePrincipal
import com.dynokore.platform.serviceruntime.identity.MachineIdentityProperties
import com.dynokore.platform.serviceruntime.identity.MachineOperation
import com.dynokore.platform.serviceruntime.identity.MachineTokenFilter
import com.dynokore.platform.serviceruntime.identity.MachineTokenVerifier
import com.dynokore.platform.serviceruntime.identity.OperationLine
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.MachineEntityCoverage
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKey
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKeysChanged
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantContextImpl
import com.dynokore.platform.tenancykernel.TenantId
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockk
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.Date

/**
 * INV-AC-30257 (INV-REQ-587; coordinator ruling 2026-11-30): the platform audit writer adds `callingSystem` for a
 * `filing-workflow` principal from the verified token and fails closed without it. Every case runs through
 * [MachineTokenFilter], [MachineTokenVerifier] and the writer the platform wires.
 */
class CallingSystemAuditTest {
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val now = Instant.now()
    private val replica = AuthorityReplica(Clock.systemUTC(), OperationRoleMap { emptyMap() })
    private val tenantId = TenantId.of("0a000000-0000-0000-0000-00000000000a")
    private val recorded = mutableListOf<AuditEntry>()
    private val staged = mutableListOf<AuditEntry>()

    private val base =
        object : AuditWriter, AuditStager {
            override fun record(
                entry: AuditEntry,
                context: EventContext,
            ): Envelope {
                recorded += entry
                return mockk(relaxed = true)
            }

            override fun stage(
                entry: AuditEntry,
                context: EventContext,
            ): StagedAuditEntry {
                staged += entry
                return mockk(relaxed = true)
            }
        }
    private val recordOnly =
        object : AuditWriter {
            override fun record(
                entry: AuditEntry,
                context: EventContext,
            ): Envelope {
                recorded += entry
                return mockk(relaxed = true)
            }
        }
    private val writer = OperatorSessionAuditStager(base)

    init {
        replica.keySets.accept(
            OperatorSessionKeysChanged(
                listOf(
                    OperatorSessionKey(
                        "mk",
                        "RS256",
                        Base64.getEncoder().encodeToString(keys.public.encoded),
                        now.minusSeconds(60),
                        now.plusSeconds(3600),
                        "MACHINE_ACCESS",
                    ),
                ),
            ),
        )
    }

    private fun token(
        type: String = "filing-workflow",
        system: Any? = "erp-1",
        block: JWTClaimsSet.Builder.() -> Unit = {},
    ): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer("https://access.example/")
                .audience("gst-public-api")
                .subject("client-1")
                .claim("client_id", "client-1")
                .claim("tenant_id", tenantId.toString())
                .claim("scope", "filing-workflow")
                .claim("principal_scope", "entity:E1")
                .claim("principal_type", type)
                .apply { if (system != null) claim("calling_system", system) }
                .jwtID("jti-1")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)))
                .apply(block)
                .build()
        val jwt =
            SignedJWT(
                JWSHeader
                    .Builder(JWSAlgorithm.RS256)
                    .keyID("mk")
                    .type(JOSEObjectType("at+jwt"))
                    .build(),
                claims,
            )
        jwt.sign(RSASSASigner(keys.private))
        return "Bearer " + jwt.serialize()
    }

    private fun tenants(): ObjectProvider<TenantContext> =
        DefaultListableBeanFactory()
            .apply { registerSingleton("t", TenantContextImpl()) }
            .getBeanProvider(TenantContext::class.java)

    /** Runs [inside] in the filter chain of a verified (or refused) machine request; returns the response status. */
    private fun request(
        authorization: String,
        inside: () -> Unit,
    ): Int {
        val filter =
            MachineTokenFilter(
                MachineTokenVerifier(
                    replica,
                    MachineIdentityProperties("https://access.example/", "gst-public-api"),
                    Clock.systemUTC(),
                ),
                tenants(),
                listOf(OperationLine("POST", "/v1/filing", MachineOperation("filing-workflow", null))),
            )
        val http = MockHttpServletRequest("POST", "/v1/filing").apply { addHeader("Authorization", authorization) }
        val response = MockHttpServletResponse()
        filter.doFilter(http, response, FilterChain { _, _ -> inside() })
        return response.status
    }

    private val context: EventContext = mockk(relaxed = true)

    private fun entry(actor: String = "client-1") =
        AuditEntry(actor, "confirmFiling", "FILING-1", callingSystem = "caller-set")

    @Test
    fun `INV-AC-30257 a usable claim and the principal's own actor write the claim value whatever the caller set`() {
        request(token(system = "erp-1")) { writer.record(entry(), context) } shouldBe 200
        request(token(system = "x".repeat(64))) { writer.record(entry().copy(callingSystem = null), context) } shouldBe
            200
        recorded.map { it.callingSystem } shouldBe listOf("erp-1", "x".repeat(64))
    }

    @Test
    fun `INV-AC-30257 an unusable claim makes record throw AuditWriteFailed and no row is written`() {
        listOf<Any?>(null, 5, true, "", "x".repeat(65), listOf("a")).forEach { claim ->
            request(token(system = claim)) {
                shouldThrow<AuditWriteFailed> { writer.record(entry(), context) }
                shouldThrow<AuditWriteFailed> { writer.record(entry().copy(callingSystem = null), context) }
            } shouldBe 200 // a bad claim does not change the token verdict
        }
        recorded shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30257 an entry of another actor has no calling system even when the caller set one`() {
        request(token()) { writer.record(entry(actor = "someone-else"), context) } shouldBe 200
        request(token()) { writer.record(entry(actor = "Client-1"), context) } shouldBe 200
        recorded.map { it.callingSystem } shouldBe listOf(null, null)
    }

    @Test
    fun `INV-AC-30257 a request of another principal type has no calling system, a look-alike type included`() {
        listOf("ingest", "Filing-Workflow", "filing-workflow2").forEach { type ->
            request(token(type = type)) { writer.record(entry(), context) } shouldBe 200
        }
        recorded.map { it.callingSystem } shouldBe listOf(null, null, null)
    }

    @Test
    fun `INV-AC-30257 outside a verified machine request nothing is bound and the caller-set value is cleared`() {
        CurrentMachinePrincipal.current() shouldBe null
        writer.record(entry(), context)
        recorded.single().callingSystem shouldBe null
        request("Bearer not-a-token") { error("never reached") } shouldBe 401
        CurrentMachinePrincipal.current() shouldBe null
    }

    @Test
    fun `INV-AC-30257 the principal is bound for the chain only, its claim outside equality and toString`() {
        var seen: Principal? = null
        request(token(system = "erp-1")) { seen = CurrentMachinePrincipal.current() } shouldBe 200
        seen!!.callingSystem shouldBe "erp-1"
        seen shouldBe
            Principal.machine(
                "client-1",
                tenantId,
                MachineEntityCoverage.Entity("E1"),
                "filing-workflow",
                callingSystem = "other",
            )
        seen.toString().contains("erp-1") shouldBe false
        CurrentMachinePrincipal.current() shouldBe null
    }

    @Test
    fun `INV-AC-30257 stage throws for the filing-workflow principal's own actor and stages nothing`() {
        request(token()) { shouldThrow<AuditWriteFailed> { writer.stage(entry(), context) } } shouldBe 200
        request(token(system = null)) { shouldThrow<AuditWriteFailed> { writer.stage(entry(), context) } } shouldBe 200
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30257 stage of another actor or principal type stages an entry without the calling system`() {
        request(token()) { writer.stage(entry(actor = "someone-else"), context) } shouldBe 200
        request(token(type = "ingest")) { writer.stage(entry(), context) } shouldBe 200
        writer.stage(entry(), context)
        staged.map { it.callingSystem } shouldBe listOf(null, null, null)
    }

    @Test
    fun `INV-AC-30257 the writer bean the platform wires applies the rule`() {
        ApplicationContextRunner()
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withBindingKey()
            .withConfiguration(
                AutoConfigurations.of(
                    ServiceRuntimeConfiguration::class.java,
                    L1CompositionAutoConfiguration::class.java,
                ),
            ).withPropertyValues(
                "service-runtime.workload-identity.audience=svc",
                "gst.bindings.telemetry-export=bundled-otel",
                "gst.bindings.telemetry-export-otlp-endpoint=http://collector:4318",
            ).withBean(AuditWriter::class.java, { recordOnly })
            .run { context ->
                val wired = context.getBean(AuditWriter::class.java).shouldBeInstanceOf<OperatorSessionAuditWriter>()
                request(token(system = "erp-1")) { wired.record(entry(), this.context) } shouldBe 200
                request(
                    token(system = null),
                ) { shouldThrow<AuditWriteFailed> { wired.record(entry(), this.context) } } shouldBe
                    200
                request(token(type = "ingest")) { wired.record(entry(), this.context) } shouldBe 200
                recorded.map { it.callingSystem } shouldBe listOf("erp-1", null)
            }
    }
}
