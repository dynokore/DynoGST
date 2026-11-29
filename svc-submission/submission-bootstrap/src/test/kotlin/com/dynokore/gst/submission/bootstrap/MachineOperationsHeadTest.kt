package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SubmissionDb
import com.dynokore.gst.submission.syncedge.BreakGlassDoubles
import com.dynokore.gst.submission.syncedge.BreakGlassTestBeans
import com.dynokore.gst.submission.syncedge.ContractDocument
import com.dynokore.gst.submission.syncedge.Operation
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKey
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKeysChanged
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ConfigurableApplicationContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.Base64
import java.util.Date

/**
 * INV-AC-29834 (INV-REQ-1202; owner answer INV-Q-17156 A; RFC 9110 section 9.3.2): a HEAD request on a GET line of
 * `META-INF/gst/machine-principal-operations.tsv` is decided by the machine-token check as the GET request is. Over a
 * real servlet with the machine issuer and audience set, a MACHINE_ACCESS key in the replica and a workload identity
 * on every call. A HEAD answer has no body, so only the status is read.
 */
class MachineOperationsHeadTest {
    private val loader = javaClass.classLoader

    private data class Line(
        val operation: Operation,
        val scope: String,
    )

    private val operations = ContractDocument.operations(ContractDocument.text(loader)).associateBy { it.label }

    private val services =
        operations.values
            .flatMap { it.callerFields }
            .filter { it != "any" && !it.startsWith("any-except:") }
            .distinct()
            .sorted()

    /** The GET lines of the resource, read from the build output. */
    private val lines: List<Line> =
        loader
            .getResources("META-INF/gst/machine-principal-operations.tsv")
            .toList()
            .also { check(it.size == 1) { "the machine list must be on the classpath exactly once, found ${it.size}" } }
            .single()
            .readText()
            .removeSuffix("\n")
            .split('\n')
            .map { it.split('\t') }
            .filter { it[0] == "GET" }
            .map { Line(checkNotNull(operations["${it[0]} ${it[1]}"]) { "no operation ${it[0]} ${it[1]}" }, it[2]) }

    private val machinePair: KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()

    private fun machineToken(
        scope: String,
        principalScope: String,
    ): String {
        val issuedAt = BreakGlassTestBeans.BEFORE_E.minusSeconds(60)
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("client-1")
                .claim("client_id", "client-1")
                .claim("tenant_id", BreakGlassTestBeans.TENANT_T)
                .claim("scope", scope)
                .claim("principal_type", scope)
                .claim("principal_scope", principalScope)
                .jwtID("jti-1")
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(issuedAt.plus(Duration.ofMinutes(10))))
                .build()
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID("mk")
                .type(JOSEObjectType("at+jwt"))
                .build()
        return SignedJWT(header, claims).also { it.sign(RSASSASigner(machinePair.private)) }.serialize()
    }

    private fun coverage(operation: Operation): String =
        operation.pathValues["entityRef"]?.let { "entity:$it" } ?: "installation"

    private fun serve(
        dir: Path,
        block: (ConfigurableApplicationContext) -> Unit,
    ) {
        val properties =
            services
                .flatMapIndexed { index, service ->
                    listOf(
                        "service-runtime.workload-identity.callers[$index].service=$service",
                        "service-runtime.workload-identity.callers[$index].subject=sa-$service",
                    )
                }.toTypedArray() +
                arrayOf(
                    "service-runtime.event-loops.enabled=false",
                    "service-runtime.machine-identity.issuer=$ISSUER",
                    "service-runtime.machine-identity.audience=$AUDIENCE",
                )
        BreakGlassDoubles.reset(BreakGlassTestBeans.BEFORE_E)
        SubmissionContext
            .startServlet(dir, listOf(BreakGlassTestBeans::class.java), properties, loader)
            .use {
                val key =
                    OperatorSessionKey(
                        "mk",
                        "RS256",
                        Base64.getEncoder().encodeToString(machinePair.public.encoded),
                        BreakGlassTestBeans.E.minus(Duration.ofDays(1)),
                        BreakGlassTestBeans.E.plus(Duration.ofDays(1)),
                        "MACHINE_ACCESS",
                    )
                it.getBean(AuthorityReplica::class.java).keySets.accept(OperatorSessionKeysChanged(listOf(key)))
                block(it)
            }
    }

    private fun send(
        context: ConfigurableApplicationContext,
        operation: Operation,
        method: String,
        token: String?,
    ): Int {
        val port = context.environment.getProperty("local.server.port")
        val path =
            operation.template.replace(Regex("\\{([^}]+)}")) {
                operation.pathValues.getOrDefault(it.groupValues[1], "a")
            }
        val query =
            operation.query
                .takeIf { it.isNotEmpty() }
                ?.let { "?$it" }
                .orEmpty()
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path$query"))
        val caller =
            operation.callerFields.firstOrNull { it != "any" && !it.startsWith("any-except:") } ?: services.first()
        val headers =
            operation.headers + mapOf("X-Workload-Token" to "token-$caller") +
                token?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
        headers.forEach { (name, value) -> request.header(name, value) }
        request.method(method, HttpRequest.BodyPublishers.noBody())
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    private fun counts(): Map<String, Long> =
        SubmissionDb.superuser().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(COUNTS).use { rows ->
                    buildMap { while (rows.next()) put(rows.getString(1), rows.getLong(2)) }
                }
            }
        }

    @Test
    fun `INV-AC-29834 the machine list holds the ten GET paths`() {
        lines.map { it.operation.template } shouldContainAll EXPECTED_PATHS
    }

    @Test
    fun `INV-AC-29834 HEAD without a token or with an end-user token is 401 and another scope is 403`(
        @TempDir dir: Path,
    ) {
        val scopes = MACHINE_SCOPES
        lines.map { it.scope }.toSet() shouldContainAll setOf("reporting", "filing-workflow")
        serve(dir) { context ->
            val before = counts()
            val failures = mutableListOf<String>()
            lines.forEach { line ->
                val label = line.operation.label
                val reached = com.dynokore.gst.submission.syncedge.Doubles.reached.size

                fun expect(
                    what: String,
                    token: String?,
                    expected: Int,
                ) {
                    val status = send(context, line.operation, "HEAD", token)
                    if (status != expected) failures += "$label HEAD $what: $status, expected $expected"
                }
                expect("without a token", null, UNAUTHORIZED)
                expect("with an end-user token", BreakGlassTestBeans.P1_TOKEN, UNAUTHORIZED)
                (scopes - line.scope).forEach { other ->
                    expect("with a $other token", machineToken(other, coverage(line.operation)), FORBIDDEN)
                }
                if (com.dynokore.gst.submission.syncedge.Doubles.reached.size != reached) {
                    failures += "$label HEAD reached a handler on a refused call"
                }
            }
            failures shouldBe emptyList()
            counts() shouldBe before
        }
    }

    @Test
    fun `INV-AC-29834 HEAD with a token of the scope of the line gets the status of GET`(
        @TempDir dir: Path,
    ) {
        serve(dir) { context ->
            val statuses =
                lines.map { line ->
                    val token = machineToken(line.scope, coverage(line.operation))
                    val get = send(context, line.operation, "GET", token)
                    val head = send(context, line.operation, "HEAD", token)
                    line.operation.label to (head to get)
                }
            statuses.filter { (_, pair) -> pair.first != pair.second } shouldBe emptyList()
            statuses.any { (_, pair) -> pair.first !in setOf(UNAUTHORIZED, FORBIDDEN) } shouldBe true
            statuses.size shouldNotBe 0
        }
    }

    private companion object {
        const val FORBIDDEN = 403
        const val UNAUTHORIZED = 401
        const val KEY_BITS = 2048

        /** The five scopes `MachineTokenFilter` accepts (service-runtime 14.2.1); one per principal type, API-23. */
        val MACHINE_SCOPES = setOf("ingest", "filing-workflow", "reporting", "monitoring", "certification")
        const val ISSUER = "https://access.test/"
        const val AUDIENCE = "gst-public-api"
        val EXPECTED_PATHS =
            listOf(
                "/v1/compliance-metrics",
                "/v1/exception-ageing",
                "/v1/transactions/{docUuid}",
                "/v1/entities/{entityRef}/pack-activations",
                "/v1/entities/{entityRef}/periods/{periodRef}/readiness",
                "/v1/entities/{entityRef}/periods/{periodRef}/readiness/checks",
                "/v1/entities/{entityRef}/periods/{periodRef}/submissions",
                "/v1/entities/{entityRef}/periods/{periodRef}/submissions/summary",
                "/v1/entities/{entityRef}/periods/{periodRef}/submissions/reconciliation",
                "/v1/entities/{entityRef}/periods/{periodRef}/submissions/export",
            )
        const val COUNTS =
            "select table_name, (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from %I.%I', " +
                "table_schema, table_name), false, true, '')))[1]::text::bigint " +
                "from information_schema.tables where table_schema = 'submission' and table_type = 'BASE TABLE'"
    }
}
