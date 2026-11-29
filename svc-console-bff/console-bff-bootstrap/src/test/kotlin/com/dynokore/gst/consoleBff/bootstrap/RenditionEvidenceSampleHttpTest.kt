package com.dynokore.gst.consoleBff.bootstrap

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.dynokore.gst.consoleBff.adapters.authz.CatalogueReadPermissions
import com.dynokore.gst.consoleBff.adapters.authz.ConsoleReadAuthorisationFilter
import com.dynokore.gst.consoleBff.adapters.clients.PayloadSampleMetaClient
import com.dynokore.gst.consoleBff.adapters.clients.PayloadSampleRecordClient
import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.renditionevidence.AttestationRecord
import com.dynokore.gst.consoleBff.application.renditionevidence.EvidencePage
import com.dynokore.gst.consoleBff.application.renditionevidence.GetEntityRenditionEvidence
import com.dynokore.gst.consoleBff.application.renditionevidence.GetEntityRenditionEvidenceWithSamples
import com.dynokore.gst.consoleBff.application.renditionevidence.GetRenditionSampleContent
import com.dynokore.gst.consoleBff.application.renditionevidence.PageReply
import com.dynokore.gst.consoleBff.application.renditionevidence.SampleCheckArtefactRecord
import com.dynokore.platform.serviceruntime.client.InternalRestClientAutoConfiguration
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.logging.CorrelationId
import com.dynokore.platform.serviceruntime.logging.TraceParent
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry
import com.dynokore.platform.serviceruntime.resilience.ResilientEdge
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentEndUserToken
import com.dynokore.platform.serviceruntime.resilience.http.DeadlinePropagationInterceptor
import com.dynokore.platform.serviceruntime.resilience.http.EndUserTokenPropagationInterceptor
import com.dynokore.platform.serviceruntime.tracing.CurrentTraceParent
import com.dynokore.platform.tenancykernel.TenantId
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.MediaType
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.validation.beanvalidation.MethodValidationPostProcessor
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

private const val KEY = "rendition-evidence.view"
private const val FIXTURE_ROLE = "fixture-holder"
private const val ENTITY = "ENT-0001"
private const val CHECK = "chk-0001"
private const val CHECKED_BY = "5b1f7c0e-2d4a-4c55-9a3e-0c1d2e3f4a5b"
private const val VECTOR_SHA = "e5c62df5dab5c87b6a015ef3d43597074d1eec433b15f51aec63b8582d0e4ab4"
private const val BEARER = "Bearer inbound-2010"
private const val LIST = "/bff/entities/$ENTITY/rendition-evidence"
private const val OWNER_PATH = "/internal/v1/payload/entities/$ENTITY/rendition-sample-checks"
private val VECTOR_BYTES = "%PDF-1.4\n".toByteArray(Charsets.US_ASCII)
private val RECORDED_AT: Instant = Instant.parse("2026-03-20T03:21:00Z")
private val SAMPLE_MEMBERS =
    setOf(
        "checkId",
        "entityRef",
        "scenario",
        "submissionType",
        "sampleSha256",
        "result",
        "textFound",
        "missingWording",
        "checkedAt",
        "checkedBy",
    )

private const val METADATA = "/metadata"

private fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

class SampleHttpClock : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = Instant.parse("2026-11-26T10:00:00Z")
}

/** One stored sample check as payload-svc holds it; [bytes] and [sha] are independent so that they can differ. */
data class StoredSample(
    val checkId: String,
    val bytes: ByteArray,
    val result: String,
    val checkedAt: String,
    val checkedBy: String,
    val sha: String = sha256(bytes),
    val entityRef: String = ENTITY,
    val recordCheckId: String = checkId,
    val submissionType: String = "TYPE_2",
    val findingCode: String? = if (result == "FAILED") "PAY-014" else null,
    val missingWording: String = if (result == "FAILED") """["Buyer Created Tax Invoice"]""" else "[]",
) {
    val members: String
        get() =
            """"checkId":"$recordCheckId","entityRef":"$entityRef","scenario":"SELF_BILLING",""" +
                """"submissionType":"$submissionType","sampleSha256":"$sha","result":"$result",""" +
                """"textFound":true,"missingWording":$missingWording,"checkedAt":"$checkedAt",""" +
                """"checkedBy":"$checkedBy"""" + findingCode?.let { ""","findingCode":"$it"""" }.orEmpty()
}

data class SampleRequestSeen(
    val path: String,
    val authorization: String?,
    val deadline: String?,
)

/** A stub payload-svc: both reads of the checks it stores, and every request it got. */
class SamplePayloadStub : AutoCloseable {
    val stored = mutableMapOf<String, StoredSample>()
    val failures = mutableMapOf<String, Int>()
    var open = true
    val seen = CopyOnWriteArrayList<SampleRequestSeen>()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { answer(it) }
            start()
        }
    val url = "http://127.0.0.1:${server.address.port}"

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        seen +=
            SampleRequestSeen(
                path,
                exchange.requestHeaders.getFirst("Authorization"),
                exchange.requestHeaders.getFirst(Deadline.HEADER_NAME),
            )
        val metadata = path.endsWith(METADATA)
        val checkId = path.removeSuffix(METADATA).substringAfterLast('/')
        val check = stored[checkId]
        val status = failures[checkId] ?: if (check == null) 404 else 200
        val text =
            if (status == 200 && check != null) {
                val content = Base64.getEncoder().encodeToString(check.bytes)
                val bytes = if (metadata) "" else ""","sampleContent":"$content","artefactBytes":"eyJhIjoxfQ==""""
                """{"check":{${check.members}$bytes},"standing":{"open":$open}}"""
            } else {
                """{"code":"OWN-$status","title":"owner title $status","detail":"owner detail $status"}"""
            }
        val body = text.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.write(body)
        exchange.close()
    }

    override fun close() = server.stop(0)
}

/** The routes, the replica, the stub owners and the helpers of [RenditionEvidenceSampleHttpTest]. */
open class RenditionEvidenceSampleHttpFixture {
    protected val clock = SampleHttpClock()
    protected val payload = SamplePayloadStub()
    protected val json = JsonMapper.builder().build()
    protected val tenant = TenantId.of("11111111-1111-1111-1111-111111111111")
    protected val askedKeys = mutableListOf<String>()
    protected val replica =
        AuthorityReplica(
            clock,
            OperationRoleMap { key ->
                askedKeys += key
                if (key == KEY) mapOf(FIXTURE_ROLE to CellAllowance.PERMITTED) else emptyMap()
            },
        )

    protected val earlier =
        StoredSample("chk-0000", "%PDF-1.7 earlier\n".toByteArray(), "PASSED", "2025-12-18T01:00:00Z", "user-earlier")
    protected val vector =
        StoredSample(CHECK, VECTOR_BYTES, "FAILED", "2026-03-20T03:20:00Z", CHECKED_BY, sha = VECTOR_SHA)

    protected val attestations =
        mutableListOf(
            AttestationRecord("TAX_INVOICE", "AGENT", "user-first", Instant.parse("2025-10-01T02:00:00Z"), 1),
            AttestationRecord("TAX_INVOICE", "SELF", "user-second", Instant.parse("2026-04-02T03:00:00Z"), 2),
        )
    protected val artefacts = mutableListOf<SampleCheckArtefactRecord>()
    protected var ownerReads = 0

    protected val client = internalClientContext()
    protected val log = ListAppender<ILoggingEvent>()
    protected val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    protected var rootLevel: Level? = null

    @BeforeEach
    fun start() {
        store(earlier)
        store(vector)
        rootLevel = rootLogger.level
        rootLogger.level = Level.INFO
        log.start()
        rootLogger.addAppender(log)
        replica.onSnapshotComplete(1)
    }

    @AfterEach
    fun stop() {
        rootLogger.detachAppender(log)
        rootLogger.level = rootLevel
        client.close()
        payload.close()
    }

    protected fun artefact(checkId: String) =
        SampleCheckArtefactRecord("SAMPLE_CHECK", "$ENTITY/$checkId", "a".repeat(64), RECORDED_AT)

    protected fun store(check: StoredSample) {
        payload.stored[check.checkId] = check
        artefacts += artefact(check.checkId)
    }

    protected fun change(
        checkId: String,
        changed: (StoredSample) -> StoredSample,
    ) {
        payload.stored[checkId] = changed(payload.stored.getValue(checkId))
    }

    protected fun internalClientContext() =
        AnnotationConfigApplicationContext().apply {
            registerBean(
                "endUserToken",
                ClientHttpRequestInterceptor::class.java,
                Supplier { EndUserTokenPropagationInterceptor() },
            )
            registerBean(
                "deadline",
                ClientHttpRequestInterceptor::class.java,
                Supplier { DeadlinePropagationInterceptor(clock) },
            )
            register(InternalRestClientAutoConfiguration::class.java)
            refresh()
        }

    protected fun builder() = client.getBean("internalRestClientBuilder", RestClient.Builder::class.java)

    protected val passThrough =
        ResilienceRegistry {
            object : ResilientEdge {
                override fun <T> execute(
                    deadline: Deadline,
                    onCallNotPermitted: () -> T,
                    onConnectFailure: () -> T,
                    onTimeout: () -> T,
                    block: () -> T,
                ): T = block()
            }
        }

    protected fun controller(): RenditionEvidenceController {
        val environment = MockEnvironment().withProperty("console.payload-svc-url", payload.url)
        val configuration = RenditionEvidenceConfiguration()
        val pages =
            GetEntityRenditionEvidence(
                { _, _, _ ->
                    ownerReads++
                    PageReply.Ok(EvidencePage(attestations.toList(), null))
                },
                { _, _, _ ->
                    ownerReads++
                    PageReply.Ok(EvidencePage(artefacts.toList(), null))
                },
            )
        val metaClient = PayloadSampleMetaClient(builder(), passThrough, clock, environment)
        val recordClient = PayloadSampleRecordClient(builder(), passThrough, clock, environment)
        return configuration.renditionEvidenceController(
            configuration.getEntityRenditionEvidenceWithSamples(pages, metaClient),
            configuration.getRenditionSampleContent(recordClient),
            OverridesProblemMapper(),
        )
    }

    protected fun grant(entity: String = ENTITY) {
        replica.accept(
            AuthorityChanged(
                tenant,
                "U1",
                2,
                AuthorityRecord.RoleGrantRecord(
                    "g-$entity",
                    RoleGrantState.ACTIVE,
                    RoleGrant(FIXTURE_ROLE, GrantScope.ENTITY, entity, clock.instant().minusSeconds(60)),
                ),
            ),
        )
    }

    protected fun filtered(controller: Any = controller()): MockMvc =
        MockMvcBuilders
            .standaloneSetup(controller)
            .addFilters<StandaloneMockMvcBuilder>(
                ConsoleReadAuthorisationFilter(CatalogueReadPermissions(), replica, clock),
            ).build()

    protected fun bare(): MockMvc = MockMvcBuilders.standaloneSetup(controller()).build()

    /** One inbound request with its context bound on the calling thread, as the inbound filters bind it. */
    protected fun call(
        path: String,
        mvc: MockMvc = filtered(),
        principal: String? = "U1",
        tenantId: String? = tenant.toString(),
    ): MvcResult {
        val request = get(path).accept(MediaType.ALL).header("Authorization", BEARER)
        principal?.let { request.requestAttr(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, it) }
        tenantId?.let { request.requestAttr(ConsoleSessionFilter.TENANT_ATTRIBUTE, it) }
        return CurrentEndUserToken.callWith(BEARER) {
            CurrentDeadline.callWith(Deadline.after(java.time.Duration.ofSeconds(5), clock)) {
                mvc.perform(request).andReturn()
            }
        }
    }

    protected fun body(result: MvcResult): JsonNode = json.readTree(result.response.contentAsString)

    protected fun names(node: JsonNode) = node.propertyNames().toSet()

    /** Every property name at any depth. */
    protected fun allNames(node: JsonNode): List<String> =
        node.propertyNames().toList() + node.values().flatMap { allNames(it) }

    protected fun list(): JsonNode {
        val result = call(LIST)
        result.response.status shouldBe 200
        return body(result)
    }

    protected fun items(answer: JsonNode): List<JsonNode> = answer["sampleChecks"]["items"].values().toList()

    protected fun content(checkId: String) = "/bff/entities/$ENTITY/rendition-sample-checks/$checkId/content"

    protected fun metadataRequests() = payload.seen.filter { it.path.endsWith(METADATA) }

    protected fun recordRequests() = payload.seen.filterNot { it.path.endsWith(METADATA) }

    protected fun assertProblem(
        result: MvcResult,
        status: Int,
        code: String,
    ) {
        result.response.status shouldBe status
        result.response.contentType shouldContain Problems.CONTENT_TYPE
        val problem = body(result)
        problem["code"].asString() shouldBe code
        // no page and no byte
        for (name in listOf("attestations", "sampleChecks", "standing", "sampleContent", "sampleSha256", "checkId")) {
            allNames(problem).count { it == name } shouldBe 0
        }
        assertNoSampleBytes(result.response.contentAsString)
    }

    protected fun assertNoSampleBytes(text: String) {
        for (check in payload.stored.values) {
            text shouldNotContain Base64.getEncoder().encodeToString(check.bytes)
            text shouldNotContain String(check.bytes).trim()
        }
    }

    protected fun assertOwnerUnavailable(result: MvcResult) =
        assertProblem(result, 503, ClosedErrorCode.SERVICE_NOT_READY.code)

    protected fun assertInternalError(result: MvcResult) =
        assertProblem(result, 500, ClosedErrorCode.INTERNAL_ERROR.code)

    protected fun assertRelayed(
        result: MvcResult,
        status: Int,
    ) {
        assertProblem(result, status, "OWN-$status")
        body(result)["title"].asString() shouldBe "owner title $status"
        body(result)["detail"].asString() shouldBe "owner detail $status"
    }

    protected fun errors(): List<String> = log.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    protected fun assertNoSampleBytesLogged() {
        val text =
            log.list.joinToString("\n") { event ->
                val arguments = event.argumentArray.orEmpty().joinToString { it.toString() }
                "${event.formattedMessage} $arguments ${event.throwableProxy?.message.orEmpty()}"
            }
        assertNoSampleBytes(text)
    }
}

/**
 * INV-AC-2010: both read routes of the rendition evidence with the real read filter, a scripted replica, fake tenancy
 * and evidence reads and a stub payload-svc behind the two real payload clients. The use cases and the controller are
 * built by the bean methods of [RenditionEvidenceConfiguration], so the shipped wiring and read executor are in the
 * chain. The clients use the bean `internalRestClientBuilder` with the end-user token and deadline interceptors.
 */
class RenditionEvidenceSampleHttpTest : RenditionEvidenceSampleHttpFixture() {
    @Test
    fun `INV-AC-2010 every attestation and sample check is returned with its record and the PAY-014 finding`() {
        grant()
        val answer = list()
        names(answer) shouldBe setOf("attestations", "sampleChecks", "standing")
        names(answer["standing"]) shouldBe setOf("open")
        answer["standing"]["open"].booleanValue() shouldBe true
        val attested = answer["attestations"]["items"].values().toList()
        attested.map { it["attestedBy"].asString() } shouldBe listOf("user-first", "user-second")
        attested.map { Instant.parse(it["attestedAt"].asString()) } shouldBe attestations.map { it.attestedAt }
        val checks = items(answer)
        checks.size shouldBe 2
        for (item in checks) {
            names(item) shouldBe setOf("artefactType", "reference", "hash", "recordedAt", "sample")
            item["artefactType"].asString() shouldBe "SAMPLE_CHECK"
            item["hash"].asString() shouldBe "a".repeat(64)
            Instant.parse(item["recordedAt"].asString()) shouldBe RECORDED_AT
        }
        checks.map { it["reference"].asString() } shouldBe listOf("$ENTITY/chk-0000", "$ENTITY/$CHECK")
        assertSampleRecords(checks[0]["sample"], checks[1]["sample"])
        allNames(answer).filter { it == "sampleContent" || it == "artefactBytes" } shouldBe emptyList()
        // one metadata read per item and no byte-bearing read
        metadataRequests().map { it.path }.sorted() shouldBe
            listOf("chk-0000", CHECK).map { "$OWNER_PATH/$it$METADATA" }
        recordRequests() shouldBe emptyList()
        askedKeys.toSet() shouldBe setOf(KEY)
    }

    private fun assertSampleRecords(
        passed: JsonNode,
        failed: JsonNode,
    ) {
        names(passed) shouldBe SAMPLE_MEMBERS
        passed["result"].asString() shouldBe "PASSED"
        passed["checkedBy"].asString() shouldBe "user-earlier"
        passed["sampleSha256"].asString() shouldBe earlier.sha
        names(failed) shouldBe SAMPLE_MEMBERS + "findingCode"
        failed["checkId"].asString() shouldBe CHECK
        failed["entityRef"].asString() shouldBe ENTITY
        failed["scenario"].asString() shouldBe "SELF_BILLING"
        failed["submissionType"].asString() shouldBe "TYPE_2"
        failed["sampleSha256"].asString() shouldBe VECTOR_SHA
        failed["result"].asString() shouldBe "FAILED"
        failed["findingCode"].asString() shouldBe "PAY-014"
        failed["missingWording"].values().map { it.asString() } shouldBe listOf("Buyer Created Tax Invoice")
        failed["textFound"].booleanValue() shouldBe true
        Instant.parse(failed["checkedAt"].asString()) shouldBe Instant.parse("2026-03-20T03:20:00Z")
        failed["checkedBy"].asString() shouldBe CHECKED_BY
    }

    @Test
    fun `INV-AC-2010 the content of each check is its stored bytes, which hash to the sha of the list item`() {
        grant()
        val shas = items(list()).associate { it["sample"]["checkId"].asString() to it["sample"]["sampleSha256"] }
        for (check in listOf(earlier, vector)) {
            payload.seen.clear()
            val result = call(content(check.checkId))
            result.response.status shouldBe 200
            val answer = body(result)
            names(answer) shouldBe setOf("checkId", "sampleSha256", "sampleContent")
            answer["checkId"].asString() shouldBe check.checkId
            val bytes = Base64.getDecoder().decode(answer["sampleContent"].asString())
            bytes.toList() shouldBe check.bytes.toList()
            sha256(bytes) shouldBe shas.getValue(check.checkId).asString()
            answer["sampleSha256"].asString() shouldBe sha256(bytes)
            // one byte-bearing read and no metadata read
            payload.seen.map { it.path } shouldBe listOf("$OWNER_PATH/${check.checkId}")
        }
        body(call(content(CHECK)))["sampleContent"].asString() shouldBe "JVBERi0xLjQK"
        VECTOR_BYTES.size shouldBe 9
    }

    @Test
    fun `INV-AC-2010 after a later PASSED check the standing is closed and the FAILED check is still returned`() {
        grant()
        list()["standing"]["open"].booleanValue() shouldBe true
        store(
            StoredSample("chk-0002", "%PDF-1.7 later\n".toByteArray(), "PASSED", "2026-06-19T02:00:00Z", "user-later"),
        )
        payload.open = false
        val answer = list()
        answer["standing"]["open"].booleanValue() shouldBe false
        items(answer).map { it["sample"]["result"].asString() } shouldBe listOf("PASSED", "FAILED", "PASSED")
        items(answer)[1]["sample"]["findingCode"].asString() shouldBe "PAY-014"
    }

    @Test
    fun `INV-AC-2010 the standing is the one payload-svc holds and is absent when no sample check is on the page`() {
        grant()
        // the page does not decide it: the checks outside the page may have another latest result
        payload.open = false
        list()["standing"]["open"].booleanValue() shouldBe false
        artefacts.removeAt(1)
        payload.open = true
        list()["standing"]["open"].booleanValue() shouldBe true
        artefacts.clear()
        names(list()) shouldBe setOf("attestations", "sampleChecks")
    }

    @Test
    fun `INV-AC-2010 the content route gives no bytes that differ from the hash, the list shows the stored hash`() {
        grant()
        change(CHECK) { it.copy(bytes = "%PDF-1.4 tampered\n".toByteArray()) }
        items(list())[1]["sample"]["sampleSha256"].asString() shouldBe VECTOR_SHA
        errors() shouldBe emptyList()
        assertInternalError(call(content(CHECK)))
        errors() shouldBe
            listOf("Sample check integrity failure: reference=$ENTITY/$CHECK rule=SAMPLE_SHA256_MATCH")
        assertNoSampleBytesLogged()
    }

    @Test
    fun `INV-AC-2010 an unavailable payload read gives owner-unavailable on both routes, no page and no bytes`() {
        grant()
        payload.failures[CHECK] = 500
        assertOwnerUnavailable(call(LIST))
        assertOwnerUnavailable(call(content(CHECK)))
        payload.close()
        assertOwnerUnavailable(call(LIST, filtered()))
        assertOwnerUnavailable(call(content("chk-0000")))
        errors() shouldBe emptyList()
    }

    @Test
    fun `INV-AC-2010 a non-holder gets 403 on both routes and no owner is read`() {
        for (path in listOf(LIST, content(CHECK))) {
            assertProblem(call(path), 403, ClosedErrorCode.ACCESS_DENIED.code)
        }
        // a grant on a look-alike entity is no grant on this one
        grant("ENT-00010")
        grant("ent-0001")
        for (path in listOf(LIST, content(CHECK))) {
            assertProblem(call(path), 403, ClosedErrorCode.ACCESS_DENIED.code)
        }
        payload.seen.toList() shouldBe emptyList()
        ownerReads shouldBe 0
        askedKeys.toSet() shouldBe setOf(KEY)
    }

    @Test
    fun `INV-AC-2010 a request without principal or tenant gives 401 on the content route and no payload read`() {
        for ((principal, tenantId) in listOf(null to tenant.toString(), "U1" to null, null to null)) {
            assertProblem(
                call(content(CHECK), bare(), principal, tenantId),
                401,
                ClosedErrorCode.UNAUTHENTICATED.code,
            )
        }
        payload.seen.toList() shouldBe emptyList()
    }

    @Test
    fun `INV-AC-2010 a checkId of another entity gives no bytes`() {
        grant()
        // the owner knows no such check of this entity
        assertRelayed(call(content("chk-other")), 404)
        // an owner that answers with the record of another entity anyway
        payload.stored["chk-other"] =
            vector.copy(checkId = "chk-other", recordCheckId = "chk-other", entityRef = "ENT-0002")
        assertInternalError(call(content("chk-other")))
        errors() shouldBe listOf("Sample check integrity failure: reference=$ENTITY/chk-other rule=ENTITY_REF")
        assertNoSampleBytesLogged()
    }

    @Test
    fun `INV-AC-2010 a path below the content route is not served`() {
        grant()
        val path = content(CHECK) + "/x"
        // behind the filter there is no permission key for it; without the filter there is no handler for it
        call(path).response.status shouldBe 403
        call(path, bare()).response.status shouldBe 404
        payload.seen.toList() shouldBe emptyList()
    }

    @Test
    fun `INV-AC-2010 behind the validation proxy both routes are served and a long checkId gives 400`() {
        grant()
        val validation =
            MethodValidationPostProcessor().apply {
                isProxyTargetClass = true
                afterPropertiesSet()
            }
        val proxy = validation.postProcessAfterInitialization(controller(), "renditionEvidenceController")
        AopUtils.isCglibProxy(proxy) shouldBe true
        val proxied = filtered(proxy)
        assertProblem(call(content("c".repeat(65)), proxied), 400, ClosedErrorCode.CONTRACT_VIOLATION.code)
        payload.seen.toList() shouldBe emptyList()
        call(content(CHECK), proxied).response.status shouldBe 200
        call(LIST, proxied).response.status shouldBe 200
    }

    private fun assertUnlisted(changes: List<(StoredSample) -> StoredSample>) {
        grant()
        for (changed in changes) {
            payload.stored[CHECK] = changed(vector)
            assertOwnerUnavailable(call(LIST))
        }
        payload.stored[CHECK] = vector
        items(list()).size shouldBe 2
    }

    @Test
    fun `INV-AC-2010 a submissionType outside the contract gives owner-unavailable and no page`() {
        assertUnlisted(
            listOf("TYPE_9", "type_2", "TYPE_2 ", "TYPE_20", "TYPE_1A,TYPE_2", "*", "").map { value ->
                { check: StoredSample -> check.copy(submissionType = value) }
            },
        )
    }

    @Test
    fun `INV-AC-2010 a result outside the contract gives owner-unavailable and no page`() {
        assertUnlisted(
            listOf("PENDING", "failed", "FAILED ", "PASSED,FAILED", "PASS", "").map { value ->
                { check: StoredSample -> check.copy(result = value) }
            },
        )
    }

    @Test
    fun `INV-AC-2010 a finding code the contract cannot carry gives owner-unavailable and is not left out`() {
        assertUnlisted(
            listOf("PAY-015", "pay-014", "PAY-014 ", "").map { value ->
                { check: StoredSample -> check.copy(findingCode = value) }
            },
        )
    }

    private data class Context(
        val thread: Thread,
        val deadline: Deadline?,
        val token: String?,
        val traceParent: TraceParent?,
        val correlation: CorrelationId?,
    )

    private fun contextOnExecutor(): Context {
        val seen = CompletableFuture<Context>()
        requestContextExecutor().execute {
            seen.complete(
                Context(
                    Thread.currentThread(),
                    CurrentDeadline.current(),
                    CurrentEndUserToken.current(),
                    CurrentTraceParent.current(),
                    CorrelationContext.currentCorrelationId(),
                ),
            )
        }
        return seen.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun `INV-AC-2010 the read executor binds the request context of the caller on a new virtual thread`() {
        val deadline = Deadline.after(java.time.Duration.ofSeconds(3), clock)
        val trace = TraceParent("00", "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "01")
        val correlation = CorrelationId("http:c-2010")
        val bound =
            CurrentDeadline.callWith(deadline) {
                CurrentEndUserToken.callWith(BEARER) {
                    CurrentTraceParent.callWith(trace) {
                        CorrelationContext.withCorrelation(correlation) {
                            listOf(contextOnExecutor(), contextOnExecutor())
                        }
                    }
                }
            }
        for (seen in bound) {
            seen.thread shouldNotBe Thread.currentThread()
            seen.thread.isVirtual shouldBe true
            seen.deadline shouldBe deadline
            seen.token shouldBe BEARER
            seen.traceParent shouldBe trace
            seen.correlation shouldBe correlation
        }
        // no thread is reused
        bound[0].thread shouldNotBe bound[1].thread
        val unbound = contextOnExecutor()
        unbound.thread shouldNotBe Thread.currentThread()
        listOf(unbound.deadline, unbound.token, unbound.traceParent, unbound.correlation) shouldBe List(4) { null }
        // one value alone is bound without the others
        val alone = CurrentEndUserToken.callWith(BEARER) { contextOnExecutor() }
        listOf(alone.deadline, alone.token, alone.traceParent, alone.correlation) shouldBe
            listOf(null, BEARER, null, null)
    }

    @Test
    fun `INV-AC-2010 every metadata read carries the token and the deadline of the inbound request`() {
        grant()
        repeat(10) { store(vector.copy(checkId = "chk-1$it", recordCheckId = "chk-1$it")) }
        list()
        metadataRequests().size shouldBe 12
        for (request in metadataRequests()) {
            request.authorization shouldBe BEARER
            request.deadline shouldNotBe null
            (request.deadline!!.toLong() in 1..5000) shouldBe true
        }
    }

    private fun mismatch(checkId: String) = change(checkId) { it.copy(recordCheckId = "chk-wrong") }

    private fun failureLine(checkId: String) =
        "Sample check integrity failure: reference=$ENTITY/$checkId rule=CHECK_ID"

    @Test
    fun `INV-AC-2010 a mismatching record is logged once whatever problem is answered`() {
        grant()
        store(vector.copy(checkId = "chk-0002", recordCheckId = "chk-0002"))
        mismatch(CHECK)
        for (status in listOf(403, 404, 400, 500)) {
            payload.failures["chk-0002"] = status
            log.list.clear()
            val result = call(LIST)
            if (status == 500) assertOwnerUnavailable(result) else assertRelayed(result, status)
            errors() shouldBe listOf(failureLine(CHECK))
            assertNoSampleBytesLogged()
        }
    }

    @Test
    fun `INV-AC-2010 two mismatching records give INTERNAL_ERROR and both are logged`() {
        grant()
        mismatch("chk-0000")
        mismatch(CHECK)
        assertInternalError(call(LIST))
        errors() shouldBe listOf(failureLine("chk-0000"), failureLine(CHECK))
        assertNoSampleBytesLogged()
    }

    @Test
    fun `INV-AC-2010 an owner 400, 403 or 404 of the payload read is relayed on each route`() {
        grant()
        for (status in listOf(400, 403, 404)) {
            payload.failures[CHECK] = status
            assertRelayed(call(LIST), status)
            assertRelayed(call(content(CHECK)), status)
        }
        errors() shouldBe emptyList()
    }

    @Test
    fun `INV-AC-2010 the composed application has one bean of each use case and one controller`(
        @TempDir dir: Path,
    ) {
        ConsoleContext.offline(dir).run { context ->
            context.startupFailure shouldBe null
            for (type in listOf(
                GetEntityRenditionEvidence::class.java,
                GetEntityRenditionEvidenceWithSamples::class.java,
                GetRenditionSampleContent::class.java,
                RenditionEvidenceController::class.java,
                PayloadSampleMetaClient::class.java,
                PayloadSampleRecordClient::class.java,
            )) {
                context.getBeansOfType(type).size shouldBe 1
            }
        }
    }
}
