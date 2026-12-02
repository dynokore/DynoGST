package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.reconciliation.adapters.http.AttestAuthority
import com.dynokore.gst.reconciliation.adapters.http.AttestationRefusal
import com.dynokore.gst.reconciliation.adapters.http.AttestationRefusalAdvice
import com.dynokore.gst.reconciliation.adapters.http.AuthorityReplicaReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.http.ExportAuthority
import com.dynokore.gst.reconciliation.adapters.http.PendingRetryAfter
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationController
import com.dynokore.gst.reconciliation.adapters.http.RunsController
import com.dynokore.gst.reconciliation.adapters.http.WorkPaperViewAuthority
import com.dynokore.gst.reconciliation.application.run.GetReconciliation
import com.dynokore.gst.reconciliation.application.run.GetRun
import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.ListRuns
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.gst.reconciliation.application.run.RecordedRun
import com.dynokore.gst.reconciliation.application.run.ReturnRecorded
import com.dynokore.gst.reconciliation.application.run.RunBox
import com.dynokore.gst.reconciliation.application.run.RunCursor
import com.dynokore.gst.reconciliation.application.run.RunItems
import com.dynokore.gst.reconciliation.application.run.RunReader
import com.dynokore.gst.reconciliation.application.run.RunSnapshot
import com.dynokore.gst.reconciliation.application.workpaper.AnnotateVariance
import com.dynokore.gst.reconciliation.application.workpaper.ArtefactRecordedPublisher
import com.dynokore.gst.reconciliation.application.workpaper.AttestWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.GetWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.RunAnnotations
import com.dynokore.gst.reconciliation.application.workpaper.RunAttestationWriter
import com.dynokore.gst.reconciliation.application.workpaper.RunAttestations
import com.dynokore.gst.reconciliation.application.workpaper.RunPreparers
import com.dynokore.gst.reconciliation.application.workpaper.SealWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.SealedRef
import com.dynokore.gst.reconciliation.application.workpaper.SealedWorkPapers
import com.dynokore.gst.reconciliation.application.workpaper.SingleAttestationPolicy
import com.dynokore.gst.reconciliation.application.workpaper.StoredAnnotation
import com.dynokore.gst.reconciliation.application.workpaper.WorkPaperSource
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportWorkPaper
import com.dynokore.gst.reconciliation.application.workpaper.export.RelaxedControlsSource
import com.dynokore.gst.reconciliation.application.workpaper.export.WorkPaperRenderer
import com.dynokore.gst.reconciliation.contract.model.ErrorEnvelope
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditedOperations
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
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
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * INV-AC-28612 (INV-T-28613): `getRun` and `listRuns` of [RunsController] and `getReconciliation` of
 * [ReconciliationController] over the replica read authority and fakes only. The read counters stand for the use
 * cases `ListRuns`, `GetRun` and `GetReconciliation`.
 */
@Suppress("TooManyFunctions", "LargeClass")
class ReadOperationsAuthorityTest {
    private val now = Instant.parse("2026-11-28T08:00:00Z")
    private val tenantId = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"))
    private val r1 = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
    private val unknown = UUID.fromString("00000000-0000-0000-0000-0000000000ff")

    private val spec: String =
        checkNotNull(javaClass.classLoader.getResource("gst/contracts/reconciliation/openapi.yaml")).readText()

    /** The key the contract names for [operationId], read from the contract resource, not retyped. */
    private fun keyOf(operationId: String): String =
        spec
            .substringAfter("operationId: $operationId")
            .substringAfter("permission: ")
            .lineSequence()
            .first()
            .trim()

    private val viewKey = keyOf("getRun")
    private val machineKey = keyOf("getReconciliation")

    /** The (key, entity) pairs the fake replica allows. */
    private var grants = setOf(viewKey to "E1")
    private var answer: ((AuthorizationRequest) -> AuthorityDecision)? = null
    private val asked = mutableListOf<AuthorizationRequest>()
    private var finds = 0
    private var pages = 0
    private var latests = 0

    private val snapshot =
        RunSnapshot(
            RecordedRun(r1.toString(), "E1", "P1", 2, now, "F5"),
            listOf(
                RunBox(
                    "1",
                    BigDecimal("100.00"),
                    BigDecimal("90.00"),
                    BigDecimal("10.00"),
                    emptyList(),
                    BigDecimal("10.00"),
                ),
            ),
            BigDecimal("10.00"),
            emptyList(),
            false,
        )

    private val reader =
        object : RunReader {
            override fun latest(
                tenant: String,
                entityRef: String,
                periodRef: String,
            ): RunSnapshot? {
                latests++
                return snapshot
            }

            override fun page(
                tenant: String,
                entityRef: String,
                periodRef: String,
                limit: Int,
                after: RunCursor?,
            ): List<RecordedRun> {
                pages++
                return listOf(snapshot.run)
            }

            override fun find(
                tenant: String,
                runId: String,
            ): RunSnapshot? {
                finds++
                return snapshot.takeIf { runId == r1.toString() }
            }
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

    private val authority =
        AuthorityReplicaReconciliationReadAuthority(
            { request, _ ->
                asked += request
                answer?.invoke(request)
                    ?: decision((request.action to request.entityRef) in grants, DecisionSource.LOCAL)
            },
            tenants,
        )

    private fun decision(
        allowed: Boolean,
        source: DecisionSource,
    ) = AuthorityDecision(allowed, source, if (allowed) DecisionReason.GRANTED else DecisionReason.NO_GRANT)

    private fun person(
        entities: Set<String> = setOf("E1"),
        current: Boolean = true,
    ) = EndUserPrincipal("U7", tenantId, entities.map(::EntityRef).toSet(), current)

    private fun machine(): Principal =
        MachinePrincipalFixtures.machine("p1", tenantId, MachineEntityCoverage.Entity("E1"), "reporting")

    private fun beans(attributes: Map<String, Any?>): DefaultListableBeanFactory {
        val request =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
                if (method.name == "getAttribute") attributes[args?.get(0)] else null
            } as HttpServletRequest
        return DefaultListableBeanFactory().apply { registerSingleton("request", request) }
    }

    @Suppress("LongMethod") // one constructor call of the controller under test
    private fun runs(attributes: Map<String, Any?>): RunsController {
        val annotations =
            object : RunAnnotations {
                override fun latest(
                    tenant: String,
                    runId: String,
                    box: String,
                ): StoredAnnotation? = null

                override fun all(
                    tenant: String,
                    runId: String,
                ): List<StoredAnnotation> = emptyList()

                override fun insert(
                    tenant: String,
                    stored: StoredAnnotation,
                ): Boolean = false
            }
        val attestations = RunAttestations { _, _ -> null }
        val useCase = GetWorkPaper(reader, annotations, attestations)
        val neverAudits =
            object : AuditedOperations {
                override fun <T> change(
                    entry: AuditEntry,
                    context: EventContext,
                    block: () -> T,
                ): T = error("this fixture never audits")

                override fun <T> read(
                    entry: AuditEntry,
                    context: EventContext,
                    block: () -> T,
                ): T = error("this fixture never audits")
            }
        return RunsController(
            ListRuns(reader),
            GetRun(reader),
            useCase,
            runner,
            tenants,
            AttestWorkPaper(
                reader,
                useCase,
                RunPreparers { _, _ -> null },
                SingleAttestationPolicy { _, _, _ -> null },
                attestations,
                RunAttestationWriter { _, _, _ -> error("this fixture never attests") },
                Clock.fixed(now, ZoneOffset.UTC),
            ),
            SealWorkPaper(
                WorkPaperSource { _, _ -> null },
                object : SealedWorkPapers {
                    override fun latest(
                        tenant: String,
                        runId: String,
                    ): SealedRef? = null

                    override fun put(
                        tenant: String,
                        entityRef: String,
                        runId: String,
                        sealVersion: Int,
                        bytes: ByteArray,
                    ): String = error("this fixture never seals")
                },
                ArtefactRecordedPublisher { _, _, _, _, _ -> error("this fixture never seals") },
            ),
            AttestAuthority { _, _, _ -> error("this fixture never attests") },
            beans(attributes).getBeanProvider(HttpServletRequest::class.java),
            ExportWorkPaper(
                useCase,
                annotations,
                RunItems { _, _ -> error("this fixture never exports") },
                RelaxedControlsSource { _, _, _ -> error("this fixture never exports") },
                WorkPaperRenderer { _, _ -> error("this fixture never exports") },
                Clock.fixed(now, ZoneOffset.UTC),
            ),
            ExportAuthority { _, _, _ -> error("this fixture never exports") },
            neverAudits,
            WorkPaperViewAuthority { _, _ -> error("this fixture never views a work-paper") },
            DiscardingAuditWriter,
            authority,
        )
    }

    private fun reconciliation(attributes: Map<String, Any?>): ReconciliationController {
        val unused =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(RunAnnotations::class.java)) { _, _, _ ->
                error("unused")
            } as RunAnnotations
        return ReconciliationController(
            GetReconciliation(reader, ReturnRecorded { _, _, _ -> true }),
            runner,
            tenants,
            PendingRetryAfter(1),
            AnnotateVariance(reader, unused, RunAttestations { _, _ -> null }, Clock.systemUTC()),
            GetRun(reader),
            ListIntraTenantPairs(PairingRecordsReader { _, _, _, _, _ -> error("this fixture never lists pairs") }),
            authority,
            beans(attributes).getBeanProvider(HttpServletRequest::class.java),
            DiscardingAuditWriter,
        )
    }

    /** The response of one call with a call deadline bound; a thrown refusal is rendered by the production advice. */
    private fun <T : Any> respond(block: () -> ResponseEntity<T>): ResponseEntity<*> =
        CurrentDeadline.callWith(
            Deadline.after(Duration.ofSeconds(2), Clock.fixed(now, ZoneOffset.UTC)),
        ) {
            try {
                block()
            } catch (refusal: AttestationRefusal) {
                AttestationRefusalAdvice().refuse(refusal)
            }
        }

    private fun userAttrs(principal: EndUserPrincipal? = person()) =
        mapOf<String, Any?>(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE to principal)

    private fun getRun(
        attributes: Map<String, Any?> = userAttrs(),
        run: UUID = r1,
    ) = respond { runs(attributes).getRun(run) }

    private fun listRuns(
        attributes: Map<String, Any?> = userAttrs(),
        entity: String = "E1",
    ) = respond { runs(attributes).listRuns(entity, "P1", 10, null) }

    private fun getReconciliation(attributes: Map<String, Any?>) =
        respond { reconciliation(attributes).getReconciliation("E1", "P1") }

    private fun assertEnvelope(
        response: ResponseEntity<*>,
        code: ClosedErrorCode,
    ) {
        response.statusCode.value() shouldBe code.httpStatus
        val text =
            when (val body = response.body) {
                is ErrorEnvelope -> {
                    body.code shouldBe code.code
                    body.type.toString() shouldBe Problems.typeOf(code.code)
                    body.toString()
                }

                else -> {
                    val text = body as String
                    JsonParserFactory.getJsonParser().parseMap(text).let {
                        it["code"] shouldBe code.code
                        it["type"] shouldBe Problems.typeOf(code.code)
                    }
                    text
                }
            }
        listOf(r1.toString(), "\"runId\"", "\"boxes\"", "\"items\"", "100.00").forEach { text shouldNotContain it }
    }

    private fun assertNoRead() {
        pages shouldBe 0
        latests shouldBe 0
    }

    @Test
    fun `INV-AC-28612 the keys are read from the contract`() {
        viewKey shouldBe "reconciliation.view"
        machineKey shouldBe "machine.reconciliation.read"
    }

    @Test
    fun `INV-AC-28612 getRun after an allow of the key on the run's entity returns the run after one decision`() {
        val response = getRun()
        response.statusCode.value() shouldBe 200
        asked.single().let {
            it.tenant shouldBe tenantId
            it.principal shouldBe Principal("U7", PrincipalKind.HUMAN)
            it.entityRef shouldBe "E1"
            it.action shouldBe viewKey
        }
    }

    @Test
    fun `INV-AC-28612 listRuns after an allow of the key on the entity returns the page after one decision`() {
        val response = listRuns()
        response.statusCode.value() shouldBe 200
        pages shouldBe 1
        asked.single().let {
            it.principal shouldBe Principal("U7", PrincipalKind.HUMAN)
            it.entityRef shouldBe "E1"
            it.action shouldBe viewKey
        }
    }

    @Test
    fun `INV-AC-28612 a denied person gets 403 with the envelope and no run field on getRun and listRuns`() {
        grants = emptySet()
        assertEnvelope(getRun(), ClosedErrorCode.ACCESS_DENIED)
        assertEnvelope(listRuns(), ClosedErrorCode.ACCESS_DENIED)
        asked.size shouldBe 2
        assertNoRead()
    }

    @Test
    fun `INV-AC-28612 no end-user principal is 401 with no decision on getRun and listRuns`() {
        assertEnvelope(getRun(emptyMap()), ClosedErrorCode.UNAUTHENTICATED)
        assertEnvelope(listRuns(emptyMap()), ClosedErrorCode.UNAUTHENTICATED)
        asked.size shouldBe 0
        finds shouldBe 0
        assertNoRead()
    }

    @Test
    fun `INV-AC-28612 a machine principal is refused 403 with no decision on getRun and listRuns`() {
        val attrs = mapOf<String, Any?>(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to machine())
        grants = setOf(viewKey to "E1", machineKey to "E1")
        assertEnvelope(getRun(attrs), ClosedErrorCode.ACCESS_DENIED)
        assertEnvelope(listRuns(attrs), ClosedErrorCode.ACCESS_DENIED)
        assertEnvelope(getRun(attrs + userAttrs()), ClosedErrorCode.ACCESS_DENIED)
        asked.size shouldBe 0
        finds shouldBe 0
        assertNoRead()
    }

    @Test
    fun `INV-AC-28612 an unknown run or an entity outside the current set is 404 with no decision`() {
        assertEnvelope(getRun(run = unknown), ClosedErrorCode.NOT_FOUND)
        assertEnvelope(getRun(userAttrs(person(entities = setOf("E2")))), ClosedErrorCode.NOT_FOUND)
        assertEnvelope(listRuns(userAttrs(person(entities = setOf("E2")))), ClosedErrorCode.NOT_FOUND)
        asked.size shouldBe 0
        assertNoRead()
    }

    @Test
    fun `INV-AC-28612 a caller allowed only a look-alike key or the key on another entity is refused`() {
        listOf(
            setOf("reconciliation.export" to "E1"),
            setOf("work-paper.view" to "E1"),
            setOf("reconciliation.views" to "E1"),
            setOf(viewKey to "E2"),
            setOf(machineKey to "E1"),
        ).forEach {
            grants = it
            assertEnvelope(getRun(), ClosedErrorCode.ACCESS_DENIED)
            assertEnvelope(listRuns(), ClosedErrorCode.ACCESS_DENIED)
        }
        assertNoRead()
    }

    @Test
    fun `INV-AC-28612 a deny, a DEGRADED answer, an exception and a missing deadline refuse every read`() {
        val failures: List<(AuthorizationRequest) -> AuthorityDecision> =
            listOf(
                { decision(false, DecisionSource.LOCAL) },
                { decision(true, DecisionSource.DEGRADED) },
                { error("replica down") },
            )
        failures.forEach { fail ->
            answer = fail
            assertEnvelope(getRun(), ClosedErrorCode.ACCESS_DENIED)
            assertEnvelope(listRuns(), ClosedErrorCode.ACCESS_DENIED)
            assertEnvelope(
                getReconciliation(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to machine())),
                ClosedErrorCode.ACCESS_DENIED,
            )
        }
        answer = null
        val noDeadline =
            try {
                runs(userAttrs()).getRun(r1)
            } catch (refusal: AttestationRefusal) {
                AttestationRefusalAdvice().refuse(refusal)
            }
        assertEnvelope(noDeadline, ClosedErrorCode.ACCESS_DENIED)
        assertNoRead()
        latests shouldBe 0
    }

    @Test
    fun `INV-AC-28612 getReconciliation asks the machine key once on the path entity and answers after the allow`() {
        grants = setOf(machineKey to "E1")
        val principal = machine()
        val response = getReconciliation(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to principal))
        response.statusCode.value() shouldBe 200
        latests shouldBe 1
        asked.size shouldBe 1
        (asked.single().principal === principal) shouldBe true
        asked.single().action shouldBe machineKey
        asked.single().entityRef shouldBe "E1"
    }

    @Test
    fun `INV-AC-28612 getReconciliation refusal is 403 with no use case call`() {
        grants = emptySet()
        assertEnvelope(
            getReconciliation(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to machine())),
            ClosedErrorCode.ACCESS_DENIED,
        )
        asked.size shouldBe 1
        latests shouldBe 0
    }

    @Test
    fun `INV-AC-28612 getReconciliation with no principal or a person allowed both keys is 401 and decides nothing`() {
        grants = setOf(viewKey to "E1", machineKey to "E1")
        assertEnvelope(getReconciliation(emptyMap()), ClosedErrorCode.UNAUTHENTICATED)
        assertEnvelope(getReconciliation(userAttrs()), ClosedErrorCode.UNAUTHENTICATED)
        listOf(PrincipalKind.HUMAN, PrincipalKind.CONSENT_AGENT).forEach {
            assertEnvelope(
                getReconciliation(mapOf(MachineTokenFilter.PRINCIPAL_ATTRIBUTE to Principal("U7", it))),
                ClosedErrorCode.UNAUTHENTICATED,
            )
        }
        asked.size shouldBe 0
        latests shouldBe 0
    }

    @Test
    fun `INV-AC-28612 the pinned catalogue lists roles for the view key in every form and none for the look-alike`() {
        DeploymentForm.entries.forEach { form ->
            OperationRoles.rolesFor(form, viewKey).isNotEmpty() shouldBe true
            OperationRoles.rolesFor(form, "reconciliation.views").isEmpty() shouldBe true
        }
    }
}
