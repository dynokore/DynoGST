package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.ConsoleDb
import com.dynokore.gst.consoleBff.adapters.session.ConsoleCsrfFilter
import com.dynokore.gst.consoleBff.adapters.session.JooqSessionStore
import com.dynokore.gst.consoleBff.adapters.session.SessionCookie
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.identity.WorkloadTokenVerifier
import com.dynokore.platform.serviceruntime.identity.WorkloadVerification
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import jakarta.servlet.Filter
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.SpringApplication
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val WORKLOAD_VALUE = "test-workload-token-fixed"
private const val BEARER_A = "Bearer test-bearer-user-a"
private const val BEARER_B = "Bearer test-bearer-user-b"
private const val USER_A = "user-a"
private const val USER_B = "user-b"
private const val EX_A_E1 = "aaaaaaaa-0000-0000-0000-000000000001"
private const val EX_A_E2 = "aaaaaaaa-0000-0000-0000-000000000002"
private const val EX_B_E1 = "bbbbbbbb-0000-0000-0000-000000000001"
private const val DOC_A_E1 = "dddddddd-0000-0000-0000-00000000a001"

/** The two test beans of INV-T-29818: each accepts exact fixed values and refuses every other. */
@Configuration(proxyBeanMethods = false)
class TenantBindingTestBeans {
    @Bean
    fun testWorkloadTokenVerifier() =
        WorkloadTokenVerifier { token ->
            if (token?.value ==
                WORKLOAD_VALUE
            ) {
                WorkloadVerification.Verified("test-gateway")
            } else {
                WorkloadVerification.Refused("invalid")
            }
        }

    @Bean
    fun testEndUserPrincipalResolver() =
        EndUserPrincipalResolver { authorization ->
            when (authorization) {
                BEARER_A -> EndUserPrincipal(USER_A, TenantId.of(Fixture.TENANT_A), setOf(EntityRef("E1")))
                BEARER_B -> EndUserPrincipal(USER_B, TenantId.of(Fixture.TENANT_B), setOf(EntityRef("E1")))
                else -> null
            }
        }

    /** Outermost test filter: what stays bound on the thread after the whole chain returned. */
    @Bean
    fun boundAfterRequestProbe(tenants: TenantContext) =
        FilterRegistrationBean<Filter>(
            Filter { request, response, chain ->
                try {
                    chain.doFilter(request, response)
                } finally {
                    Fixture.boundAfter += runCatching { tenants.current().value.toString() }.getOrDefault("none")
                }
            },
        ).apply { order = Ordered.HIGHEST_PRECEDENCE }
}

/** State shared by the test beans and the cases. */
object Fixture {
    const val TENANT_A = "11111111-1111-1111-1111-11111111aaaa"
    const val TENANT_B = "22222222-2222-2222-2222-22222222bbbb"

    val boundAfter = CopyOnWriteArrayList<String>()
}

/**
 * INV-AC-29817: the five console operations that use console-bff's own tables, over HTTP on the started application
 * with every filter registration enabled, a real PostgreSQL as the role `console_bff_runtime`, a real console
 * session cookie and both platform headers. Only the workload verifier and the end-user resolver are test beans.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConsoleHttpTenantBindingTest {
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var dir: Path
    private lateinit var owner: HttpServer
    private val ownerCalls = CopyOnWriteArrayList<String>()
    private val txOpenAtOwner = CopyOnWriteArrayList<Int>()
    private val json = JsonMapper.builder().build()
    private val client = HttpClient.newHttpClient()
    private var port = 0
    private lateinit var cookie: String
    private lateinit var csrfToken: String

    @BeforeAll
    fun start() {
        dir = Files.createTempDirectory(Path.of(System.getenv("TMPDIR") ?: "build"), "tenant-binding")
        owner = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        owner.createContext("/") { exchange ->
            ownerCalls += "${exchange.requestMethod} ${exchange.requestURI.path}"
            txOpenAtOwner += openTransactions()
            val post = exchange.requestMethod == "POST"
            val body = if (post) """{"overriddenAt":"2026-11-10T10:00:00Z"}""" else """{"version":3}"""
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (post) 201 else 200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        owner.start()
        val ownerUrl = "http://127.0.0.1:${owner.address.port}"
        val args =
            ConsoleContext.overrides(
                dir,
                "spring.datasource.url=${ConsoleDb.jdbcUrl}",
                "server.port=0",
                "management.server.port=0",
                "console.payload-svc-url=$ownerUrl",
                "console.submission-svc-url=$ownerUrl",
            )
        // ConsoleContext writes its own binding secret; the schema's bound_tenant() verifies ConsoleDb's
        Files.writeString(dir.resolve("tenancy/binding-key-current"), ConsoleDb.BINDING_SECRET)
        context =
            SpringApplication(TenantBindingTestBeans::class.java, ConsoleBffApplication::class.java)
                .run(
                    *args
                        .associateBy { it.substringBefore("=") }
                        .values
                        .map { "--$it" }
                        .toTypedArray(),
                )
        port = context.environment.getProperty("local.server.port")!!.toInt()
        grantUserA()
        val session = context.getBean(JooqSessionStore::class.java).create(Fixture.TENANT_A, USER_A, 1, Instant.now())
        cookie = session.cookieValue
        csrfToken = session.csrfToken
    }

    @AfterAll
    fun stop() {
        context.close()
        owner.stop(0)
        dir.toFile().deleteRecursively()
    }

    @BeforeEach
    fun seed() {
        Fixture.boundAfter.clear()
        ownerCalls.clear()
        txOpenAtOwner.clear()
        ConsoleDb.superuser().use { c ->
            c.createStatement().execute(
                """
                truncate console_bff.exception, console_bff.deferral, console_bff.portfolio_period,
                         console_bff.portfolio_readiness;
                insert into console_bff.exception values
                  ('${Fixture.TENANT_A}', '$EX_A_E1', 'E1', '$DOC_A_E1', 'PAY-006', 'OPEN', now(), 'Payload', 'BLOCK', 'P1', 1),
                  ('${Fixture.TENANT_A}', '$EX_A_E2', 'E2', 'dddddddd-0000-0000-0000-00000000a002', 'PAY-006', 'OPEN', now(), 'Payload', 'BLOCK', 'P1', 2),
                  ('${Fixture.TENANT_B}', '$EX_B_E1', 'E1', 'dddddddd-0000-0000-0000-00000000b001', 'PAY-006', 'OPEN', now(), 'Payload', 'BLOCK', 'P1', 3);
                insert into console_bff.portfolio_period values
                  ('${Fixture.TENANT_A}', 'E1', '2026-Q4', 'DUE', '2027-01-31', null, false),
                  ('${Fixture.TENANT_A}', 'E2', '2026-Q4', 'DUE', '2027-01-31', null, false),
                  ('${Fixture.TENANT_B}', 'E1', '2026-Q4', 'DUE', '2027-01-31', null, false);
                """.trimIndent(),
            )
        }
    }

    private fun grantUserA() {
        val replica = context.getBean(AuthorityReplica::class.java)
        val roles = context.getBean(OperationRoleMap::class.java)
        replica.onSnapshotComplete(1)
        var version = 1L
        listOf("exception.view", "period-readiness.view", "exception.defer", "validation.override").forEach { key ->
            val role =
                roles
                    .rolesFor(key)
                    .entries
                    .first { it.value == CellAllowance.PERMITTED }
                    .key
            version++
            replica.accept(
                AuthorityChanged(
                    TenantId.of(Fixture.TENANT_A),
                    USER_A,
                    version,
                    AuthorityRecord.RoleGrantRecord(
                        "g-$version",
                        RoleGrantState.ACTIVE,
                        RoleGrant(role, GrantScope.ENTITY, "E1", Instant.now().minusSeconds(60)),
                    ),
                ),
            )
        }
    }

    private fun openTransactions(): Int =
        ConsoleDb.superuser().use { c ->
            c
                .createStatement()
                .executeQuery(
                    "select count(*) from pg_stat_activity where usename = '${ConsoleDb.RUNTIME}' " +
                        "and state like 'idle in transaction%' and query like '%\"exception\"%'",
                ).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
        }

    private fun send(
        method: String,
        path: String,
        body: String? = null,
        workload: String? = WORKLOAD_VALUE,
        bearer: String? = BEARER_A,
    ): HttpResponse<String> {
        val builder =
            HttpRequest
                .newBuilder(URI("http://localhost:$port$path"))
                .header("Cookie", "${SessionCookie.NAME}=$cookie")
                .header("Accept", "application/json")
        if (method == "POST") builder.header(ConsoleCsrfFilter.HEADER, csrfToken)
        workload?.let { builder.header("X-Workload-Token", it) }
        bearer?.let { builder.header("Authorization", it) }
        if (body != null) builder.header("Content-Type", "application/json")
        builder.method(
            method,
            body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody(),
        )
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun scalar(sql: String): String =
        ConsoleDb.superuser().use { c ->
            c.createStatement().executeQuery(sql).use { rs ->
                rs.next()
                rs.getString(1)
            }
        }

    /** The probe filter records after the answer is written, so wait (bounded) for its record before asserting. */
    private fun noneBoundAfter() {
        val deadline = System.nanoTime() + PROBE_WAIT_NANOS
        while (Fixture.boundAfter.isEmpty() && System.nanoTime() < deadline) Thread.sleep(PROBE_POLL_MS)
        Fixture.boundAfter.isNotEmpty() shouldBe true
        Fixture.boundAfter.all { it == "none" } shouldBe true
    }

    @Test
    fun `INV-AC-29817 getExceptions answers the tenant A rows of the caller's entities and no tenant B row`() {
        val response = send("GET", "/v1/exceptions?limit=50&deferred=false")
        response.statusCode() shouldBe 200
        response.body() shouldContain EX_A_E1
        response.body() shouldNotContain EX_A_E2
        response.body() shouldNotContain EX_B_E1
        noneBoundAfter()
    }

    @Test
    fun `INV-AC-29817 getPortfolio answers the tenant A rows of the caller's entities and no tenant B row`() {
        val response = send("GET", "/v1/portfolio?limit=50")
        response.statusCode() shouldBe 200
        val entities = json.readTree(response.body())["items"].values().map { it["entityRef"].asString() }
        entities shouldBe listOf("E1")
        scalar("select count(*) from console_bff.portfolio_period where tenant_id = '${Fixture.TENANT_B}'") shouldBe "1"
        noneBoundAfter()
    }

    @Test
    fun `INV-AC-29817 deferDocument stores the tenant A row for the acting user and undeferDocument changes it`() {
        val deferred =
            send("POST", "/bff/entities/E1/deferrals", """{"target":{"kind":"DOCUMENT","ref":"$DOC_A_E1"}}""")
        deferred.statusCode() shouldBe 200
        scalar(
            "select tenant_id || '|' || deferred_by || '|' || state from console_bff.deferral",
        ) shouldBe "${Fixture.TENANT_A}|$USER_A|DEFERRED"
        val id = json.readTree(deferred.body())["deferralId"].asString()
        val undone = send("POST", "/bff/entities/E1/deferrals/$id/undo")
        undone.statusCode() shouldBe 200
        scalar("select state from console_bff.deferral where deferral_id = '$id'") shouldBe "UNDONE"
        noneBoundAfter()
    }

    @Test
    fun `INV-AC-29817 overrideException finds the tenant A exception with no transaction open at the owner call`() {
        val response = send("POST", "/bff/exceptions/$EX_A_E1/override", """{"reason":"fixture reason"}""")
        response.statusCode() shouldBe 200
        ownerCalls.isEmpty() shouldBe false
        txOpenAtOwner.all { it == 0 } shouldBe true
        noneBoundAfter()
    }

    @Test
    fun `INV-AC-29817 overrideException answers not found for a tenant B exception id and calls no owner`() {
        val response = send("POST", "/bff/exceptions/$EX_B_E1/override", """{"reason":"fixture reason"}""")
        response.statusCode() shouldBe 404
        ownerCalls shouldBe emptyList()
        noneBoundAfter()
    }

    @Test
    fun `INV-AC-29817 without the workload header the answer is 401 SRT-003 and no row changes`() {
        refusedWithoutChange(send("POST", "/bff/entities/E1/deferrals", DEFER_BODY, workload = null))
    }

    @Test
    fun `INV-AC-29817 without the Authorization header the answer is 401 SRT-003 and no row changes`() {
        refusedWithoutChange(send("POST", "/bff/entities/E1/deferrals", DEFER_BODY, bearer = null))
    }

    private fun refusedWithoutChange(response: HttpResponse<String>) {
        response.statusCode() shouldBe 401
        response.body() shouldContain "SRT-003"
        scalar("select count(*) from console_bff.deferral") shouldBe "0"
    }

    private companion object {
        const val PROBE_WAIT_NANOS = 3_000_000_000L
        const val PROBE_POLL_MS = 10L

        val DEFER_BODY = """{"target":{"kind":"DOCUMENT","ref":"$DOC_A_E1"}}"""
    }
}
