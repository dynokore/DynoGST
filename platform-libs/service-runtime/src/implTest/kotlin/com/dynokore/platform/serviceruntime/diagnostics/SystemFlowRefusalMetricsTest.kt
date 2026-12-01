package com.dynokore.platform.serviceruntime.diagnostics

import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.identity.FlowContext
import com.dynokore.platform.serviceruntime.identity.FlowContextIssuer
import com.dynokore.platform.serviceruntime.identity.FlowContextKeys
import com.dynokore.platform.serviceruntime.identity.FlowContextTestSupport
import com.dynokore.platform.serviceruntime.identity.FlowEntity
import com.dynokore.platform.serviceruntime.identity.IdentityAutoConfiguration
import com.dynokore.platform.serviceruntime.identity.ServiceCaller
import com.dynokore.platform.serviceruntime.identity.TokenIssuerUnavailableException
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantContextImpl
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock

/**
 * INV-AC-24994: the calling-service filter and the flow-context filter, registered by [IdentityAutoConfiguration] in
 * their own order, count every refusal in `gst_system_flow_refused_total` with exactly three tags.
 */
class SystemFlowRefusalMetricsTest {
    private val cp = "control-plane-svc"
    private val tenant = "11111111-1111-4111-8111-111111111111"

    private val callersFile =
        "GET\t/internal/v1/a\t$cp\n" +
            "POST\t/internal/v1/flow/{id}\t$cp,payload-svc\n" +
            "POST\t/internal/v1/flow2/{id}\t$cp\n"
    private val operationsFile =
        "operationId\tmethod\tpath\nrunFlow\tPOST\t/internal/v1/flow/{id}\nrunFlow2\tPOST\t/internal/v1/flow2/{id}\n"

    private val registry = SimpleMeterRegistry()
    private var resolver = EndUserPrincipalResolver { null }

    private fun context(
        dir: Path,
        block: (List<Filter>) -> Unit,
    ) {
        val gst = Files.createDirectories(dir.resolve("META-INF/gst"))
        Files.writeString(gst.resolve("sync-edge-callers.tsv"), callersFile)
        Files.writeString(gst.resolve("flow-context-operations.tsv"), operationsFile)
        URLClassLoader(arrayOf(dir.toUri().toURL()), javaClass.classLoader).use { loader ->
            ApplicationContextRunner()
                .withClassLoader(loader)
                .withConfiguration(AutoConfigurations.of(IdentityAutoConfiguration::class.java))
                .withPropertyValues(
                    "service-runtime.workload-identity.audience=canonical-svc",
                    "service-runtime.workload-identity.jwk-set-uri=http://localhost:1/jwks",
                    "service-runtime.peers.access-svc.base-url=http://access-svc:8080",
                ).withBean(FlowContextKeys::class.java, { FlowContextTestSupport.keys() })
                .withBean(FlowContextIssuer::class.java, { FlowContextTestSupport.issuer() })
                .withBean(TenantContext::class.java, { TenantContextImpl() })
                .withBean(EndUserPrincipalResolver::class.java, { EndUserPrincipalResolver { resolver.resolve(it) } })
                .withBean(Clock::class.java, { FlowContextTestSupport.CLOCK })
                .withBean(SystemFlowRefusalMetrics::class.java, { MicrometerSystemFlowRefusalMetrics(registry) })
                .run { ctx ->
                    ctx.startupFailure shouldBe null
                    val registrations = ctx.getBeansOfType(FilterRegistrationBean::class.java).values
                    block(
                        registrations
                            .filter {
                                (it.filter as Any).javaClass.simpleName in
                                    setOf("SyncEdgeCallerFilter", "FlowContextFilter")
                            }.sortedBy { it.order }
                            .map { it.filter as Filter },
                    )
                }
        }
    }

    /** Runs the two filters in order; returns the response status and whether the handler ran. */
    private fun call(
        filters: List<Filter>,
        method: String,
        path: String,
        caller: String?,
        flowContext: String? = null,
        authorization: String? = null,
        handler: () -> Unit = {},
    ): Pair<Int, Boolean> {
        val request = MockHttpServletRequest(method, path)
        if (caller != null) request.setAttribute(ServiceCaller.REQUEST_ATTRIBUTE, caller)
        if (flowContext != null) request.addHeader(FlowContext.HEADER_NAME, flowContext)
        if (authorization != null) request.addHeader("Authorization", authorization)
        val response = MockHttpServletResponse()
        var ran = false
        val terminal =
            FilterChain { _, _ ->
                ran = true
                handler()
            }
        val chain = MockFilterChain(javax(terminal), *filters.toTypedArray())
        chain.doFilter(request, response)
        return response.status to ran
    }

    private fun javax(terminal: FilterChain): jakarta.servlet.Servlet =
        object : jakarta.servlet.http.HttpServlet() {
            override fun service(
                req: jakarta.servlet.http.HttpServletRequest,
                res: jakarta.servlet.http.HttpServletResponse,
            ) = terminal.doFilter(req, res)
        }

    private fun valid(
        caller: String = cp,
        ref: String = "e-1",
    ) = FlowContextTestSupport.contextFor(tenant, FlowEntity.entity(ref), "HUMAN", caller)

    private fun series(): Map<Triple<String, String, String>, Double> =
        registry.meters
            .filter { it.id.name == "gst_system_flow_refused_total" }
            .associate { meter ->
                meter.id.tags
                    .map { it.key }
                    .toSet() shouldBe setOf("caller_service", "operation", "reason")

                fun tag(key: String) = meter.id.getTag(key)!!
                Triple(tag("caller_service"), tag("operation"), tag("reason")) to
                    registry.counter(meter.id.name, meter.id.tags).count()
            }

    @Test
    fun `INV-AC-24994 (1) a verified caller the line does not name is counted not_declared_caller`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "GET", "/internal/v1/a", "ingestion-svc").first shouldBe 403
        series() shouldBe mapOf(Triple("ingestion-svc", "GET /internal/v1/a", "not_declared_caller") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (2) a caller with no mapping is unknown`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "GET", "/internal/v1/a", null).first shouldBe 403
        series() shouldBe mapOf(Triple("unknown", "GET /internal/v1/a", "not_declared_caller") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (3) a listed operation without X-Flow-Context is context_missing`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "POST", "/internal/v1/flow/42", cp).first shouldBe 403
        series() shouldBe mapOf(Triple(cp, "POST /internal/v1/flow/{id}", "context_missing") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (4) an unverifiable context is context_invalid`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "POST", "/internal/v1/flow/42", cp, "a.b.c").first shouldBe 403
        series() shouldBe mapOf(Triple(cp, "POST /internal/v1/flow/{id}", "context_invalid") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (4) a context naming another caller is context_invalid`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "POST", "/internal/v1/flow/42", cp, valid(caller = "payload-svc")).first shouldBe 403
        series() shouldBe mapOf(Triple(cp, "POST /internal/v1/flow/{id}", "context_invalid") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (5) a valid context for another entity is entity_outside`(
        @TempDir dir: Path,
    ) = context(dir) {
        val result =
            call(it, "POST", "/internal/v1/flow/42", cp, valid(ref = "e-1")) {
                FlowContext.current()!!.requireEntity("e-2")
            }
        result.first shouldBe 403
        series() shouldBe mapOf(Triple(cp, "POST /internal/v1/flow/{id}", "entity_outside") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (8) a person token that does not resolve is 401 and counted unauthenticated`(
        @TempDir dir: Path,
    ) = context(dir) {
        resolver = EndUserPrincipalResolver { null }
        call(it, "POST", "/internal/v1/flow/42", cp, valid(), "Bearer x").first shouldBe 401
        series() shouldBe mapOf(Triple(cp, "POST /internal/v1/flow/{id}", "unauthenticated") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (9) an unreachable token issuer is 503 and counted issuer_unavailable`(
        @TempDir dir: Path,
    ) = context(dir) {
        resolver = EndUserPrincipalResolver { throw TokenIssuerUnavailableException() }
        call(it, "POST", "/internal/v1/flow/42", cp, valid(), "Bearer x").first shouldBe 503
        series() shouldBe mapOf(Triple(cp, "POST /internal/v1/flow/{id}", "issuer_unavailable") to 1.0)
    }

    @Test
    fun `INV-AC-24994 (6) an accepted call is not counted, nor is a call outside both filters`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "POST", "/internal/v1/flow/42", cp, valid()) { FlowContext.current()!!.requireEntity("e-1") } shouldBe
            (200 to true)
        call(it, "GET", "/internal/v1/a", cp) shouldBe (200 to true)
        call(it, "GET", "/v1/public", null) shouldBe (200 to true)
        series() shouldBe emptyMap()
    }

    @Test
    fun `INV-AC-24994 (7) a path with no line is unmatched and never the raw path`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "GET", "/internal/v1/zz/secret-id-123", cp).first shouldBe 403
        series() shouldBe mapOf(Triple(cp, "unmatched", "not_declared_caller") to 1.0)
    }

    @Test
    fun `INV-AC-24994 a refusal counts once when both the callers filter and the context fail`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "POST", "/internal/v1/flow2/9", "payload-svc").first shouldBe 403
        series() shouldBe mapOf(Triple("payload-svc", "POST /internal/v1/flow2/{id}", "not_declared_caller") to 1.0)
    }

    @Test
    fun `INV-AC-24994 two callers on one operation are two series and the tags never gain tenant`(
        @TempDir dir: Path,
    ) = context(dir) {
        call(it, "POST", "/internal/v1/flow/1", cp)
        call(it, "POST", "/internal/v1/flow/2", "payload-svc")
        call(it, "POST", "/internal/v1/flow/3", cp, valid())
            .let { _ -> }
        series() shouldBe
            mapOf(
                Triple(cp, "POST /internal/v1/flow/{id}", "context_missing") to 1.0,
                Triple("payload-svc", "POST /internal/v1/flow/{id}", "context_missing") to 1.0,
            )
        registry.meters.none { m -> m.id.tags.any { it.key == "tenant" || it.value == tenant } } shouldBe true
    }
}
