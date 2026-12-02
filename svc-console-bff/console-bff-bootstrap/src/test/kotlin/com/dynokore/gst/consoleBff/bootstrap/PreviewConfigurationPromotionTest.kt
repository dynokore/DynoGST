package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.ConsoleDb
import com.dynokore.gst.consoleBff.adapters.session.JooqSessionStore
import com.dynokore.gst.consoleBff.adapters.session.SessionCookie
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantId
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

private const val AUTHOR = "user-a"
private const val NO_GRANT = "user-b"
private const val BEARER_AUTHOR = "Bearer test-bearer-user-a"
private const val BEARER_NO_GRANT = "Bearer test-bearer-user-b"
private const val WORKLOAD = "test-workload-token-fixed"
private const val BUNDLE = "bundle-1"
private const val OTHER_BUNDLE = "bundle-2"
private const val ROUTE_START = "/bff/configuration-bundles/"
private const val ROUTE_END = "/promotion-diff"
private const val CSV_HEADER = "internalTaxCode,description,irasCode,rate,sourceClass,citation\r\n"

/** The mapping pack of the sandbox bundle: the rule SALES-STD has rate 8, production's active pack has rate 9. */
private const val SANDBOX_CSV =
    CSV_HEADER + "SALES-STD,Standard rated,SR,8,PRIMARY,IRAS\r\n" + "ZERO,Zero rated,ZR,0,PRIMARY,IRAS\r\n"
private const val PRODUCTION_RATE = "9"
private const val SANDBOX_TRIPLES =
    """{"bundleId":"$BUNDLE","triples":[{"entityRef":"E-001","constitution":"PTE_LTD",""" +
        """"senderId":"0195:201912345A","supplierId":"0195:201912345A","supplierGstn":"201912345A",""" +
        """"effectiveFrom":"2026-04-01"}]}"""

/** A stub owning service on loopback: it records every call as `METHOD path` and answers through [handler]. */
private class OwnerStub(
    private val handler: (HttpExchange, String) -> Unit,
) {
    val calls = CopyOnWriteArrayList<String>()
    val diffBodies = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange ->
            calls += "${exchange.requestMethod} ${exchange.requestURI.path}"
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            handler(exchange, body)
        }
        server.start()
    }

    fun stop() = server.stop(0)

    fun reset() {
        calls.clear()
        diffBodies.clear()
    }
}

private fun HttpExchange.reply(
    status: Int,
    type: String,
    body: String,
) {
    val bytes = body.toByteArray()
    responseHeaders.add("Content-Type", type)
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

/**
 * INV-AC-14239: previewConfigurationPromotion over HTTP on the started application with every filter registration
 * enabled (the real session, rate-limit and read-authorisation filters), a real PostgreSQL, and stub owning services
 * on loopback. Only the workload verifier and the end-user resolver are test beans (TenantBindingTestBeans).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PreviewConfigurationPromotionTest {
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var dir: Path
    private lateinit var rules: OwnerStub
    private lateinit var masterdata: OwnerStub
    private val json = JsonMapper.builder().build()
    private val client = HttpClient.newHttpClient()
    private var port = 0
    private lateinit var authorCookie: String
    private lateinit var noGrantCookie: String

    @BeforeAll
    fun start() {
        dir = Files.createTempDirectory(Path.of(System.getenv("TMPDIR") ?: "build"), "preview-promotion")
        rules = rulesStub()
        masterdata = masterdataStub()
        val args =
            ConsoleContext.overrides(
                dir,
                "spring.datasource.url=${ConsoleDb.jdbcUrl}",
                "server.port=0",
                "management.server.port=0",
                "console.rules-svc-url=${rules.url}",
                "console.masterdata-svc-url=${masterdata.url}",
            )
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
        grant(AUTHOR, "mapping-pack.author", 2)
        grant(AUTHOR, "entity-config.manage", 3)
        val sessions = context.getBean(JooqSessionStore::class.java)
        authorCookie = sessions.create(Fixture.TENANT_A, AUTHOR, 1, Instant.now()).cookieValue
        noGrantCookie = sessions.create(Fixture.TENANT_B, NO_GRANT, 1, Instant.now()).cookieValue
    }

    // rules-svc: exportMappingPack serves the sandbox bundle only; diffMappingPackBundle compares the posted
    // part with production's active pack (SALES-STD at rate 9, ZERO at rate 0) and never reads a bundle id
    private fun rulesStub(): OwnerStub =
        OwnerStub { exchange, body ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "GET" && path == "/internal/v1/rules/mapping-packs/$BUNDLE/export" -> {
                    exchange.reply(200, "text/csv", SANDBOX_CSV)
                }

                exchange.requestMethod == "POST" && path == "/internal/v1/rules/mapping-pack-diffs" -> {
                    rules.diffBodies += body
                    exchange.reply(200, "application/json", productionDiff(json.readTree(body)))
                }

                else -> {
                    exchange.reply(404, "application/json", "{}")
                }
            }
        }

    private fun masterdataStub(): OwnerStub =
        OwnerStub { exchange, body ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "GET" &&
                    path == "/internal/v1/masterdata/identity-triple-bundles/$BUNDLE" -> {
                    exchange.reply(200, "application/json", SANDBOX_TRIPLES)
                }

                exchange.requestMethod == "POST" && path == "/internal/v1/masterdata/identity-triple-diffs" -> {
                    masterdata.diffBodies += body
                    exchange.reply(
                        200,
                        "application/json",
                        """{"changes":[{"path":"triples[E-001].supplierGstn","change":"ADDED",""" +
                            """"proposed":"201912345A"}]}""",
                    )
                }

                else -> {
                    exchange.reply(404, "application/json", "{}")
                }
            }
        }

    @AfterAll
    fun stop() {
        context.close()
        rules.stop()
        masterdata.stop()
        dir.toFile().deleteRecursively()
    }

    @BeforeEach
    fun clear() {
        rules.reset()
        masterdata.reset()
    }

    /** The owning service's diff of the posted part against production: one CHANGED per entry whose rate differs. */
    private fun productionDiff(part: JsonNode): String {
        val changes =
            part["entries"].values().mapNotNull { entry ->
                val production = if (entry["internalTaxCode"].asString() == "SALES-STD") PRODUCTION_RATE else "0"
                val proposed = entry["rate"].asString()
                if (proposed == production) {
                    null
                } else {
                    """{"path":"entries[${entry["internalTaxCode"].asString()}].rate","change":"CHANGED",""" +
                        """"current":"$production","proposed":"$proposed"}"""
                }
            }
        return """{"changes":[${changes.joinToString(",")}]}"""
    }

    private fun grant(
        principal: String,
        key: String,
        version: Long,
    ) {
        val replica = context.getBean(AuthorityReplica::class.java)
        val role =
            context
                .getBean(OperationRoleMap::class.java)
                .rolesFor(key)
                .entries
                .first { it.value == CellAllowance.PERMITTED }
                .key
        if (version == 2L) replica.onSnapshotComplete(1)
        replica.accept(
            AuthorityChanged(
                TenantId.of(Fixture.TENANT_A),
                principal,
                version,
                AuthorityRecord.RoleGrantRecord(
                    "g-$key",
                    RoleGrantState.ACTIVE,
                    RoleGrant(role, GrantScope.TENANT, Fixture.TENANT_A, Instant.now().minusSeconds(60)),
                ),
            ),
        )
    }

    private fun preview(
        bundleId: String,
        domain: String,
        cookie: String = authorCookie,
        bearer: String = BEARER_AUTHOR,
    ): HttpResponse<String> =
        client.send(
            HttpRequest
                .newBuilder(URI("http://localhost:$port$ROUTE_START$bundleId$ROUTE_END?domain=$domain"))
                .header("Cookie", "${SessionCookie.NAME}=$cookie")
                .header("Accept", "application/json")
                .header("X-Workload-Token", WORKLOAD)
                .header("Authorization", bearer)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun tables(): List<String> =
        ConsoleDb.superuser().use { c ->
            c
                .createStatement()
                .executeQuery(
                    "select table_schema || '.' || table_name from information_schema.tables " +
                        "where table_schema = 'console_bff' order by 1",
                ).use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
        }

    private fun migrationFiles(): List<Path> =
        Files.list(Path.of("..", "console-bff-adapters", "src", "main", "resources", "db", "migration")).use {
            it.toList()
        }

    @Test
    fun `INV-AC-14239 a bundle differing in one rule gives one CHANGED change and MAPPING_DRY_RUN_AND_APPROVAL`() {
        val response = preview(BUNDLE, "mapping-pack")
        response.statusCode() shouldBe 200
        json.readTree(response.body()) shouldBe
            json.readTree(
                """{"bundleId":"$BUNDLE","domain":"mapping-pack",""" +
                    """"changes":[{"path":"entries[SALES-STD].rate","change":"CHANGED",""" +
                    """"current":"9","proposed":"8"}],""" +
                    """"approvalPath":"MAPPING_DRY_RUN_AND_APPROVAL"}""",
            )
    }

    @Test
    fun `INV-AC-14239 the stubs record only the export and the diff call, and the service holds no bundle table`() {
        val before = tables()
        preview(BUNDLE, "mapping-pack").statusCode() shouldBe 200
        rules.calls.toList() shouldBe
            listOf("GET /internal/v1/rules/mapping-packs/$BUNDLE/export", "POST /internal/v1/rules/mapping-pack-diffs")
        masterdata.calls shouldBe emptyList()
        // the part sent to the diff operation is the part read from the same bundle
        json.readTree(rules.diffBodies.single())["bundleId"].asString() shouldBe BUNDLE
        // the same call again: the same two calls, never an answer kept from the first
        preview(BUNDLE, "mapping-pack").statusCode() shouldBe 200
        rules.calls.size shouldBe 4
        tables() shouldBe before
        tables().filter { it.contains("bundle", true) || it.contains("promotion", true) } shouldBe emptyList()
        migrationFiles().forEach { file ->
            val text = Files.readString(file)
            text.contains("bundle", true) shouldBe false
            text.contains("promotion", true) shouldBe false
        }
        migrationFiles().isNotEmpty() shouldBe true
        // a bundle the owner does not hold is relayed as a failure, never an empty diff
        preview(OTHER_BUNDLE, "mapping-pack").statusCode() shouldBe 503
    }

    @Test
    fun `INV-AC-14239 a caller without mapping-pack author is refused 403 SRT-004 and no stub is called`() {
        val response = preview(BUNDLE, "mapping-pack", noGrantCookie, BEARER_NO_GRANT)
        response.statusCode() shouldBe 403
        response.body() shouldContain "SRT-004"
        rules.calls shouldBe emptyList()
        masterdata.calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-14239 the identity-triple domain gives IDENTITY_TRIPLE_DUAL_CONTROL from masterdata`() {
        val response = preview(BUNDLE, "identity-triple")
        response.statusCode() shouldBe 200
        val body = json.readTree(response.body())
        body["domain"].asString() shouldBe "identity-triple"
        body["approvalPath"].asString() shouldBe "IDENTITY_TRIPLE_DUAL_CONTROL"
        body["changes"].size() shouldBe 1
        masterdata.calls.toList() shouldBe
            listOf(
                "GET /internal/v1/masterdata/identity-triple-bundles/$BUNDLE",
                "POST /internal/v1/masterdata/identity-triple-diffs",
            )
        rules.calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-14239 a domain outside the two is refused and no stub is called`() {
        for (domain in listOf("alerts", "mapping-packs", "Mapping-Pack", "mapping-pack,identity-triple")) {
            val response = preview(BUNDLE, domain.replace(",", "%2C"))
            (response.statusCode() in listOf(400, 403)) shouldBe true
        }
        rules.calls shouldBe emptyList()
        masterdata.calls shouldBe emptyList()
    }
}

/** The packaged `application.yaml` form of the two owner URLs of previewConfigurationPromotion (no default). */
class PromotionOwnerUrlConfigTest {
    private val placeholder = Regex("""^\$\{[A-Z][A-Z0-9_]*}$""")

    private fun packaged(): PropertySource<*> =
        YamlPropertySourceLoader()
            .load("packaged", ClassPathResource("application.yaml"))
            .single()

    private fun raw(key: String): String? = packaged().getProperty(key)?.toString()

    /** An environment holding only the packaged file and the given variables; the host environment is not consulted. */
    private fun environment(vararg variables: Pair<String, String>): ConfigurableEnvironment {
        val env = StandardEnvironment()
        env.propertySources.toList().forEach { env.propertySources.remove(it.name) }
        env.propertySources.addFirst(packaged())
        env.propertySources.addFirst(
            MapPropertySource("variables", mapOf(*variables)),
        )
        return env
    }

    @Test
    fun `INV-AC-14239 the packaged owner URL keys are environment placeholders with no default`() {
        raw("console.rules-svc-url") shouldBe "\${CONSOLE_RULES_SVC_URL}"
        raw("console.masterdata-svc-url") shouldBe "\${CONSOLE_MASTERDATA_SVC_URL}"
        for (key in listOf("console.rules-svc-url", "console.masterdata-svc-url", "console.payload-svc-url")) {
            (placeholder.matches(raw(key).orEmpty())) shouldBe true
        }
    }

    @Test
    fun `INV-AC-14239 the owner URL properties equal the environment variables when set`() {
        val env =
            environment(
                "CONSOLE_RULES_SVC_URL" to "http://r.example:1",
                "CONSOLE_MASTERDATA_SVC_URL" to "http://m.example:2",
            )
        env.getRequiredProperty("console.rules-svc-url") shouldBe "http://r.example:1"
        env.getRequiredProperty("console.masterdata-svc-url") shouldBe "http://m.example:2"
    }

    @Test
    fun `INV-AC-14239 an unset owner URL variable fails as an unresolvable placeholder`() {
        val env = environment()
        for (key in listOf("console.rules-svc-url", "console.masterdata-svc-url")) {
            val failure = runCatching { env.getRequiredProperty(key) }.exceptionOrNull()
            (failure is IllegalArgumentException) shouldBe true
            failure!!.message!! shouldContain "Could not resolve placeholder"
        }
    }
}
