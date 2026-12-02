package com.dynokore.gst.gatewayauthz.check

import com.dynokore.gst.gatewayauthz.MutableClock
import com.dynokore.gst.gatewayauthz.ratelimit.ProtectiveRateLimiter
import com.dynokore.gst.gatewayauthz.ratelimit.RateLimitSettings
import com.dynokore.gst.gatewayauthz.refresh.KeyMaterialCache
import com.dynokore.gst.gatewayauthz.refresh.KeyMaterialRefresher
import com.dynokore.gst.gatewayauthz.refresh.StubAccessSvc
import com.dynokore.gst.gatewayauthz.revocation.Entries
import com.dynokore.gst.gatewayauthz.token.AccessTokenVerifier
import com.dynokore.gst.gatewayauthz.token.TestTokens
import com.dynokore.gst.gatewayauthz.token.TokenSettings
import com.dynokore.gst.gatewayauthz.token.WorkloadTokenFiles
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class ExtAuthorizerTest {
    private val clock = MutableClock()
    private val registry = SimpleMeterRegistry()
    private val tokens = TestTokens()
    private val accessSvc = StubAccessSvc().apply { keys = listOf(tokens.verificationKey) }
    private val cache = KeyMaterialCache()
    private val gatewayDir: Path = Files.createTempDirectory("gateway-files")
    private val gatewayFiles = WorkloadTokenFiles(gatewayDir, 8192)
    private val refresher = KeyMaterialRefresher(accessSvc, cache, clock)
    private val authorizer =
        ExtAuthorizer(
            cache,
            AccessTokenVerifier(TokenSettings(TestTokens.ISSUER, TestTokens.AUDIENCE), { cache.current().keys }, clock),
            ProtectiveRateLimiter(RateLimitSettings(signedLinkPerLink = 2), readyReplicas = 1, clock = clock),
            listOf("x-workload-token", "x-deadline-ms"),
            RouteConfigurationFaults(registry),
            gatewayFiles,
        )

    init {
        Files.writeString(gatewayDir.resolve("access-svc"), "gw-access-1\n")
        Files.writeString(gatewayDir.resolve("console-bff"), "gw-console-1")
    }

    private fun machine(token: String?) =
        AuthzRequest(
            headers = listOfNotNull(token?.let { "authorization" to "Bearer $it" }).toMap() + ("traceparent" to TRACE),
            path = "/v1/invoices",
            context = mapOf("route-class" to "machine-api", "required-scope" to "ingest", AUD to "access-svc"),
        )

    private fun loaded() = refresher.refreshOnce()

    @Test
    fun `a valid token is allowed, the JWT passes unchanged, identity headers are removed and fields are added`() {
        loaded()
        val decision = authorizer.check(machine(tokens.mint(clock.instant())))
        decision.allowed shouldBe true
        decision.headersToRemove shouldBe listOf("x-deadline-ms")
        decision.headersToRemove.contains("authorization") shouldBe false
        decision.headersToRemove.contains("traceparent") shouldBe false
        decision.responseHeaders["RateLimit-Policy"] shouldBe "\"ingest\";q=600;w=60, \"tenant\";q=1200;w=60"
    }

    @Test
    fun `no bearer token or an invalid one on the machine API is 401 SRT-003 in the error envelope`() {
        loaded()
        listOf(machine(null), machine("garbage"), machine(tokens.mint(clock.instant(), issuedAt = null))).forEach {
            val decision = authorizer.check(it)
            decision.allowed shouldBe false
            decision.status shouldBe 401
            decision.code shouldBe "SRT-003"
            decision.body shouldContain "\"code\":\"SRT-003\""
            decision.body shouldContain TRACE
        }
    }

    @Test
    fun `a listed token is refused, and a PRINCIPAL entry refuses by client_id`() {
        loaded()
        val listed = tokens.mint(clock.instant(), jti = "listed")
        val other = tokens.mint(clock.instant(), clientId = "PRN-00099", subject = "PRN-00099")
        clock.advance(Duration.ofSeconds(1))
        accessSvc.revoke(Entries.token("listed", clock.instant(), version = 1))
        accessSvc.revoke(Entries.principal("PRN-00099", clock.instant(), version = 2))
        refresher.refreshOnce()
        authorizer.check(machine(listed)).status shouldBe 401
        authorizer.check(machine(other)).status shouldBe 401
        authorizer.check(machine(tokens.mint(clock.instant()))).allowed shouldBe true
    }

    @Test
    fun `a token of a listed subject issued after revokedAt is allowed and one issued before is refused`() {
        loaded()
        val before = tokens.mint(clock.instant(), clientId = null, subject = "agent-7")
        clock.advance(Duration.ofSeconds(1))
        accessSvc.revoke(Entries.subject("agent-7", clock.instant()))
        refresher.refreshOnce()
        clock.advance(Duration.ofSeconds(1))
        val after = tokens.mint(clock.instant(), clientId = null, subject = "agent-7")
        authorizer.check(machine(before)).status shouldBe 401
        authorizer.check(machine(after)).allowed shouldBe true
    }

    @Test
    fun `a token revoked during the test is refused within one second`() {
        loaded()
        val token = tokens.mint(clock.instant(), jti = "j-live")
        authorizer.check(machine(token)).allowed shouldBe true
        accessSvc.revoke(Entries.token("j-live", clock.instant()))
        clock.advance(Duration.ofMillis(500))
        refresher.refreshOnce() // the background refresh runs at least once a second (INV-Q-3973 A)
        authorizer.check(machine(token)).status shouldBe 401
    }

    @Test
    fun `with access-svc down, machine tokens are served from the cache past the staleness bound`() {
        loaded()
        accessSvc.down = true
        clock.advance(Duration.ofMinutes(5))
        refresher.refreshOnce()
        authorizer.check(machine(tokens.mint(clock.instant()))).allowed shouldBe true
    }

    @Test
    fun `before keys and a snapshot are loaded a bearer request is 503 SRT-011`() {
        val decision = authorizer.check(machine(tokens.mint(clock.instant())))
        decision.status shouldBe 503
        decision.code shouldBe "SRT-011"
    }

    @Test
    fun `a signed-link request without a token is admitted and counted per link`() {
        val template = "/s/{linkRef}"

        fun link(ref: String) =
            AuthzRequest(
                headers = mapOf("x-workload-token" to "forged", "x-deadline-ms" to "1"),
                path = "/s/$ref?p=1",
                context =
                    mapOf(
                        "route-class" to "signed-link",
                        "path-template" to template,
                        "link-parameter" to "linkRef",
                        AUD to "access-svc",
                    ),
            )
        repeat(2) {
            val decision = authorizer.check(link("L-1"))
            decision.allowed shouldBe true
            decision.headersToRemove shouldBe listOf("x-deadline-ms")
        }
        val refused = authorizer.check(link("L-1"))
        refused.status shouldBe 429
        refused.code shouldBe "SRT-012"
        refused.responseHeaders["RateLimit-Policy"] shouldBe "\"signed-link\";q=2;w=60"
        refused.responseHeaders["Retry-After"] shouldBe "60"
        refused.responseHeaders["Content-Type"] shouldBe "application/problem+json"
        refused.body shouldContain "\"code\":\"SRT-012\""
        authorizer.check(link("L-2")).allowed shouldBe true
    }

    @Test
    fun `an AP notification without a token is admitted and counted per adapter`() {
        val decision =
            authorizer.check(
                AuthzRequest(
                    headers = emptyMap(),
                    path = "/v1/ap/ap-1/notifications",
                    context = mapOf("route-class" to "ap-notification", "path-template" to AP_TEMPLATE, AUD to ACCESS),
                ),
            )
        decision.allowed shouldBe true
        decision.responseHeaders["RateLimit-Policy"] shouldBe "\"ap-callback\";q=600;w=60"
    }

    @Test
    fun `no route class, an unknown one or a path off its template is a configuration fault, 500 SRT-010`() {
        loaded()
        val token = tokens.mint(clock.instant())
        listOf(
            mapOf(AUD to "access-svc"),
            mapOf("route-class" to "other", AUD to "access-svc"),
            mapOf("route-class" to "ap-notification", "path-template" to AP_TEMPLATE, AUD to "access-svc"),
        ).forEach { context ->
            val decision = authorizer.check(machine(token).copy(context = context))
            decision.allowed shouldBe false
            decision.status shouldBe 500
            decision.code shouldBe "SRT-010"
            decision.body shouldNotContain "detail"
        }
        registry.counter(RouteConfigurationFaults.METRIC).count() shouldBe 3.0
    }

    @Test
    fun `a console request without a token is admitted, not counted, and loses the internal-only headers`() {
        val console =
            AuthzRequest(
                headers = mapOf("x-workload-token" to "forged", "x-deadline-ms" to "1", "cookie" to "__Host-s=1"),
                path = "/v1/exceptions",
                context = mapOf("route-class" to "console", AUD to "console-bff"),
            )
        repeat(5) {
            val decision = authorizer.check(console)
            decision.allowed shouldBe true
            decision.headersToRemove shouldBe listOf("x-deadline-ms")
            decision.responseHeaders shouldBe emptyMap()
        }
    }

    @Test
    fun `a token without exactly one machine scope is 401 SRT-003`() {
        loaded()
        listOf(null, "openid", "ingest reporting").forEach { scope ->
            val decision = authorizer.check(machine(tokens.mint(clock.instant(), scope = scope)))
            decision.status shouldBe 401
            decision.code shouldBe "SRT-003"
        }
    }
}

private const val AUD = "workload-audience"
private const val ACCESS = "access-svc"
private const val TRACE = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
private const val AP_TEMPLATE = "/v1/ap/{adapterId}/notifications"

/** INV-AC-31678: the gateway workload token of the route's backend audience. */
class ExtAuthorizerGatewayTokenTest {
    private val clock = MutableClock()
    private val registry = SimpleMeterRegistry()
    private val tokens = TestTokens()
    private val accessSvc = StubAccessSvc().apply { keys = listOf(tokens.verificationKey) }
    private val cache = KeyMaterialCache()
    private val gatewayDir: Path = Files.createTempDirectory("gateway-files")
    private val refresher = KeyMaterialRefresher(accessSvc, cache, clock)

    init {
        Files.writeString(gatewayDir.resolve("access-svc"), "gw-access-1\n")
        Files.writeString(gatewayDir.resolve("console-bff"), "gw-console-1")
    }

    private fun machine(token: String?) =
        AuthzRequest(
            headers = listOfNotNull(token?.let { "authorization" to "Bearer $it" }).toMap() + ("traceparent" to TRACE),
            path = "/v1/invoices",
            context = mapOf("route-class" to "machine-api", "required-scope" to "ingest", AUD to ACCESS),
        )

    private fun loaded() = refresher.refreshOnce()

    private fun authorizerWith(
        maxTokenBytes: Int = 8192,
        identity: List<String> = listOf("x-workload-token", "x-deadline-ms"),
    ) = ExtAuthorizer(
        cache,
        AccessTokenVerifier(TokenSettings(TestTokens.ISSUER, TestTokens.AUDIENCE), { cache.current().keys }, clock),
        ProtectiveRateLimiter(RateLimitSettings(signedLinkPerLink = 2), readyReplicas = 1, clock = clock),
        identity,
        RouteConfigurationFaults(registry),
        WorkloadTokenFiles(gatewayDir, maxTokenBytes),
    )

    private fun console(audience: String?) =
        AuthzRequest(
            headers = mapOf("x-workload-token" to "forged"),
            path = "/v1/exceptions",
            context = listOfNotNull("route-class" to "console", audience?.let { AUD to it }).toMap(),
            requestId = "req-1",
        )

    private fun signedLink(
        audience: String?,
        ref: String = "L-1",
    ) = AuthzRequest(
        headers = mapOf("x-workload-token" to "forged"),
        path = "/s/$ref",
        context =
            listOfNotNull(
                "route-class" to "signed-link",
                "path-template" to "/s/{linkRef}",
                "link-parameter" to "linkRef",
                audience?.let { AUD to it },
            ).toMap(),
    )

    private fun checkResponse(
        auth: ExtAuthorizer,
        request: AuthzRequest,
    ): io.envoyproxy.envoy.service.auth.v3.CheckResponse {
        val out = mutableListOf<io.envoyproxy.envoy.service.auth.v3.CheckResponse>()
        val observer =
            object : io.grpc.stub.StreamObserver<io.envoyproxy.envoy.service.auth.v3.CheckResponse> {
                override fun onNext(value: io.envoyproxy.envoy.service.auth.v3.CheckResponse) {
                    out += value
                }

                override fun onError(t: Throwable) = throw t

                override fun onCompleted() = Unit
            }
        val http =
            io.envoyproxy.envoy.service.auth.v3.AttributeContext.HttpRequest
                .newBuilder()
                .setPath(request.path)
                .putAllHeaders(request.headers)
        val attributes =
            io.envoyproxy.envoy.service.auth.v3.AttributeContext
                .newBuilder()
                .setRequest(
                    io.envoyproxy.envoy.service.auth.v3.AttributeContext.Request
                        .newBuilder()
                        .setHttp(http),
                ).putAllContextExtensions(request.context)
        ExtAuthzService(auth).check(
            io.envoyproxy.envoy.service.auth.v3.CheckRequest
                .newBuilder()
                .setAttributes(attributes)
                .build(),
            observer,
        )
        return out.single()
    }

    private fun faultCount() = registry.counter(RouteConfigurationFaults.METRIC).count()

    @Test
    fun `INV-AC-31678 an allowed request of each route class gets exactly the gateway token`() {
        loaded()
        val auth = authorizerWith(identity = listOf("x-workload-token", "x-deadline-ms", "X-Extra"))
        val requests =
            listOf(
                machine(tokens.mint(clock.instant())).let {
                    it.copy(headers = it.headers + ("x-workload-token" to "forged"))
                },
                console("access-svc"),
                signedLink("access-svc"),
                AuthzRequest(
                    headers = mapOf("x-workload-token" to "forged"),
                    path = "/v1/ap/ap-1/notifications",
                    context = mapOf("route-class" to "ap-notification", "path-template" to AP_TEMPLATE, AUD to ACCESS),
                ),
            )
        requests.forEach { request ->
            val ok = checkResponse(auth, request).okResponse
            ok.headersList.size shouldBe 1
            ok.headersList[0].header.key shouldBe "X-Workload-Token"
            ok.headersList[0].header.value shouldBe "gw-access-1"
            ok.headersList[0].appendAction shouldBe
                io.envoyproxy.envoy.config.core.v3.HeaderValueOption.HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD
            ok.headersToRemoveList.map { it.lowercase() }.toSet() shouldBe setOf("x-deadline-ms", "x-extra")
            ok.headersToRemoveList.size shouldBe 2
            ok.toString() shouldNotContain "forged"
        }
        faultCount() shouldBe 0.0
    }

    @Test
    fun `INV-AC-31678 each audience gets its own file and never the other`() {
        val auth = authorizerWith()
        val access = auth.check(console("access-svc")).requestHeadersToAdd
        val bff = auth.check(console("console-bff")).requestHeadersToAdd
        access shouldBe mapOf("X-Workload-Token" to "gw-access-1")
        bff shouldBe mapOf("X-Workload-Token" to "gw-console-1")
        (access == bff) shouldBe false
    }

    @Test
    fun `INV-AC-31678 a missing or invalid audience is 500 SRT-010 before the limiter counts the request`() {
        val auth = authorizerWith()
        val bad =
            listOf(null, "", "  ", "Access-Svc", "../access-svc", "access-svc/", "a/b", "access svc", "a".repeat(64))
        var expected = 0.0
        bad.forEach { audience ->
            val decision = auth.check(signedLink(audience))
            decision.allowed shouldBe false
            decision.status shouldBe 500
            decision.code shouldBe "SRT-010"
            decision.body shouldNotContain "detail"
            expected += 1
            faultCount() shouldBe expected
        }
        // none of the faults used the signed-link limit (2 per window): both admissions are still free
        auth.check(signedLink("access-svc")).allowed shouldBe true
        auth.check(signedLink("access-svc")).allowed shouldBe true
        auth.check(signedLink("access-svc")).status shouldBe 429
    }

    @Test
    fun `INV-AC-31678 an empty, blank, spaced, oversized, directory or outside-link file is 500 SRT-010`() {
        val auth = authorizerWith()
        val file = gatewayDir.resolve("access-svc")
        val outside = Files.createTempFile("outside", ".txt").also { Files.writeString(it, "outside-secret") }
        val cases =
            mapOf<String, () -> Unit>(
                "empty" to { Files.writeString(file, "") },
                "line end only" to { Files.writeString(file, "\n") },
                "spaces" to { Files.writeString(file, "   ") },
                "space inside" to { Files.writeString(file, "ab cd") },
                "two line ends" to { Files.writeString(file, "abc\n\n") },
                "oversized" to { Files.writeString(file, "a".repeat(8193)) },
                "directory" to {
                    Files.createDirectory(file)
                },
                "symlink outside" to {
                    Files.createSymbolicLink(file, outside)
                },
            )
        cases.forEach { (name, arrange) ->
            Files.deleteIfExists(file)
            if (Files.isDirectory(file)) Files.delete(file)
            arrange()
            val before = faultCount()
            val decision = auth.check(console("access-svc"))
            decision.status shouldBe 500
            decision.code shouldBe "SRT-010"
            decision.body shouldNotContain "detail"
            decision.requestHeadersToAdd shouldBe emptyMap()
            (faultCount() - before) shouldBe 1.0
            name.isNotEmpty() shouldBe true
        }
        Files.deleteIfExists(file)
        auth.check(console("unknown")).status shouldBe 500 // a valid name with no file
        auth.check(console("access-svc")).status shouldBe 500 // the file is gone
        outside.toFile().delete()
    }

    private fun limitedAuthorizer() =
        ExtAuthorizer(
            cache,
            AccessTokenVerifier(TokenSettings(TestTokens.ISSUER, TestTokens.AUDIENCE), { cache.current().keys }, clock),
            ProtectiveRateLimiter(
                RateLimitSettings(machinePerPrincipal = 2, signedLinkPerLink = 2),
                readyReplicas = 1,
                clock = clock,
            ),
            listOf("x-workload-token", "x-deadline-ms"),
            RouteConfigurationFaults(registry),
            WorkloadTokenFiles(gatewayDir, 8192),
        )

    private fun apNotification() =
        AuthzRequest(
            headers = emptyMap(),
            path = "/v1/ap/ap-1/notifications",
            context = mapOf("route-class" to "ap-notification", "path-template" to AP_TEMPLATE, AUD to ACCESS),
        )

    @Test
    fun `INV-AC-31678 a token-file fault on a limited class counts exactly one request and is 500 SRT-010`() {
        loaded()
        val requests =
            mapOf<String, () -> AuthzRequest>(
                "machine-api" to { machine(tokens.mint(clock.instant())) },
                "signed-link" to { signedLink("access-svc") },
                "ap-notification" to { apNotification() },
            )
        val file = gatewayDir.resolve("access-svc")
        val good = Files.readString(file)
        requests.forEach { (name, build) ->
            val auth = limitedAuthorizer()
            Files.writeString(file, "")
            val before = faultCount()
            val fault = auth.check(build())
            (name to fault.status) shouldBe (name to 500)
            fault.code shouldBe "SRT-010"
            fault.body shouldNotContain "detail"
            (faultCount() - before) shouldBe 1.0
            Files.writeString(file, good)
            // the limit is 2 per window: the fault used exactly one slot, so one admission is left
            auth.check(build()).allowed shouldBe true
            (name to auth.check(build()).status) shouldBe (name to 429)
        }
    }

    @Test
    fun `INV-AC-31678 an audience fault or a console-class fault uses no limiter slot`() {
        loaded()
        val file = gatewayDir.resolve("access-svc")
        val good = Files.readString(file)
        val auth = limitedAuthorizer()
        // audience faults on every limited class, before the class decision
        listOf(
            { machine(tokens.mint(clock.instant())).let { it.copy(context = it.context - AUD) } },
            { signedLink(null) },
            { signedLink("../access-svc") },
            { apNotification().let { it.copy(context = it.context + (AUD to "A/b")) } },
        ).forEach { auth.check(it()).status shouldBe 500 }
        // a console-class token-file fault
        Files.writeString(file, "")
        auth.check(console("access-svc")).status shouldBe 500
        Files.writeString(file, good)
        // both slots of every limited class are still free
        listOf<() -> AuthzRequest>(
            { machine(tokens.mint(clock.instant())) },
            { signedLink("access-svc") },
            { apNotification() },
        ).forEach { build ->
            auth.check(build()).allowed shouldBe true
            auth.check(build()).allowed shouldBe true
            auth.check(build()).status shouldBe 429
        }
    }

    @Test
    fun `INV-AC-31678 the configured maximum is the limit, 8192 by default`() {
        val file = gatewayDir.resolve("access-svc")
        Files.writeString(file, "a".repeat(8192))
        authorizerWith().check(console("access-svc")).allowed shouldBe true
        Files.writeString(file, "a".repeat(8193))
        authorizerWith().check(console("access-svc")).status shouldBe 500
        Files.writeString(file, "a".repeat(100))
        authorizerWith(maxTokenBytes = 100).check(console("access-svc")).allowed shouldBe true
        Files.writeString(file, "a".repeat(101))
        authorizerWith(maxTokenBytes = 100).check(console("access-svc")).status shouldBe 500
    }

    @Test
    fun `INV-AC-31678 an unreadable file is 500 SRT-010`() {
        val file = gatewayDir.resolve("access-svc")
        Files.setPosixFilePermissions(file, emptySet())
        Assumptions.assumeFalse(Files.isReadable(file), "a user that ignores file modes")
        authorizerWith().check(console("access-svc")).status shouldBe 500
    }

    @Test
    fun `INV-AC-31678 a file that cannot be resolved or read is 500 SRT-010 whatever the user`() {
        // Runs for every user, root included: a link loop and a dangling link make the read fail with an I/O error.
        val file = gatewayDir.resolve("access-svc")
        Files.deleteIfExists(file)
        Files.createSymbolicLink(file, file)
        val loop = authorizerWith().check(console("access-svc"))
        Files.delete(file)
        Files.createSymbolicLink(file, gatewayDir.resolve("gone"))
        val dangling = authorizerWith().check(console("access-svc"))
        listOf(loop, dangling).forEach {
            it.status shouldBe 500
            it.code shouldBe "SRT-010"
            it.requestHeadersToAdd shouldBe emptyMap()
        }
    }

    @Test
    fun `INV-AC-31678 a denied decision carries no token and the file is not read`() {
        loaded()
        val auth = authorizerWith()
        Files.delete(gatewayDir.resolve("access-svc")) // an allowed decision would now be a 500
        val unauthenticated = auth.check(machine(null))
        val forbidden = auth.check(machine(tokens.mint(clock.instant(), scope = "reporting")))
        listOf(unauthenticated to 401, forbidden to 403).forEach { (decision, status) ->
            decision.status shouldBe status
            decision.requestHeadersToAdd shouldBe emptyMap()
            val sent = checkResponse(auth, machine(null)).deniedResponse.headersList.map { it.header.key }
            sent.contains("X-Workload-Token") shouldBe false
        }
        // 429: two admissions, then the file disappears before the refused third request
        val second = Files.createDirectory(Files.createTempDirectory("gw-limit").resolve("d"))
        Files.writeString(second.resolve("access-svc"), "gw-x")
        val limited =
            ExtAuthorizer(
                cache,
                AccessTokenVerifier(
                    TokenSettings(TestTokens.ISSUER, TestTokens.AUDIENCE),
                    { cache.current().keys },
                    clock,
                ),
                ProtectiveRateLimiter(RateLimitSettings(signedLinkPerLink = 1), readyReplicas = 1, clock = clock),
                listOf("x-workload-token"),
                RouteConfigurationFaults(registry),
                WorkloadTokenFiles(second, 8192),
            )
        limited.check(signedLink("access-svc")).allowed shouldBe true
        Files.delete(second.resolve("access-svc"))
        val refused = limited.check(signedLink("access-svc"))
        refused.status shouldBe 429
        refused.requestHeadersToAdd shouldBe emptyMap()
    }

    @Test
    fun `INV-AC-31678 the file is read fresh on every request`() {
        val auth = authorizerWith()
        auth.check(console("access-svc")).requestHeadersToAdd["X-Workload-Token"] shouldBe "gw-access-1"
        Files.writeString(gatewayDir.resolve("access-svc"), "gw-access-2\n")
        auth.check(console("access-svc")).requestHeadersToAdd["X-Workload-Token"] shouldBe "gw-access-2"
    }
}
