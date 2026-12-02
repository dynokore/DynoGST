package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.http.ReturnsController
import com.dynokore.gst.reconciliation.adapters.http.UPLOAD_GST_RETURN_PERMISSION
import com.dynokore.gst.reconciliation.application.returns.GstReturnRecordedPublisher
import com.dynokore.gst.reconciliation.application.returns.ReturnRecords
import com.dynokore.gst.reconciliation.application.returns.RunTrigger
import com.dynokore.gst.reconciliation.application.returns.StoredReturn
import com.dynokore.gst.reconciliation.application.returns.UploadGstReturn
import com.dynokore.gst.reconciliation.contract.model.GstReturnBox
import com.dynokore.gst.reconciliation.contract.model.GstReturnRecord
import com.dynokore.gst.reconciliation.contract.model.UploadGstReturnRequest
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.identity.MachineTokenFilter
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.json.JsonParserFactory
import org.springframework.http.ResponseEntity
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** INV-AC-29695 (INV-T-29698, INV-REQ-653): the decision of `uploadGstReturn` on the path entity, fakes only. */
class UploadGstReturnAuthorityTest {
    private val tenantId = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"))

    /** The key the contract names for the operation, read from the contract resource, not retyped. */
    private val key: String =
        checkNotNull(javaClass.classLoader.getResource("gst/contracts/reconciliation/openapi.yaml"))
            .readText()
            .substringAfter("operationId: uploadGstReturn")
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
    private var transactions = 0
    private var useCaseCalls = 0

    private val authority =
        ReconciliationReadAuthority { principal, permissionKey, entityRef ->
            asks += Ask(principal, permissionKey, entityRef)
            allow
        }

    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = tenantId

            override fun currentActor(): String = "U1"

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }
    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                transactions++
                return block()
            }
        }

    private val records =
        object : ReturnRecords {
            override fun recorded(
                tenant: String,
                entityRef: String,
                periodRef: String,
            ): List<StoredReturn> {
                useCaseCalls++
                return emptyList()
            }

            override fun insertIfAbsent(
                tenant: String,
                entityRef: String,
                periodRef: String,
                stored: StoredReturn,
            ): Boolean = true
        }

    private val body =
        UploadGstReturnRequest(
            version = 1,
            formType = UploadGstReturnRequest.FormType.F5,
            filedAt = OffsetDateTime.parse("2026-04-20T08:00:00Z"),
            boxes = listOf(GstReturnBox("1", BigDecimal("100.00"))),
            filingAcknowledgement = "ACK-1",
            preparer = "Preparer P",
        )

    private fun request(attributes: Map<String, Any?>): HttpServletRequest =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
            if (method.name == "getAttribute") attributes[args?.get(0)] else null
        } as HttpServletRequest

    private fun call(attributes: Map<String, Any?>): ResponseEntity<*> {
        val beans = DefaultListableBeanFactory()
        beans.registerSingleton("request", request(attributes))
        val controller =
            ReturnsController(
                UploadGstReturn(
                    records,
                    GstReturnRecordedPublisher { _, _, _, _ -> },
                    RunTrigger { _, _, _, _ -> },
                    Clock.systemUTC(),
                ),
                runner,
                tenants,
                authority,
                beans.getBeanProvider(HttpServletRequest::class.java),
                DiscardingAuditWriter,
            )
        return controller.uploadGstReturn("E1", "2026-Q3", body)
    }

    private fun assertEnvelope(
        response: ResponseEntity<*>,
        e: ClosedErrorCode,
    ) {
        response.statusCode.value() shouldBe e.httpStatus
        response.headers.getFirst("Content-Type") shouldBe Problems.CONTENT_TYPE
        val parsed = JsonParserFactory.getJsonParser().parseMap(response.body as String)
        parsed["code"] shouldBe e.code
        parsed["type"] shouldBe Problems.typeOf(e.code)
    }

    private fun assertNothingRan() {
        transactions shouldBe 0
        useCaseCalls shouldBe 0
    }

    @Test
    fun `INV-AC-29695 the key of the contract is machine gst-return-figures upload`() {
        key shouldBe "machine.gst-return-figures.upload"
        UPLOAD_GST_RETURN_PERMISSION shouldBe key
    }

    @Test
    fun `INV-AC-29695 an allowed machine principal reaches the use case once after exactly one decision`() {
        val principal = machinePrincipal()
        val response = call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to principal))

        response.statusCode.value() shouldBe 201
        (response.body as GstReturnRecord).entityRef shouldBe "E1"
        asks.size shouldBe 1
        (asks.single().principal === principal) shouldBe true
        asks.single().key shouldBe key
        asks.single().entityRef shouldBe "E1"
        transactions shouldBe 1
        useCaseCalls shouldBe 1
    }

    @Test
    fun `INV-AC-29695 a refusal is 403 with the envelope, no transaction and no use case call`() {
        allow = false
        assertEnvelope(
            call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to machinePrincipal())),
            ClosedErrorCode.ACCESS_DENIED,
        )
        asks.size shouldBe 1
        assertNothingRan()
    }

    @Test
    fun `INV-AC-29695 no principal is 401 with no decision, no transaction and no use case call`() {
        assertEnvelope(call(emptyMap()), ClosedErrorCode.UNAUTHENTICATED)
        asks.size shouldBe 0
        assertNothingRan()
    }

    @Test
    fun `INV-AC-29695 a bound end-user principal only is 401 with no decision and no use case call`() {
        val user = EndUserPrincipal("U7", tenantId, setOf(EntityRef("E1")), true)
        assertEnvelope(
            call(mapOf(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE to user)),
            ClosedErrorCode.UNAUTHENTICATED,
        )
        asks.size shouldBe 0
        assertNothingRan()
    }

    @Test
    fun `INV-AC-29695 a non-MACHINE principal in the machine attribute is 401 with no decision`() {
        listOf(PrincipalKind.HUMAN, PrincipalKind.CONSENT_AGENT).forEach {
            assertEnvelope(
                call(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to Principal("U7", it))),
                ClosedErrorCode.UNAUTHENTICATED,
            )
        }
        asks.size shouldBe 0
        assertNothingRan()
    }

    @Test
    fun `INV-AC-29695 the pinned catalogue lists roles for the key in every form and none for the look-alike`() {
        DeploymentForm.entries.forEach { form ->
            OperationRoles.rolesFor(form, UPLOAD_GST_RETURN_PERMISSION).isNotEmpty() shouldBe true
            OperationRoles.rolesFor(form, "machine.gst-return-figures.uploads").isEmpty() shouldBe true
        }
    }
}
