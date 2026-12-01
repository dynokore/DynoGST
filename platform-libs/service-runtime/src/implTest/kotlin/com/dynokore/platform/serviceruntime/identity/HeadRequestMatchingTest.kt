package com.dynokore.platform.serviceruntime.identity

import com.dynokore.platform.serviceruntime.diagnostics.SystemFlowRefusalMetrics
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.OperationKey
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKey
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKeysChanged
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantContextImpl
import com.dynokore.platform.tenancykernel.TenantId
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.server.PathContainer
import org.springframework.mock.http.client.MockClientHttpRequest
import org.springframework.mock.http.client.MockClientHttpResponse
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.Date

private val HEAD_TENANT = TenantId.of("0a000000-0000-0000-0000-00000000000a")
private const val HEAD_ISSUER = "https://access.example/"
private const val HEAD_AUDIENCE = "gst-public-api"
private const val HEAD_PATH = "/v1/reports"
private const val HEAD_ENTITY_PATH = "/v1/entities/E1/things"
private const val HEAD_TEMPLATE = "/v1/entities/{entityRef}/things"

/** INV-AC-29830: a HEAD request is checked as the GET operation it is routed to, and admitted by no admitting list. */
class HeadRequestMatchingTest {
    @TempDir
    lateinit var dir: Path

    private val clock = Clock.systemUTC()
    private val now = Instant.now()

    private fun <T : Any> provider(
        type: Class<T>,
        bean: T?,
    ): ObjectProvider<T> =
        DefaultListableBeanFactory()
            .also { if (bean != null) it.registerSingleton(type.simpleName, bean) }
            .getBeanProvider(type)

    private fun loader(vararg resources: Pair<String, String>): URLClassLoader {
        for ((name, text) in resources) {
            val file = dir.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        return URLClassLoader(arrayOf(dir.toUri().toURL()), null)
    }

    private fun request(
        method: String,
        path: String,
    ) = MockHttpServletRequest(method, path).apply { requestURI = path }

    /** Everything an answer of a filter shows: the status, the error code, the chain and what the request then holds. */
    private data class Outcome(
        val status: Int,
        val code: String?,
        val chained: Int,
        val principal: Principal?,
        val operation: OperationKey?,
    )

    private fun outcome(
        filter: jakarta.servlet.Filter,
        request: MockHttpServletRequest,
    ): Outcome {
        var chained = 0
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, FilterChain { _, _ -> chained++ })
        return Outcome(
            response.status,
            Regex("SRT-\\d{3}").find(response.contentAsString)?.value,
            chained,
            request.getAttribute(MachineTokenFilter.PRINCIPAL_ATTRIBUTE) as? Principal,
            request.getAttribute(OperationKey.ATTRIBUTE) as? OperationKey,
        )
    }

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private val machineKeys = rsa()

    private fun machineFilter(lines: List<OperationLine<MachineOperation>>): MachineTokenFilter {
        val replica = AuthorityReplica(clock, OperationRoleMap { emptyMap() })
        replica.keySets.accept(
            OperatorSessionKeysChanged(
                listOf(
                    OperatorSessionKey(
                        "mk",
                        "RS256",
                        Base64.getEncoder().encodeToString(machineKeys.public.encoded),
                        now.minusSeconds(60),
                        now.plusSeconds(3600),
                        "MACHINE_ACCESS",
                    ),
                ),
            ),
        )
        val verifier = MachineTokenVerifier(replica, MachineIdentityProperties(HEAD_ISSUER, HEAD_AUDIENCE), clock)
        return MachineTokenFilter(verifier, provider(TenantContext::class.java, TenantContextImpl()), lines)
    }

    private fun line(
        method: String,
        path: String = HEAD_PATH,
    ) = OperationLine(method, path, MachineOperation("reporting", null))

    private fun token(
        scope: String,
        pair: KeyPair = machineKeys,
        type: String = "at+jwt",
    ): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(HEAD_ISSUER)
                .audience(HEAD_AUDIENCE)
                .subject("client-1")
                .claim("client_id", "client-1")
                .claim("tenant_id", HEAD_TENANT.toString())
                .claim("scope", scope)
                .claim("principal_scope", "entity:E1")
                .claim("principal_type", "filing-workflow")
                .jwtID("jti-1")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)))
                .build()
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID("mk")
                .type(JOSEObjectType(type))
                .build()
        return "Bearer " + SignedJWT(header, claims).apply { sign(RSASSASigner(pair.private)) }.serialize()
    }

    private fun machineOutcome(
        method: String,
        authorization: String?,
        filter: MachineTokenFilter = machineFilter(listOf(line("GET"))),
    ): Outcome =
        outcome(
            filter,
            request(method, HEAD_PATH).apply { authorization?.let { addHeader(HttpHeaders.AUTHORIZATION, it) } },
        )

    @Test
    fun `INV-AC-29830 the machine filter refuses a HEAD without a token of the line as it refuses the GET`() {
        val endUser = token("openid", rsa(), "JWT")
        val cases =
            listOf(
                null to Outcome(401, "SRT-003", 0, null, null),
                endUser to Outcome(401, "SRT-003", 0, null, null),
                token("ingest") to Outcome(403, "SRT-004", 0, null, null),
            )
        for ((authorization, expected) in cases) {
            machineOutcome("GET", authorization) shouldBe expected
            machineOutcome("HEAD", authorization) shouldBe expected
        }
    }

    @Test
    fun `INV-AC-29830 the machine filter admits a HEAD with the principal and operation key of the GET`() {
        val authorization = token("reporting")
        val get = machineOutcome("GET", authorization)
        val head = machineOutcome("HEAD", authorization)
        head shouldBe get
        head.status shouldBe 200
        head.chained shouldBe 1
        head.principal.shouldNotBeNull().scope shouldBe "reporting"
        head.operation shouldBe OperationKey("GET", HEAD_PATH, "reporting")
    }

    private fun liveCalls(answer: () -> FallbackResult<AuthorityVerdict>) =
        listOf("GET", "HEAD").map { method ->
            val asked = mutableListOf<AuthorizationRequest>()
            val fallback =
                ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { key, _ ->
                    asked += key
                    answer()
                }
            val roles = OperationRoleMap { mapOf("approver" to CellAllowance.PERMITTED) }
            val replica = AuthorityReplica(clock, roles, fallback = fallback)
            replica.onSnapshotComplete(0)
            val rows =
                "${HighRiskLiveAuthoriseFilter.HEADER}\nreadThings\tGET\t$HEAD_TEMPLATE\tthing.view\n"
            val filter =
                HighRiskLiveAuthoriseFilter(
                    replica,
                    null,
                    clock,
                    HighRiskLiveAuthoriseFilter.rows(loader(HighRiskLiveAuthoriseFilter.RESOURCE to rows)),
                )
            val request =
                request(method, HEAD_ENTITY_PATH).apply {
                    setAttribute(
                        EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE,
                        EndUserPrincipal("p1", HEAD_TENANT, emptySet()),
                    )
                }
            outcome(filter, request) to asked.toList()
        }

    @Test
    fun `INV-AC-29830 the high-risk live authorise decides a HEAD with the one call of the GET`() {
        val cases =
            listOf<Pair<() -> FallbackResult<AuthorityVerdict>, Outcome>>(
                { FallbackResult.Found(AuthorityVerdict(false)) } to Outcome(403, "SRT-004", 0, null, null),
                { FallbackResult.Unavailable } to Outcome(503, "SRT-013", 0, null, null),
                { FallbackResult.Found(AuthorityVerdict(true)) } to Outcome(200, null, 1, null, null),
            )
        for ((answer, expected) in cases) {
            val (get, head) = liveCalls(answer)
            get.first shouldBe expected
            head.first shouldBe expected
            head.second.size shouldBe 1
            head.second shouldBe get.second
        }
    }

    private val flowOperations =
        FlowContextOperations.of(
            listOf("t" to "${FlowContextOperations.HEADER}\nreadThings\tGET\t$HEAD_TEMPLATE\n"),
        )

    @Test
    fun `INV-AC-29830 the flow context filter refuses a HEAD without a context as the GET`() {
        val filter =
            FlowContextFilter(
                flowOperations,
                provider(FlowContextKeys::class.java, FlowContextTestSupport.keys()),
                provider(Clock::class.java, FlowContextTestSupport.CLOCK),
                provider(TenantContext::class.java, TenantContextImpl()),
                provider(EndUserPrincipalResolver::class.java, null),
                SystemFlowRefusalMetrics { _, _, _ -> },
            )
        for (method in listOf("GET", "HEAD")) {
            val request =
                request(method, HEAD_ENTITY_PATH).apply {
                    setAttribute(ServiceCaller.REQUEST_ATTRIBUTE, "control-plane-svc")
                }
            outcome(filter, request) shouldBe Outcome(403, "SRT-004", 0, null, null)
        }
        flowOperations.serving("HEAD", HEAD_ENTITY_PATH) shouldBe "GET $HEAD_TEMPLATE"
    }

    private fun propagated(method: HttpMethod): String? {
        val request = MockClientHttpRequest(method, URI.create("http://callee$HEAD_ENTITY_PATH"))
        request.headers.set(FlowContext.HEADER_NAME, "forged")
        val execution = ClientHttpRequestExecution { _, _ -> MockClientHttpResponse(ByteArray(0), 200) }
        FlowContextPropagationInterceptor(flowOperations).intercept(request, ByteArray(0), execution)
        return request.headers.getFirst(FlowContext.HEADER_NAME)
    }

    @Test
    fun `INV-AC-29830 the flow context interceptor treats a HEAD call as the GET call`() {
        val context =
            FlowContext.begin(
                FlowContextTestSupport.issuer(),
                FlowContextTestSupport.CLOCK,
                "tenant-1",
                FlowEntity.entity("E-1"),
                "MACHINE",
                "control-plane-svc",
            )
        FlowContext.runWith(context) {
            propagated(HttpMethod.GET) shouldBe context.compact
            propagated(HttpMethod.HEAD) shouldBe context.compact
        }
        propagated(HttpMethod.GET) shouldBe null
        propagated(HttpMethod.HEAD) shouldBe null
    }

    @Test
    fun `INV-AC-29830 the entity reference filter refuses a HEAD without a principal as the GET`() {
        val filter =
            EntityRefScopeFilter.from(
                loader(EntityRefScopeFilter.RESOURCE to "GET\t$HEAD_TEMPLATE\tentityRef\n"),
            )
        for (method in listOf("GET", "HEAD")) {
            outcome(filter, request(method, HEAD_ENTITY_PATH)) shouldBe Outcome(401, "SRT-003", 0, null, null)
        }
    }

    private fun lines(vararg lines: Pair<String, String>) =
        OperationLines.of(
            lines.map { (method, payload) -> OperationLine(method, HEAD_PATH, payload) },
            "test",
            "payloads",
        ) { a, b -> a == b }

    private val path = PathContainer.parsePath(HEAD_PATH)

    @Test
    fun `INV-AC-29830 a list with its own HEAD line decides a HEAD by that line`() {
        for (list in listOf(
            lines("GET" to "get", "HEAD" to "head"),
            lines("HEAD" to "head", "GET" to "get"),
        )) {
            list.checking("HEAD", path)!!.payload shouldBe "head"
            list.checking("HEAD", path)!!.method shouldBe "HEAD"
            list.checking("GET", path)!!.payload shouldBe "get"
        }
    }

    @Test
    fun `INV-AC-29830 only the method HEAD exactly falls back to the GET line`() {
        val list = lines("GET" to "get")
        for (method in listOf("head", "Head", "HEADX", "XHEAD", "HEAD ", " HEAD", "", "*", "POST", "OPTIONS")) {
            list.checking(method, path) shouldBe null
        }
        list.checking("HEAD", path)!!.method shouldBe "GET"
        list.checking("HEAD", PathContainer.parsePath("$HEAD_PATH/more")) shouldBe null
        list.serving("HEAD", path) shouldBe null
    }

    @Test
    fun `INV-AC-29830 a HEAD on a path that has only a PUT line passes the machine filter untouched`() {
        machineOutcome("HEAD", null, machineFilter(listOf(line("PUT")))) shouldBe Outcome(200, null, 1, null, null)
    }

    @Test
    fun `INV-AC-29830 the sync-edge filter still refuses a HEAD on an internal GET line`() {
        val filter =
            SyncEdgeCallerFilter.of(
                listOf("GET\t/internal/v1/a\tcontrol-plane-svc"),
                SystemFlowRefusalMetrics {
                    _,
                    _,
                    _,
                    ->
                },
            )

        fun call(method: String) =
            outcome(
                filter,
                request(method, "/internal/v1/a").apply {
                    setAttribute(ServiceCaller.REQUEST_ATTRIBUTE, "control-plane-svc")
                },
            )

        call("GET") shouldBe Outcome(200, null, 1, null, null)
        call("HEAD") shouldBe Outcome(403, "SRT-004", 0, null, null)
    }

    @Test
    fun `INV-AC-29830 the untouched and break-glass lists still match no HEAD on a listed GET`() {
        val untouched = UntouchedOperations.of(listOf("GET" to HEAD_PATH))
        untouched.matches("GET", HEAD_PATH) shouldBe true
        untouched.matches("HEAD", HEAD_PATH) shouldBe false

        val resources =
            loader(
                BreakGlassActions.RESOURCE to "GET\t$HEAD_PATH\tVIEW\n",
                BreakGlassLifecycleOperations.RESOURCE to "GET\t/v1/lifecycle\n",
            )
        val marked = BreakGlassActions.from(resources)
        val lifecycle = BreakGlassLifecycleOperations.from(resources, marked)
        val lifecyclePath = PathContainer.parsePath("/v1/lifecycle")
        marked.serving("GET", path).shouldNotBeNull()
        marked.serving("HEAD", path) shouldBe null
        lifecycle.serving("GET", lifecyclePath).shouldNotBeNull()
        lifecycle.serving("HEAD", lifecyclePath) shouldBe null
    }
}
