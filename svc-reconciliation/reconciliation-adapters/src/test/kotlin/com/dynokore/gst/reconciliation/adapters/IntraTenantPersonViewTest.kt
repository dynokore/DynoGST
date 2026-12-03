package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.reconciliation.adapters.http.AuthorityReplicaReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.http.IntraTenantViewController
import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.gst.reconciliation.application.run.StoredPairDocument
import com.dynokore.gst.reconciliation.application.run.StoredPairLine
import com.dynokore.gst.reconciliation.application.run.StoredPairRecord
import com.dynokore.gst.reconciliation.application.run.StoredPairVersion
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

/**
 * INV-AC-29929 (INV-T-29936, INV-REQ-740): `viewIntraTenantPairs` of [IntraTenantViewController] over the real port
 * [AuthorityReplicaReconciliationReadAuthority] with a recording decision function; the pairing reader is a counting
 * fake.
 */
class IntraTenantPersonViewTest {
    private val tenantId = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"))
    private val pairedDoc = "00000000-0000-0000-0000-0000000000d1"
    private val lonelyDoc = "00000000-0000-0000-0000-0000000000d2"
    private val actor = "U7"

    /** The key the pinned contract names for the operation, read from the contract resource, not retyped. */
    private val key: String =
        checkNotNull(javaClass.classLoader.getResource("gst/contracts/reconciliation/openapi.yaml"))
            .readText()
            .substringAfter("operationId: viewIntraTenantPairs")
            .substringAfter("permission: ")
            .lineSequence()
            .first()
            .trim()

    private val recorded = mutableListOf<AuthorizationRequest>()
    private var reads = 0
    private var decide: (AuthorizationRequest) -> AuthorityDecision = { granted() }

    private fun granted() = AuthorityDecision(true, DecisionSource.LOCAL, DecisionReason.GRANTED)

    private val port =
        AuthorityReplicaReconciliationReadAuthority(
            { request, _ ->
                recorded += request
                decide(request)
            },
            object : TenantContext {
                override fun current(): TenantId = tenantId

                override fun currentActor(): String? = null

                override fun <T> bind(
                    tenant: TenantId,
                    actor: String,
                    block: () -> T,
                ): T = block()
            },
        )

    private fun readerOf(vararg purchasers: String) =
        PairingRecordsReader { _, _, _, _, _ ->
            reads++

            fun version(net: String) =
                StoredPairVersion(
                    1,
                    true,
                    "201912345A",
                    "201998765B",
                    listOf(StoredPairLine(1, "SR", BigDecimal(net), BigDecimal("9.00"))),
                )
            listOf(
                StoredPairDocument(
                    pairedDoc,
                    listOf(StoredPairRecord("E1", Direction.SALE, listOf(version("100.00")))) +
                        purchasers.map { StoredPairRecord(it, Direction.PURCHASE, listOf(version("90.00"))) },
                ),
                StoredPairDocument(
                    lonelyDoc,
                    listOf(StoredPairRecord("E1", Direction.SALE, listOf(version("50.00")))),
                ),
            )
        }

    private fun person(
        entities: Set<String> = setOf("E1", "E2", "E3", "E4", "E5"),
        current: Boolean = true,
    ) = EndUserPrincipal(actor, tenantId, entities.map { EntityRef(it) }.toSet(), current)

    private fun request(attributes: Map<String, Any?>): HttpServletRequest =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
            if (method.name == "getAttribute") attributes[args?.get(0)] else null
        } as HttpServletRequest

    private fun call(
        attributes: Map<String, Any?>,
        reader: PairingRecordsReader = readerOf("E2"),
        entityRef: String = "E1",
        limit: Int = 100,
        cursor: String? = null,
    ): ResponseEntity<IntraTenantPairPage> {
        val beans = DefaultListableBeanFactory()
        beans.registerSingleton("request", request(attributes))
        val controller =
            IntraTenantViewController(
                ListIntraTenantPairs(reader),
                object : TransactionRunner {
                    override fun <T> inTransaction(block: () -> T): T = block()
                },
                object : TenantContext {
                    override fun current(): TenantId = tenantId

                    override fun currentActor(): String? = null

                    override fun <T> bind(
                        tenant: TenantId,
                        actor: String,
                        block: () -> T,
                    ): T = block()
                },
                port,
                beans.getBeanProvider(HttpServletRequest::class.java),
            )
        return CurrentDeadline.callWith(Deadline.after(Duration.ofSeconds(2), Clock.systemUTC())) {
            controller.viewIntraTenantPairs(entityRef, "2026-Q3", limit, cursor)
        }
    }

    private fun personCall(
        who: EndUserPrincipal = person(),
        reader: PairingRecordsReader = readerOf("E2"),
        entityRef: String = "E1",
        limit: Int = 100,
        cursor: String? = null,
    ) = call(mapOf(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE to who), reader, entityRef, limit, cursor)

    private fun assertEnvelope(
        response: ResponseEntity<*>,
        e: ClosedErrorCode,
    ) {
        response.statusCode.value() shouldBe e.httpStatus
        response.headers.getFirst("Content-Type") shouldBe Problems.CONTENT_TYPE
        val text = response.body as String
        JsonParserFactory.getJsonParser().parseMap(text)["code"] shouldBe e.code
        text shouldNotContain "items"
        text shouldNotContain "unpaired"
    }

    @Test
    fun `INV-AC-29929 the key of the pinned contract is reconciliation view and the catalogue lists roles for it`() {
        key shouldBe "reconciliation.view"
        OperationRoles.rolesFor(DeploymentForm.SAAS, key).isNotEmpty() shouldBe true
    }

    @Test
    fun `INV-AC-29929 an allowed person gets every member of the view and the decisions are as bound`() {
        val response = personCall()

        response.statusCode.value() shouldBe 200
        val page = response.body!!
        page.items.map { it.docUuid } shouldBe listOf(UUID.fromString(pairedDoc))
        page.items
            .single()
            .purchase.entityRef shouldBe "E2"
        page.unpaired.orEmpty().map { it.docUuid } shouldBe listOf(UUID.fromString(lonelyDoc))
        reads shouldBe 1
        recorded.first().entityRef shouldBe "E1"
        recorded.map { it.entityRef } shouldBe listOf("E1", "E2")
        recorded.forEach {
            it.tenant shouldBe tenantId
            it.principal shouldBe Principal(actor, PrincipalKind.HUMAN)
            it.action shouldBe key
        }
    }

    @Test
    fun `INV-AC-29929 a counterpart refused, degraded, failing or outside the current set leaves the pair out`() {
        decide = { request ->
            when (request.entityRef) {
                "E3" -> AuthorityDecision(false, DecisionSource.LOCAL, DecisionReason.NO_GRANT)
                "E4" -> AuthorityDecision(true, DecisionSource.DEGRADED, DecisionReason.GRANTED)
                "E5" -> error("replica down")
                else -> granted()
            }
        }
        listOf("E3", "E4", "E5", "E6").forEach { other ->
            recorded.clear()
            val who = person(entities = setOf("E1", "E2", "E3", "E4", "E5"))
            val page = personCall(who, readerOf(other)).body!!
            page.items shouldBe emptyList()
            // the records of the left-out pair are never listed; only the record with no counterpart is
            page.unpaired.orEmpty().map { it.docUuid } shouldBe listOf(UUID.fromString(lonelyDoc))
            // E6 is outside the person's set: no decision is asked for it.
            recorded.map { it.entityRef }.contains("E6") shouldBe false
        }
        val page = personCall(reader = readerOf("E2", "E3", "E4", "E5", "E6")).body!!
        page.items.map { it.purchase.entityRef } shouldBe listOf("E2")
    }

    @Test
    fun `INV-AC-29929 a path refusal is 403 with zero reads`() {
        decide = { AuthorityDecision(false, DecisionSource.LOCAL, DecisionReason.NO_GRANT) }
        assertEnvelope(personCall(), ClosedErrorCode.ACCESS_DENIED)
        recorded.size shouldBe 1
        reads shouldBe 0
    }

    @Test
    fun `INV-AC-29929 an entity outside the current set is 404 with no decision and zero reads`() {
        assertEnvelope(personCall(person(entities = setOf("E2"))), ClosedErrorCode.NOT_FOUND)
        recorded.size shouldBe 0
        reads shouldBe 0
        // A set that is not current never narrows the path.
        personCall(person(entities = setOf("E2"), current = false)).statusCode.value() shouldBe 200
    }

    @Test
    fun `INV-AC-29929 no principal or a machine principal only is 401 with no decision and zero reads`() {
        assertEnvelope(call(emptyMap()), ClosedErrorCode.UNAUTHENTICATED)
        val machine = MachinePrincipalFixtures.machine("p1", tenantId, MachineEntityCoverage.Entity("E1"), "reporting")
        assertEnvelope(
            call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to machine)),
            ClosedErrorCode.UNAUTHENTICATED,
        )
        assertEnvelope(
            call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to Principal(actor, PrincipalKind.HUMAN))),
            ClosedErrorCode.UNAUTHENTICATED,
        )
        recorded.size shouldBe 0
        reads shouldBe 0
    }

    @Test
    fun `INV-AC-29929 a refused limit or cursor is 400 and only the reconciliation view key is asked`() {
        val response = personCall(limit = 0)
        response.statusCode.value() shouldBe ClosedErrorCode.CONTRACT_VIOLATION.httpStatus
        (response as ResponseEntity<*>).body.toString() shouldNotContain "items"
        personCall(cursor = "not-a-cursor").statusCode.value() shouldBe 400
        recorded.forEach {
            it.action shouldBe key
            it.action shouldBe "reconciliation.view"
        }
        val lookAlikes = setOf("machine.reconciliation.read", "reconciliation.views")
        recorded.none { it.action in lookAlikes } shouldBe true
    }
}
