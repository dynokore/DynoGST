package com.dynokore.gst.transport.bootstrap

import com.dynokore.gst.transport.adapters.TransportDb
import com.dynokore.gst.transport.adapters.persistence.jooq.tables.AttemptEgress.Companion.ATTEMPT_EGRESS
import com.dynokore.gst.transport.adapters.persistence.jooq.tables.Outbox
import com.dynokore.gst.transport.adapters.persistence.jooq.tables.SubmissionAttempt.Companion.SUBMISSION_ATTEMPT
import com.dynokore.gst.transport.adapters.persistence.jooq.tables.SubmissionPackage.Companion.SUBMISSION_PACKAGE
import com.dynokore.gst.transport.application.EntityAdapterAssignments
import com.dynokore.gst.transport.domain.AdapterId
import com.dynokore.gst.transport.domain.EntityRef
import com.dynokore.platform.serviceruntime.identity.WorkloadToken
import com.dynokore.platform.tenancykernel.TenantId
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the test AP does with the next requests: hand them to the simulator, refuse them, or hold them first. */
private enum class ApMode { FORWARD, UNPROCESSABLE, HOLD }

/**
 * The AP of the service under test: an HTTP server of the test in front of the certification-kit simulator. It keeps
 * every submission request it gets (path and body).
 */
private class TestAp : AutoCloseable {
    class Request(
        val path: String,
        val body: JsonNode,
    )

    val requests = CopyOnWriteArrayList<Request>()

    @Volatile
    var mode = ApMode.FORWARD
    val held = CountDownLatch(1)
    val release = CountDownLatch(1)
    private val pool = Executors.newCachedThreadPool()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { handle(it) }
            executor = pool
            start()
        }
    val url: String get() = "http://127.0.0.1:${server.address.port}"

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes()
        requests += Request(exchange.requestURI.path, JsonMapper.builder().build().readTree(body))
        val current = mode
        if (current == ApMode.UNPROCESSABLE) {
            reply(exchange, UNPROCESSABLE, """{"code":"AP-BAD","message":"refused by the test AP"}""".toByteArray())
            return
        }
        if (current == ApMode.HOLD) {
            held.countDown()
            check(release.await(HOLD_SECONDS, TimeUnit.SECONDS)) { "the held request was never released" }
        }
        val forwarded =
            HttpRequest
                .newBuilder(URI.create(ApSimulator.baseUrl + exchange.requestURI.path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        val answer = HttpClient.newHttpClient().send(forwarded, HttpResponse.BodyHandlers.ofByteArray())
        reply(exchange, answer.statusCode(), answer.body())
    }

    private fun reply(
        exchange: HttpExchange,
        status: Int,
        body: ByteArray,
    ) {
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    override fun close() {
        release.countDown()
        server.stop(0)
        pool.shutdownNow()
    }

    private companion object {
        const val UNPROCESSABLE = 422
        const val HOLD_SECONDS = 20L
    }
}

private class Doc(
    val uuid: UUID = UUID.randomUUID(),
    val version: Int = 1,
    val length: Int = 100,
    val declared: Int = length,
    val fill: Char = 'x',
) {
    fun json(): String {
        val payload = Base64.getEncoder().encodeToString(ByteArray(length) { fill.code.toByte() })
        return """{"docUuid":"$uuid","version":$version,"payload":"$payload","sizeBytes":$declared}"""
    }
}

private class Reply(
    val status: Int,
    val body: String,
) {
    fun json(): JsonNode = JsonMapper.builder().build().readTree(body)
}

private class Service(
    val harness: Harness,
    val port: Int,
    val ap: TestAp,
) {
    private val http = HttpClient.newHttpClient()
    val tenant: UUID = UUID.randomUUID()
    val user: String = TestPrincipals.register(tenant)

    init {
        harness.assign(tenant, E1, harness.primary)
        harness.assign(tenant, E2, harness.secondary)
    }

    private fun post(
        path: String,
        body: String,
        authorization: String,
        workload: String,
        vararg headers: Pair<String, String>,
    ): Reply {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Authorization", authorization)
                .header(WorkloadToken.HEADER_NAME, workload)
                .POST(HttpRequest.BodyPublishers.ofString(body))
        headers.forEach { (name, value) -> request.header(name, value) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return Reply(response.statusCode(), response.body())
    }

    fun bulk(
        ref: String,
        docs: List<Doc>,
        entity: String = E1,
        type: String = "380",
        caller: Pair<String, String> = user to SUBMISSION,
    ): Reply {
        val members = docs.joinToString(",") { it.json() }
        return post(
            "/internal/v1/transport/packages",
            """{"packageRef":"$ref","entityRef":"$entity","documentTypeCode":"$type","members":[$members]}""",
            caller.first,
            caller.second,
        )
    }

    fun single(
        doc: Doc,
        entity: String = E1,
    ): Reply {
        val payload = Base64.getEncoder().encodeToString("<Invoice/>".toByteArray())
        return post(
            "/internal/v1/transport/payloads",
            """{"docUuid":"${doc.uuid}","version":${doc.version},"payload":"$payload","entityRef":"$entity"}""",
            user,
            "W-submission",
        )
    }

    /** A `submitPayload` request whose body is exactly [body]. */
    fun rawSingle(body: String): Reply = post("/internal/v1/transport/payloads", body, user, SUBMISSION)

    /** A signed callback of the IRAS acknowledgement of [doc] to the adapter of E1. */
    fun acknowledge(doc: Doc): Reply {
        val id = "n-${UUID.randomUUID()}"
        val body =
            """{"apNotificationId":"$id","kind":"ACKNOWLEDGEMENT","docUuid":"${doc.uuid}",""" +
                """"version":${doc.version},"acknowledgementId":"IRAS-$id"}"""
        val timestamp = (System.currentTimeMillis() / MILLIS).toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET.toByteArray(), "HmacSHA256"))
        val signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal("$timestamp.$body".toByteArray()))
        return post(
            "/v1/ap/${harness.primary.value}/notifications",
            body,
            user,
            "W-submission",
            "X-AP-Timestamp" to timestamp,
            "X-AP-Signature" to signature,
        )
    }

    /** Every column of every attempt, egress and package row of [of], in a stable order. */
    fun rows(of: UUID = tenant): List<String> =
        harness.asTenant(of) {
            listOf(SUBMISSION_ATTEMPT, ATTEMPT_EGRESS, SUBMISSION_PACKAGE).flatMap { table ->
                harness.dsl
                    .selectFrom(table)
                    .fetch()
                    .map { row -> table.name + row.intoList().toString() }
                    .sorted()
            }
        }

    /** The attempt, egress and package row counts of the tenant. */
    fun counts(of: UUID = tenant): List<Int> =
        harness.asTenant(of) {
            listOf(SUBMISSION_ATTEMPT, ATTEMPT_EGRESS, SUBMISSION_PACKAGE).map { harness.dsl.fetchCount(it) }
        }

    /** The refusal [answer] has [status] and [code], and neither a row nor an AP request was added by [call]. */
    fun refusedWithNothing(
        status: Int,
        code: String,
        call: () -> Reply,
    ) {
        val before = rows()
        val sent = ap.requests.size
        val answer = call()
        answer.status shouldBe status
        answer.body shouldContain code
        rows() shouldBe before
        ap.requests.size shouldBe sent
    }

    companion object {
        const val E1 = "E-001"
        const val E2 = "E-002"
        const val SUBMISSION = "W-submission"
        const val SECRET = "callback-secret-0123456789"
        const val MILLIS = 1000L
    }
}

/**
 * `submitPackage` at the service boundary (INV-REQ-424, INV-REQ-553; INV-AC-24969, INV-AC-29529): the full TPL-18
 * context as a servlet application over the real schema, the runtime's filters in front of the generated controller.
 */
class SubmitPackageBoundaryTest {
    @BeforeEach
    fun reset() {
        ApSimulator.reset()
        Decisions.decide.set(0)
    }

    private fun serve(
        dir: Path,
        block: (Service) -> Unit,
    ) = TestAp().use { ap ->
        TransportContext.secrets(dir)
        val primary = AdapterId("p-${UUID.randomUUID().toString().take(UNIQUE)}")
        val secondary = AdapterId("s-${UUID.randomUUID().toString().take(UNIQUE)}")
        val secret = dir.resolve("transport/ap-callback-${primary.value}")
        Files.createDirectories(secret.parent)
        Files.writeString(secret, Service.SECRET)
        val properties =
            TransportContext.propertyValues(dir, TransportDb.jdbcUrl) +
                listOf(
                    "transport.ap.sandbox-endpoint=${ap.url}",
                    "transport.ap.timeout=PT${AP_TIMEOUT_SECONDS}S",
                    "transport.ap.adapters[0].id=${primary.value}",
                    "transport.ap.adapters[0].path=primary",
                    "transport.ap.adapters[1].id=${secondary.value}",
                    "transport.ap.adapters[1].path=secondary",
                    "service-runtime.workload-identity.callers[0].service=submission-svc",
                    "service-runtime.workload-identity.callers[0].subject=${NS}submission-svc",
                    "service-runtime.workload-identity.callers[1].service=console-bff",
                    "service-runtime.workload-identity.callers[1].subject=${NS}console-bff",
                )
        SpringApplicationBuilder(TransportApplication::class.java, CallerTestConfig::class.java)
            .web(WebApplicationType.SERVLET)
            .properties(*properties.toTypedArray())
            .run("--server.port=0", "--management.server.port=0")
            .use { context ->
                val port = checkNotNull((context as WebServerApplicationContext).webServer).port
                block(Service(Harness(context, primary, secondary), port, ap))
            }
    }

    private fun Reply.accepted(
        ref: String,
        docs: List<Doc>,
    ) {
        status shouldBe 202
        val answer = json()
        answer.get("packageRef").asString() shouldBe ref
        answer.get("outcome").asString() shouldBe "ACCEPTED"
        answer.has("reasons") shouldBe false
        answer.get("members").toList().map { it.get("docUuid").asString() to it.get("version").asInt() } shouldBe
            docs.map { it.uuid.toString() to it.version }
    }

    @Test
    fun `INV-AC-24969 (1) three invoices of 300000 bytes are one send through the entity's adapter, one outcome`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val docs = List(THREE) { Doc(length = HUNDRED_KB) }
        s.bulk("P-1", docs).accepted("P-1", docs)
        val request = s.ap.requests.single()
        request.path shouldBe "/ap/v1/primary/submissions"
        request.body
            .get("documents")
            .toList()
            .map { it.get("docUuid").asString() } shouldBe
            docs.map { it.uuid.toString() }
        ApSimulator
            .submissions()
            .single()
            .get("adapterId")
            .asString() shouldBe "primary"
        s.counts() shouldBe listOf(THREE, THREE, 1)
        Decisions.decide.get() shouldBe 0
        // the other entity's package leaves through the other adapter
        s.bulk("P-2", listOf(Doc()), entity = Service.E2, type = "381").status shouldBe 202
        s.ap.requests
            .last()
            .path shouldBe "/ap/v1/secondary/submissions"
    }

    @Test
    fun `INV-AC-24969 (2) sizes summing to 10000001 are 400, nothing sent, and exactly 10000000 is accepted`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        s.refusedWithNothing(400, "SRT-001") {
            s.bulk("P-1", listOf(Doc(length = HALF), Doc(length = HALF + 1)))
        }
        val exact = listOf(Doc(length = HALF), Doc(length = HALF))
        s.bulk("P-2", exact).accepted("P-2", exact)
        s.ap.requests.size shouldBe 1
    }

    @Test
    fun `INV-AC-24969 (3) two members with the same docUuid are 400 and nothing is sent`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val uuid = UUID.randomUUID()
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", listOf(Doc(uuid), Doc(uuid))) }
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-2", listOf(Doc(uuid), Doc(uuid, version = 2))) }
    }

    @Test
    fun `INV-AC-24969 (4) eleven members are 400 and nothing is sent, ten are accepted`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", List(ELEVEN) { Doc() }) }
        val ten = List(TEN) { Doc() }
        s.bulk("P-2", ten).accepted("P-2", ten)
        s.ap.requests.size shouldBe 1
    }

    @Test
    fun `INV-AC-24969 (5) a member recorded under another entity of the tenant is 404 SRT-005, nothing sent`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val theirs = Doc()
        s.single(theirs, Service.E2).status shouldBe 202
        s.refusedWithNothing(404, "SRT-005") { s.bulk("P-1", listOf(Doc(), theirs)) }
        // the same Doc UUID in another version is the same document
        s.refusedWithNothing(404, "SRT-005") { s.bulk("P-2", listOf(Doc(theirs.uuid, version = 2))) }
    }

    @Test
    fun `INV-AC-24969 (6) a caller that is not submission-svc, or has no tenant, is 403 SRT-004, nothing sent`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        for (workload in listOf("W-bff", "W-tenancy", "W-unmapped", "W-submission-svcs", "W-submission-short")) {
            s.refusedWithNothing(403, "SRT-004") { s.bulk("P-1", listOf(Doc()), caller = s.user to workload) }
        }
        s.refusedWithNothing(403, "SRT-004") {
            s.bulk("P-1", listOf(Doc()), caller = TestPrincipals.register(null) to Service.SUBMISSION)
        }
        Decisions.decide.get() shouldBe 0
    }

    @Test
    fun `a declared size that differs from the real payload length is 400 SRT-001`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", listOf(Doc(length = 100, declared = 99))) }
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", listOf(Doc(length = 99, declared = 100))) }
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", listOf(Doc()), type = "383") }
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", emptyList()) }
    }

    @Test
    fun `a submitPayload body that breaks the schema or does not parse is 400 SRT-001 and records nothing`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val payload = Base64.getEncoder().encodeToString("<Invoice/>".toByteArray())
        val noEntity = """{"docUuid":"${UUID.randomUUID()}","version":1,"payload":"$payload"}"""
        s.refusedWithNothing(400, "SRT-001") { s.rawSingle(noEntity) }
        s.refusedWithNothing(400, "SRT-001") { s.rawSingle("{") }
    }

    @Test
    fun `a settled member, or one in flight on another adapter, is 400 SRT-001`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val settled = Doc()
        s.single(settled).status shouldBe 202
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-1", listOf(Doc(), settled)) }
        val inFlight = Doc()
        ApSimulator.control("/ap/adapters/primary/outage", """{"enabled":true}""")
        s.single(inFlight).body shouldContain "TRANSIENT_FAILURE"
        ApSimulator.control("/ap/adapters/primary/outage", """{"enabled":false}""")
        s.harness.assign(s.tenant, Service.E1, s.harness.secondary)
        s.refusedWithNothing(400, "SRT-001") { s.bulk("P-2", listOf(Doc(), inFlight)) }
    }

    @Test
    fun `the same Doc UUID under tenant A reads and changes none of the rows of tenant B`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val doc = Doc()
        s.bulk("P-1", listOf(doc)).status shouldBe 202
        val before = s.rows()
        val other = UUID.randomUUID()
        s.harness.assign(other, Service.E2, s.harness.secondary)
        val answer =
            s.bulk("P-1", listOf(doc), Service.E2, caller = TestPrincipals.register(other) to Service.SUBMISSION)
        answer.accepted("P-1", listOf(doc))
        s.rows() shouldBe before
        s.counts(other) shouldBe listOf(1, 1, 1)
    }

    /** `submitPackage` answers as `submitPayload` does for the assignment of [entity], and neither sends. */
    private fun Service.answeredAsSubmitPayload(entity: String) {
        val one = single(Doc(), entity)
        val many = bulk("P-${UUID.randomUUID().toString().take(UNIQUE)}", listOf(Doc()), entity = entity)
        (one.status >= 400) shouldBe true
        many.status shouldBe one.status
        many.codeOrNull() shouldBe one.codeOrNull()
        ap.requests.size shouldBe 0
        counts() shouldBe listOf(0, 0, 0)
    }

    private fun Reply.codeOrNull(): String? = runCatching { json().get("code")?.asString() }.getOrNull()

    @Test
    fun `an entity with no AP connection record is refused as submitPayload refuses it and nothing is sent`(
        @TempDir dir: Path,
    ) = serve(dir) { s -> s.answeredAsSubmitPayload("E-NONE") }

    @Test
    fun `an adapter that cannot send is answered as submitPayload answers an unregistered adapter`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val assignments = s.harness.context.getBean(EntityAdapterAssignments::class.java)
        s.harness.scope.bind(TenantId(s.tenant), "svc:transport-svc") {
            assignments.assign(EntityRef("E-GONE"), AdapterId("not-registered"))
        }
        s.answeredAsSubmitPayload("E-GONE")
    }

    /** One `AcknowledgementReceived` outbox row of the tenant names the Doc UUID and version of [doc]. */
    private fun Service.assertOneAcknowledgementEvent(doc: Doc) {
        val events =
            harness.asTenant(tenant) {
                harness.dsl
                    .select(Outbox.OUTBOX.TYPE, Outbox.OUTBOX.DATA)
                    .from(Outbox.OUTBOX)
                    .fetch()
                    .map { it.value1()!! to it.value2()!!.data() }
                    .filter { doc.uuid.toString() in it.second }
            }
        val event = events.single()
        event.first shouldContain "AcknowledgementReceived"
        val data = JsonMapper.builder().build().readTree(event.second)
        data.get("docUuid").asString() shouldBe doc.uuid.toString()
        data.get("version").asInt() shouldBe doc.version
    }

    /** `submitPayload` of [doc] answers 202 ACCEPTED with [reference] as the acknowledgement reference. */
    private fun Service.assertAcceptedWithReference(
        doc: Doc,
        reference: String,
    ) {
        val one = single(doc)
        one.status shouldBe 202
        one.json().get("outcome").asString() shouldBe "ACCEPTED"
        one
            .json()
            .get("acknowledgement")
            .get("reference")
            .asString() shouldBe reference
    }

    @Test
    fun `INV-AC-29529 (1) to (6) every member is recorded, found by its notification and never sent again`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val docs = listOf(Doc(), Doc(version = 2))
        // (1)
        s.bulk("P-1", docs).let { first ->
            first.accepted("P-1", docs)
            s.ap.requests.size shouldBe 1
            s.counts() shouldBe listOf(2, 2, 1)
            // (2)
            s.acknowledge(docs[1]).status shouldBe 200
            s.assertOneAcknowledgementEvent(docs[1])
            // (3)
            val before = s.rows()
            val repeat = s.bulk("P-1", docs)
            repeat.status shouldBe 202
            repeat.json() shouldBe first.json()
            s.ap.requests.size shouldBe 1
            // (4)
            s.refusedWithNothing(422, "SRT-009") { s.bulk("P-1", listOf(docs[0], Doc(docs[1].uuid, fill = 'y'))) }
            // (5), for the member of version 1 and the member of version 2
            val receipt =
                ApSimulator
                    .submissions()
                    .single()
                    .get("apSubmissionId")
                    .asString()
            docs.forEach { s.assertAcceptedWithReference(it, receipt) }
            // (6)
            s.refusedWithNothing(404, "SRT-005") { s.single(docs[0], Service.E2) }
            s.rows() shouldBe before
            s.ap.requests.size shouldBe 1
        }
    }

    @Test
    fun `INV-AC-29529 (7) the member of a package the AP rejected is sent again when sent singly`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val docs = listOf(Doc(), Doc())
        s.ap.mode = ApMode.UNPROCESSABLE
        val rejected = s.bulk("P-2", docs)
        rejected.status shouldBe 202
        rejected.json().get("outcome").asString() shouldBe "REJECTED"
        rejected
            .json()
            .get("reasons")
            .toList()
            .map { it.get("code").asString() } shouldBe listOf("SUB-003")
        s.bulk("P-2", docs).json() shouldBe rejected.json()
        s.ap.requests.size shouldBe 1
        s.ap.mode = ApMode.FORWARD
        val one = s.single(docs[0])
        one.status shouldBe 202
        one.json().get("outcome").asString() shouldBe "ACCEPTED"
        s.ap.requests.size shouldBe 2
    }

    @Test
    fun `INV-AC-29529 (8) while the AP holds the send, the claim is committed and a repeat is 409 SRT-007`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val docs = listOf(Doc(), Doc())
        s.ap.mode = ApMode.HOLD
        val first = CompletableFuture.supplyAsync { s.bulk("P-3", docs) }
        s.ap.held.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        // read on a connection of its own: only committed rows are visible
        s.counts() shouldBe listOf(2, 2, 1)
        s.harness.asTenant(s.tenant) {
            s.harness.dsl.fetchCount(SUBMISSION_PACKAGE, SUBMISSION_PACKAGE.OUTCOME.isNull) shouldBe 1
            s.harness.dsl.fetchCount(SUBMISSION_ATTEMPT, SUBMISSION_ATTEMPT.OUTCOME.isNull) shouldBe 2
        }
        s.refusedWithNothing(409, "SRT-007") { s.bulk("P-3", docs) }
        s.ap.release.countDown()
        first.get(WAIT_SECONDS, TimeUnit.SECONDS).accepted("P-3", docs)
        s.ap.requests.size shouldBe 1
    }

    @Test
    fun `a claim without an outcome is stale only after twice the configured AP timeout`(
        @TempDir dir: Path,
    ) = serve(dir) { s ->
        val docs = listOf(Doc())
        s.bulk("P-4", docs).status shouldBe 202

        fun claimedSecondsAgo(seconds: Long) =
            s.harness.asTenant(s.tenant) {
                s.harness.dsl
                    .update(SUBMISSION_PACKAGE)
                    .setNull(SUBMISSION_PACKAGE.OUTCOME)
                    .setNull(SUBMISSION_PACKAGE.FINISHED_AT)
                    .setNull(SUBMISSION_PACKAGE.ACKNOWLEDGEMENT_ID)
                    .set(SUBMISSION_PACKAGE.STARTED_AT, OffsetDateTime.now().minusSeconds(seconds))
                    .execute()
            }
        claimedSecondsAgo(2 * AP_TIMEOUT_SECONDS - MARGIN_SECONDS)
        s.bulk("P-4", docs).status shouldBe 409
        claimedSecondsAgo(2 * AP_TIMEOUT_SECONDS + 1)
        val stale = s.bulk("P-4", docs)
        stale.status shouldBe 202
        stale.json().get("outcome").asString() shouldBe "TRANSIENT_FAILURE"
        stale.json().has("reasons") shouldBe false
        s.ap.requests.size shouldBe 1
    }

    private companion object {
        const val NS = "system:serviceaccount:platform:"
        const val UNIQUE = 12
        const val THREE = 3
        const val TEN = 10
        const val ELEVEN = 11
        const val HUNDRED_KB = 100_000
        const val HALF = 5_000_000
        const val AP_TIMEOUT_SECONDS = 60L
        const val MARGIN_SECONDS = 20L
        const val WAIT_SECONDS = 30L
    }
}
