package com.dynokore.gst.ingestion.adapters.clients

import com.dynokore.gst.ingestion.application.backfill.SubmissionScopeRead
import com.dynokore.gst.ingestion.application.backfill.SubmissionScopeSource
import com.dynokore.gst.ingestion.domain.backfill.DatePeriod
import com.dynokore.platform.serviceruntime.client.InternalRestClientAutoConfiguration
import com.dynokore.platform.serviceruntime.identity.WorkloadToken
import com.dynokore.platform.serviceruntime.identity.WorkloadTokenPropagationInterceptor
import com.dynokore.platform.serviceruntime.resilience.BulkheadProperties
import com.dynokore.platform.serviceruntime.resilience.CircuitBreakerProperties
import com.dynokore.platform.serviceruntime.resilience.EdgeProperties
import com.dynokore.platform.serviceruntime.resilience.ResilienceProperties
import com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry
import com.dynokore.platform.serviceruntime.resilience.RetryProperties
import com.dynokore.platform.serviceruntime.resilience.http.CurrentEndUserToken
import com.dynokore.platform.serviceruntime.resilience.http.DeadlinePropagationInterceptor
import com.dynokore.platform.serviceruntime.resilience.http.EndUserTokenPropagationInterceptor
import com.dynokore.platform.serviceruntime.resilience.resilience4j.Resilience4jResilienceRegistry
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.client.ClientHttpRequestInterceptor
import java.net.ServerSocket
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import kotlin.time.measureTimedValue

/**
 * The adapter of `getSubmissionScope` against a stub HTTP server of tenancy-svc (INV-T-27016): the client is the
 * generated one, the builder is the bean `internalRestClientBuilder` with the interceptors service-runtime
 * contributes, and the policy is the registry's policy of the edge `ingestion-svc->tenancy-svc`.
 */
class TenancySubmissionScopeAdapterTest {
    private val stub = CanonicalStub()
    private val clock = Clock.systemUTC()
    private val entityRef = "ENT-3F2A9C"

    @AfterEach
    fun stopStub() = stub.close()

    /** The production registry gives an unknown name its default policy; this one resolves the one edge only. */
    private fun registry(properties: EdgeProperties = EdgeProperties()): ResilienceRegistry {
        val delegate = Resilience4jResilienceRegistry(ResilienceProperties(edges = mapOf(EDGE to properties)), clock)
        return ResilienceRegistry { edge ->
            require(edge == EDGE) { "no resilience policy for the edge $edge" }
            delegate.forEdge(edge)
        }
    }

    private fun runner(
        url: String?,
        registry: ResilienceRegistry,
    ): ApplicationContextRunner =
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    InternalRestClientAutoConfiguration::class.java,
                    PropertyPlaceholderAutoConfiguration::class.java,
                ),
            ).withBean("deadline", ClientHttpRequestInterceptor::class.java, { DeadlinePropagationInterceptor(clock) })
            .withBean(
                "workload",
                ClientHttpRequestInterceptor::class.java,
                { WorkloadTokenPropagationInterceptor { WorkloadToken("workload-token-of-ingestion") } },
            ).withBean("endUser", ClientHttpRequestInterceptor::class.java, { EndUserTokenPropagationInterceptor() })
            .withBean(ResilienceRegistry::class.java, { registry })
            .withBean(Clock::class.java, { clock })
            .withUserConfiguration(TenancySubmissionScopeAdapter::class.java)
            .withPropertyValues(*listOfNotNull(url?.let { "ingestion.tenancy-svc-url=$it" }).toTypedArray())

    private fun <T> withAdapter(
        registry: ResilienceRegistry = registry(),
        url: String = stub.url,
        block: (SubmissionScopeSource) -> T,
    ): T {
        var result: T? = null
        runner(url, registry).run { context ->
            context.startupFailure shouldBe null
            result = block(context.getBean(SubmissionScopeSource::class.java))
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /**
     * One answered call under the default timeout, so that class loading of a cold JVM is not spent inside the short
     * timeout of the case that follows: without it that call can time out before the request reaches the stub.
     */
    private fun warmUp() {
        stub.reply = ok()
        withAdapter { it.read(entityRef) }
        stub.seen.clear()
    }

    private fun ok(members: String = "") = CanonicalStub.Reply(200, """{"entityRef":"$entityRef"$members}""")

    private val period = ""","currentPeriod":{"periodStart":"2026-10-01","periodEnd":"2026-12-31"}"""

    private fun SubmissionScopeRead.unavailableReason(): String =
        shouldBeInstanceOf<SubmissionScopeRead.Unavailable>().reason.also { it shouldContain EDGE }

    @Test
    fun `INV-AC-27015 a 200 answer maps the date and the period`() {
        stub.reply = ok(""","submissionActivatedOn":"2026-09-15"$period""")
        withAdapter { it.read(entityRef) } shouldBe
            SubmissionScopeRead.Answer(
                LocalDate.of(2026, 9, 15),
                DatePeriod(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 12, 31)),
            )
        stub.seen.size shouldBe 1
    }

    @Test
    fun `INV-AC-27015 a 200 answer with neither member maps both to null`() {
        stub.reply = ok()
        withAdapter { it.read(entityRef) } shouldBe SubmissionScopeRead.Answer(null, null)
    }

    @Test
    fun `INV-AC-27015 a 200 answer with unknown members is read without them`() {
        val current = """{"periodStart":"2026-10-01","periodEnd":"2026-12-31","position":"CURRENT"}"""
        stub.reply = ok(""","later":1,"currentPeriod":$current""")
        withAdapter { it.read(entityRef) } shouldBe
            SubmissionScopeRead.Answer(null, DatePeriod(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 12, 31)))
    }

    @Test
    fun `INV-AC-27015 a 404 is Unavailable`() {
        stub.reply = CanonicalStub.Reply(404, """{"code":"X","status":404}""")
        withAdapter { it.read(entityRef) }.unavailableReason() shouldContain "HTTP 404"
    }

    @Test
    fun `INV-AC-27015 a 500 is Unavailable`() {
        stub.reply = CanonicalStub.Reply(500)
        withAdapter { it.read(entityRef) }.unavailableReason() shouldContain "HTTP 500"
    }

    @Test
    fun `INV-AC-27015 a 5xx is retried as the edge allows and a 404 is not`() {
        val retry =
            RetryProperties(maxAttempts = 2, initialBackoff = Duration.ofMillis(10), maxBackoff = Duration.ofMillis(20))
        stub.reply = CanonicalStub.Reply(503)
        withAdapter(registry(EdgeProperties(retry = retry))) { it.read(entityRef) }
            .unavailableReason() shouldContain "HTTP 503"
        stub.seen.size shouldBe 2
        stub.seen.clear()
        stub.reply = CanonicalStub.Reply(404)
        withAdapter(registry(EdgeProperties(retry = retry))) { it.read(entityRef) }.unavailableReason()
        stub.seen.size shouldBe 1
    }

    @Test
    fun `INV-AC-27015 any other status is Unavailable`() {
        listOf(201, 202, 204, 302, 400, 401, 403, 409, 429, 502).forEach { status ->
            stub.reply = CanonicalStub.Reply(status, if (status == 204) "" else """{"entityRef":"$entityRef"}""")
            withAdapter { it.read(entityRef) }.unavailableReason() shouldContain "HTTP $status"
        }
    }

    @Test
    fun `INV-AC-27015 a 200 whose body is not the contract's is Unavailable`() {
        listOf(
            "",
            "null",
            "[]",
            "not json",
            "{}",
            """{"entityRef":"$entityRef","submissionActivatedOn":"tomorrow"}""",
            """{"entityRef":"$entityRef","currentPeriod":{"periodStart":"2026-10-01"}}""",
            """{"entityRef":"$entityRef","currentPeriod":{"periodStart":"2026-12-31","periodEnd":"2026-10-01"}}""",
            """{"entityRef":"$entityRef","submissionActivatedOn":0}""",
            """{"entityRef":"$entityRef","currentPeriod":{"periodStart":0,"periodEnd":99999}}""",
            """{"entityRef":"$entityRef","submissionActivatedOn":[2026,10,1]}""",
            """{"entityRef":"$entityRef","submissionActivatedOn":""}""",
            """{"entityRef":"$entityRef","submissionActivatedOn":null}""",
            """{"entityRef":"$entityRef","submissionActivatedOn":"2026-10-01T00:00:00Z"}""",
            """{"entityRef":"$entityRef","submissionActivatedOn":"2026-02-30"}""",
            """{"entityRef":"$entityRef","currentPeriod":{"periodStart":"2026-10-01","periodEnd":[2026,12,31]}}""",
            """{"entityRef":"$entityRef","currentPeriod":""}""",
        ).forEach { body ->
            stub.reply = CanonicalStub.Reply(200, body)
            withClue(body) { withAdapter { it.read(entityRef) }.unavailableReason() shouldContain "200" }
        }
    }

    @Test
    fun `INV-AC-27015 a hung stub is Unavailable at the edge timeout`() {
        warmUp()
        // the timeout leaves a slow runner room to deliver the request; the answer still comes well after it
        stub.reply = CanonicalStub.Reply(200, ok().body, delayMillis = 4000)
        val (read, elapsed) =
            withAdapter(registry(EdgeProperties(timeout = Duration.ofMillis(1000)))) {
                measureTimedValue { it.read(entityRef) }
            }
        read.unavailableReason() shouldContain "timed out"
        elapsed.inWholeMilliseconds shouldBeLessThan 1800L
        stub.seen.size shouldBe 1
    }

    @Test
    fun `INV-AC-27015 a refused connection is Unavailable`() {
        val closed = ServerSocket(0).use { it.localPort }
        withAdapter(url = "http://127.0.0.1:$closed") { it.read(entityRef) }
            .unavailableReason() shouldContain "refused"
    }

    @Test
    fun `INV-AC-27015 the open breaker is Unavailable without a call`() {
        val breaker = CircuitBreakerProperties(slidingWindowSize = 2, waitDurationInOpenState = Duration.ofMinutes(1))
        stub.reply = CanonicalStub.Reply(500)
        withAdapter(registry(EdgeProperties(circuitBreaker = breaker))) { adapter ->
            repeat(2) { adapter.read(entityRef) }
            stub.seen.size shouldBe 2
            stub.reply = ok()
            adapter.read(entityRef).unavailableReason() shouldContain "call not permitted"
            stub.seen.size shouldBe 2
        }
    }

    @Test
    fun `INV-AC-27015 a full bulkhead is Unavailable without a call`() {
        stub.reply = CanonicalStub.Reply(200, ok().body, delayMillis = 1500)
        withAdapter(registry(EdgeProperties(bulkhead = BulkheadProperties(maxConcurrentCalls = 1)))) { adapter ->
            val first = CompletableFuture.supplyAsync { adapter.read(entityRef) }
            val giveUp = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (stub.seen.isEmpty() && System.nanoTime() < giveUp) Thread.onSpinWait()
            stub.seen.size shouldBe 1
            adapter.read(entityRef).unavailableReason() shouldContain "call not permitted"
            stub.seen.size shouldBe 1
            first.join()
        }
    }

    @Test
    fun `INV-AC-27015 the call goes to the path of getSubmissionScope for the given entity`() {
        stub.reply = ok()
        withAdapter { adapter ->
            CurrentEndUserToken.callWith("Bearer end-user-1") { adapter.read(entityRef) }
            adapter.read("ENT-OTHER")
        }
        val first = stub.seen.first()
        first.method shouldBe "GET"
        first.path shouldBe "/internal/v1/tenancy/entities/ENT-3F2A9C/submission-scope"
        first.headers["authorization"] shouldBe "Bearer end-user-1"
        first.headers["x-workload-token"] shouldBe "workload-token-of-ingestion"
        (first.headers.getValue("x-deadline-ms").toLong() in 1..2000L) shouldBe true
        stub.seen.last().path shouldBe "/internal/v1/tenancy/entities/ENT-OTHER/submission-scope"
    }

    @Test
    fun `the context does not start without ingestion tenancy-svc-url or with a blank one`() {
        runner(null, registry()).run { (it.startupFailure != null) shouldBe true }
        runner(" ", registry()).run { (it.startupFailure != null) shouldBe true }
    }

    private companion object {
        const val EDGE = "ingestion-svc->tenancy-svc"
    }
}
