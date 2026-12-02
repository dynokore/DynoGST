package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.reconciliation.adapters.http.AuthorityReplicaReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.http.PendingRetryAfter
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationController
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationReadAuthority
import com.dynokore.gst.reconciliation.application.run.GetReconciliation
import com.dynokore.gst.reconciliation.application.run.GetRun
import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.gst.reconciliation.application.run.RunReader
import com.dynokore.gst.reconciliation.application.run.StoredPairDocument
import com.dynokore.gst.reconciliation.application.run.StoredPairLine
import com.dynokore.gst.reconciliation.application.run.StoredPairRecord
import com.dynokore.gst.reconciliation.application.run.StoredPairVersion
import com.dynokore.gst.reconciliation.application.workpaper.AnnotateVariance
import com.dynokore.gst.reconciliation.application.workpaper.RunAnnotations
import com.dynokore.gst.reconciliation.contract.model.IntraTenantPairPage
import com.dynokore.gst.reconciliation.domain.boxes.Direction
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.identity.MachineTokenFilter
import com.dynokore.platform.serviceruntime.replica.AuthorityDecision
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.MachineEntityCoverage
import com.dynokore.platform.serviceruntime.replica.MachinePrincipalFixtures
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.json.JsonParserFactory
import org.springframework.http.ResponseEntity
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** INV-AC-28556 (INV-T-28557, INV-REQ-740): `listIntraTenantPairs` of [ReconciliationController], fakes only. */
class IntraTenantPairsAuthorityTest {
    private val tenantId = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"))
    private val doc = "00000000-0000-0000-0000-0000000000d1"

    /** The key the contract names for the operation, read from the contract resource, not retyped. */
    private val key: String =
        checkNotNull(javaClass.classLoader.getResource("gst/contracts/reconciliation/openapi.yaml"))
            .readText()
            .substringAfter("operationId: listIntraTenantPairs")
            .substringAfter("permission: ")
            .lineSequence()
            .first()
            .trim()

    private data class Ask(
        val principal: Principal,
        val key: String,
        val entityRef: String,
    )

    private val asks = mutableListOf<Ask>()
    private var allow = true
    private var reads = 0

    private val authority =
        ReconciliationReadAuthority { principal, permissionKey, entityRef ->
            asks += Ask(principal, permissionKey, entityRef)
            allow
        }

    private val reader = readerOf("E2")

    private fun readerOf(vararg purchasers: String) =
        PairingRecordsReader { _, _, _, _, _ ->
            reads++

            fun version(lineNet: String) =
                StoredPairVersion(
                    1,
                    true,
                    "201912345A",
                    "201998765B",
                    listOf(StoredPairLine(1, "SR", BigDecimal(lineNet), BigDecimal("9.00"))),
                )
            listOf(
                StoredPairDocument(
                    doc,
                    listOf(StoredPairRecord("E1", Direction.SALE, listOf(version("100.00")))) +
                        purchasers.map { StoredPairRecord(it, Direction.PURCHASE, listOf(version("90.00"))) },
                ),
            )
        }

    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = tenantId

            override fun currentActor(): String? = null

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }
    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T = block()
        }

    private fun machine(): Principal =
        MachinePrincipalFixtures.machine("p1", tenantId, MachineEntityCoverage.Entity("E1"), "reporting")

    private fun request(attributes: Map<String, Any?>): HttpServletRequest =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
            if (method.name == "getAttribute") attributes[args?.get(0)] else null
        } as HttpServletRequest

    private fun call(
        attributes: Map<String, Any?>,
        pairReader: PairingRecordsReader = reader,
        readAuthority: ReconciliationReadAuthority = authority,
    ): ResponseEntity<IntraTenantPairPage> {
        val beans = DefaultListableBeanFactory()
        beans.registerSingleton("request", request(attributes))
        val unused =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(RunReader::class.java),
            ) { _, _, _ -> error("unused") }
        val annotations =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(RunAnnotations::class.java),
            ) { _, _, _ -> error("unused") }
        val controller =
            ReconciliationController(
                GetReconciliation(unused as RunReader) { _, _, _ -> error("unused") },
                runner,
                tenants,
                PendingRetryAfter(1),
                AnnotateVariance(unused, annotations as RunAnnotations, { _, _ -> error("unused") }, Clock.systemUTC()),
                GetRun(unused),
                ListIntraTenantPairs(pairReader),
                readAuthority,
                beans.getBeanProvider(HttpServletRequest::class.java),
                DiscardingAuditWriter,
            )
        return controller.listIntraTenantPairs("E1", "2026-Q3", 100, null)
    }

    private fun assertEnvelope(
        response: ResponseEntity<*>,
        e: ClosedErrorCode,
    ) {
        response.statusCode.value() shouldBe e.httpStatus
        response.headers.getFirst("Content-Type") shouldBe Problems.CONTENT_TYPE
        val text = response.body as String
        val body = JsonParserFactory.getJsonParser().parseMap(text)
        body["code"] shouldBe e.code
        body["type"] shouldBe Problems.typeOf(e.code)
        text shouldNotContain "items"
        text shouldNotContain "unpaired"
    }

    @Test
    fun `INV-AC-28556 the key of the contract is machine reconciliation read`() {
        key shouldBe "machine.reconciliation.read"
    }

    @Test
    fun `INV-AC-28556 an allowed machine principal gets the page after exactly one decision`() {
        val principal = machine()
        val response = call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to principal))

        response.statusCode.value() shouldBe 200
        // The path decision first, then one decision per other entity of a pair.
        asks.map { it.entityRef } shouldBe listOf("E1", "E2")
        asks.forEach { (it.principal === principal) shouldBe true }
        asks.forEach { it.key shouldBe key }
        reads shouldBe 1
        val page = response.body!!
        page.items.single().docUuid shouldBe UUID.fromString(doc)
        page.items
            .single()
            .supply.entityRef shouldBe "E1"
        page.items
            .single()
            .purchase.entityRef shouldBe "E2"
    }

    @Test
    fun `INV-AC-29928 only the pair of an allowed other entity is returned, each decision with the key`() {
        val principal = machine()
        val recorded = mutableListOf<AuthorizationRequest>()
        val port =
            AuthorityReplicaReconciliationReadAuthority(
                { request, _ ->
                    recorded += request
                    when (request.entityRef) {
                        "E3" -> AuthorityDecision(false, DecisionSource.LOCAL, DecisionReason.NO_GRANT)
                        "E4" -> AuthorityDecision(true, DecisionSource.DEGRADED, DecisionReason.GRANTED)
                        "E5" -> error("replica down")
                        else -> AuthorityDecision(true, DecisionSource.LOCAL, DecisionReason.GRANTED)
                    }
                },
                tenants,
            )
        val response =
            CurrentDeadline.callWith(Deadline.after(Duration.ofSeconds(2), Clock.systemUTC())) {
                call(
                    mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to principal),
                    readerOf("E2", "E3", "E4", "E5"),
                    port,
                )
            }

        response.statusCode.value() shouldBe 200
        val page = response.body!!
        page.items.map { it.purchase.entityRef } shouldBe listOf("E2")
        page.unpaired shouldBe emptyList()
        recorded.map { it.entityRef } shouldBe listOf("E1", "E2", "E3", "E4", "E5")
        recorded.forEach { it.action shouldBe key }
        recorded.forEach { (it.principal === principal) shouldBe true }
    }

    @Test
    fun `INV-AC-28556 a refusal is 403 with the envelope and no use case call`() {
        allow = false
        assertEnvelope(call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to machine())), ClosedErrorCode.ACCESS_DENIED)
        asks.size shouldBe 1
        reads shouldBe 0
    }

    @Test
    fun `INV-AC-28556 no principal is 401 with no decision and no use case call`() {
        assertEnvelope(call(emptyMap()), ClosedErrorCode.UNAUTHENTICATED)
        asks.size shouldBe 0
        reads shouldBe 0
    }

    @Test
    fun `INV-AC-28556 a bound end-user principal only is 401 with no decision and no use case call`() {
        val user = EndUserPrincipal("U7", tenantId, setOf(EntityRef("E1")), true)
        assertEnvelope(
            call(mapOf(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE to user)),
            ClosedErrorCode.UNAUTHENTICATED,
        )
        asks.size shouldBe 0
        reads shouldBe 0
    }

    @Test
    fun `INV-AC-28556 a non-MACHINE principal in the machine attribute is 401 with no decision and no read`() {
        listOf(PrincipalKind.HUMAN, PrincipalKind.CONSENT_AGENT).forEach {
            assertEnvelope(
                call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to Principal("U7", it))),
                ClosedErrorCode.UNAUTHENTICATED,
            )
        }
        asks.size shouldBe 0
        reads shouldBe 0
    }
}
