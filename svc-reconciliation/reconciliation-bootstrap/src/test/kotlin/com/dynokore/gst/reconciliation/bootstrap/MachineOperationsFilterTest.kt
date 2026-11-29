package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.gst.reconciliation.adapters.ReconciliationDb
import com.dynokore.gst.reconciliation.syncedge.TestWorkloadVerifier
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKey
import com.dynokore.platform.serviceruntime.replica.OperatorSessionKeysChanged
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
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
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID

/**
 * INV-AC-29694 (INV-T-29697): `uploadGstReturn`, `getReconciliation` and `listIntraTenantPairs` are served to a
 * verified machine access token of the operation's scope only (RFC 9068; RFC 8725 section 3.11; deny by default).
 * The enforcement is `service-runtime`'s `MachineTokenFilter`, over the list `gst.contract-server` generates.
 */
class MachineOperationsFilterTest {
    private val loader = javaClass.classLoader
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()

    private data class Served(
        val method: String,
        val path: String,
        val scope: String,
        val body: String?,
    )

    private val served =
        listOf(
            Served("PUT", "$UPLOAD_PERIOD/gst-return", "filing-workflow", UPLOAD),
            Served("GET", "$READ_PERIOD/reconciliation", "reporting", null),
            Served("GET", "$READ_PERIOD/intra-tenant-pairs", "reporting", null),
        )

    @Test
    fun `INV-AC-29694 the generated machine principal list is exactly the three v1 operations`() {
        val lines =
            loader
                .getResources("META-INF/gst/machine-principal-operations.tsv")
                .toList()
                .flatMap { url -> url.readText().removeSuffix("\n").split('\n') }

        lines shouldBe
            listOf(
                "PUT\t$TEMPLATE/gst-return\tfiling-workflow\t-",
                "GET\t$TEMPLATE/intra-tenant-pairs\treporting\t-",
                "GET\t$TEMPLATE/reconciliation\treporting\t-",
            )
    }

    @Test
    fun `INV-AC-29694 no token is 401 SRT-003 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, database ->
            refused(context, database, served.map { it to null }, 401, "SRT-003")
        }
    }

    @Test
    fun `INV-AC-29694 an end-user Authorization header is 401 SRT-003 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, database ->
            refused(context, database, served.map { it to END_USER }, 401, "SRT-003")
        }
    }

    @Test
    fun `INV-AC-29694 a machine token of another scope is 403 SRT-004 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, database ->
            val calls =
                served.flatMap { operation ->
                    (SCOPES - operation.scope).map { operation to "Bearer ${token(it)}" }
                }
            refused(context, database, calls, 403, "SRT-004")
        }
    }

    @Test
    fun `INV-AC-29694 a machine token of the scope of the operation is admitted`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, _ ->
            val problems =
                served.mapNotNull { operation ->
                    val answer = send(context, operation, "Bearer ${token(operation.scope)}")
                    // 501 is the stub of an operation no task has built yet: its handler was reached
                    val reached =
                        answer.statusCode() !in NOT_ADMITTED &&
                            (answer.statusCode() < SERVER_ERROR || answer.statusCode() == NOT_IMPLEMENTED)
                    describe(operation, answer).takeUnless { reached }
                }
            problems.shouldBeEmpty()
        }
    }

    private val heads = served.filter { it.method == "GET" }.map { it.copy(method = "HEAD") }

    @Test
    fun `INV-AC-29831 a HEAD request with no token is 401 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, database ->
            refused(context, database, heads.map { it to null }, 401, null)
        }
    }

    @Test
    fun `INV-AC-29831 a HEAD request with an end-user Authorization header is 401 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, database ->
            refused(context, database, heads.map { it to END_USER }, 401, null)
        }
    }

    @Test
    fun `INV-AC-29831 a HEAD request with a machine token of another scope is 403 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, database ->
            val calls =
                heads.flatMap { operation ->
                    (SCOPES - operation.scope).map { operation to "Bearer ${token(it)}" }
                }
            refused(context, database, calls, 403, null)
        }
    }

    @Test
    fun `INV-AC-29831 a HEAD request with a machine token of the scope of the operation is admitted`(
        @TempDir dir: Path,
    ) {
        serve(dir, ISSUER) { context, _ ->
            val problems =
                heads.mapNotNull { operation ->
                    val answer = send(context, operation, "Bearer ${token(operation.scope)}")
                    val reached =
                        answer.statusCode() !in NOT_ADMITTED &&
                            (answer.statusCode() < SERVER_ERROR || answer.statusCode() == NOT_IMPLEMENTED)
                    describe(operation, answer).takeUnless { reached }
                }
            problems.shouldBeEmpty()
        }
    }

    @Test
    fun `INV-AC-29694 with no configured issuer a valid token is 401 SRT-003 and nothing is stored`(
        @TempDir dir: Path,
    ) {
        serve(dir, null) { context, database ->
            val calls = served.map { it to "Bearer ${token(it.scope)}" }
            refused(context, database, calls, 401, "SRT-003")
        }
    }

    private fun refused(
        context: ConfigurableApplicationContext,
        database: Connection,
        calls: List<Pair<Served, String?>>,
        status: Int,
        code: String?,
    ) {
        val before = stored(database)
        before.isNotEmpty() shouldBe true
        val problems =
            calls.mapNotNull { (operation, authorization) ->
                val answer = send(context, operation, authorization)
                val good = answer.statusCode() == status && (code == null || "\"$code\"" in answer.body())
                describe(operation, answer).takeUnless { good }
            }
        problems.shouldBeEmpty()
        stored(database) shouldBe before
    }

    private fun describe(
        operation: Served,
        answer: HttpResponse<String>,
    ) = "${operation.method} ${operation.path}: ${answer.statusCode()} ${answer.body().take(BODY_SHOWN)}"

    /**
     * The service over a real servlet with the test end-user resolver, a current replica that holds the
     * machine-access key, and the machine audience; [issuer] null leaves the issuer unset.
     */
    private fun serve(
        dir: Path,
        issuer: String?,
        block: (ConfigurableApplicationContext, Connection) -> Unit,
    ) {
        val properties =
            listOfNotNull(
                "service-runtime.event-loops.enabled=false",
                "service-runtime.workload-identity.callers[0].service=gateway",
                "service-runtime.workload-identity.callers[0].subject=sa-gateway",
                "service-runtime.machine-identity.audience=$AUDIENCE",
                issuer?.let { "service-runtime.machine-identity.issuer=$it" },
            ).toTypedArray()
        ReconciliationDb.superuser().use { database ->
            ReconciliationContext
                .startServlet(dir, listOf(TestWorkloadVerifier::class.java), properties, loader)
                .use { context ->
                    val replica = context.getBean(AuthorityReplica::class.java)
                    replica.onSnapshotComplete(0)
                    val now = Instant.now()
                    val key =
                        OperatorSessionKey(
                            KID,
                            "RS256",
                            Base64.getEncoder().encodeToString(keys.public.encoded),
                            now.minus(Duration.ofDays(1)),
                            now.plus(Duration.ofDays(1)),
                            "MACHINE_ACCESS",
                        )
                    replica.keySets.accept(OperatorSessionKeysChanged(listOf(key)))
                    block(context, database)
                }
        }
    }

    private fun token(scope: String): String {
        val now = Instant.now()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("client-1")
                .claim("client_id", "client-1")
                .claim("tenant_id", TENANT)
                .claim("scope", scope)
                .claim("principal_type", scope)
                .claim("principal_scope", "entity:$ENTITY")
                // a certification token is a valid token only in SANDBOX
                .claim("environment", "SANDBOX")
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now.minusSeconds(1)))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(10))))
                .build()
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID(KID)
                .type(JOSEObjectType("at+jwt"))
                .build()
        return SignedJWT(header, claims).also { it.sign(RSASSASigner(keys.private)) }.serialize()
    }

    /** A request that satisfies the contract, so an admitted one is not turned away for its own shape. */
    private fun send(
        context: ConfigurableApplicationContext,
        operation: Served,
        authorization: String?,
    ): HttpResponse<String> {
        val port = context.environment.getProperty("local.server.port")
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port${operation.path}"))
        // every call carries a verified workload identity (INV-REQ-1202), so only the machine-token check decides
        request.header("X-Workload-Token", WORKLOAD_TOKEN)
        authorization?.let { request.header("Authorization", it) }
        if (operation.body == null) {
            request.method(operation.method, HttpRequest.BodyPublishers.noBody())
        } else {
            request.header("Content-Type", "application/json")
            request.method(operation.method, HttpRequest.BodyPublishers.ofString(operation.body))
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** Row counts of every table of the schema (the events are rows of its outbox tables). */
    private fun stored(database: Connection): Map<String, Long> =
        database.createStatement().use { statement ->
            statement.executeQuery(COUNTS).use { rows ->
                buildMap { while (rows.next()) put(rows.getString(1), rows.getLong(2)) }
            }
        }

    private companion object {
        const val ENTITY = "E-29694"
        const val TEMPLATE = "/v1/entities/{entityRef}/periods/{periodRef}"

        // the reads use a period no upload records, so each answer is independent of the order of the calls
        const val UPLOAD_PERIOD = "/v1/entities/$ENTITY/periods/P-UPLOAD"
        const val READ_PERIOD = "/v1/entities/$ENTITY/periods/P-READ"
        const val TENANT = "0b8f5f0e-52a4-4d0a-9d4e-3f1f6a1c7e11"
        const val END_USER = "Bearer end-user"
        const val WORKLOAD_TOKEN = "token-gateway"
        const val ISSUER = "https://access.test/"
        const val AUDIENCE = "gst-public-api"
        const val KID = "machine-key-1"
        const val KEY_BITS = 2048
        const val BODY_SHOWN = 160
        const val SERVER_ERROR = 500
        const val NOT_IMPLEMENTED = 501
        val NOT_ADMITTED = setOf(401, 403, 404, 405)
        val SCOPES = setOf("ingest", "filing-workflow", "reporting", "monitoring", "certification")
        const val UPLOAD =
            """{"version":1,"formType":"F5","filedAt":"2026-04-28T09:00:00Z",""" +
                """"filingAcknowledgement":"IRAS-ACK-2026-0001","preparer":"Jane Tan",""" +
                """"boxes":[{"box":"1","description":"Total value of standard-rated supplies",""" +
                """"amount":"500000.00"},{"box":"6","description":"Output tax due","amount":"45000.00"}]}"""
        val COUNTS =
            "select table_name, (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from %I.%I', " +
                "table_schema, table_name), false, true, '')))[1]::text::bigint " +
                "from information_schema.tables where table_schema = '${ReconciliationDb.SCHEMA}' " +
                "and table_type = 'BASE TABLE'"
    }
}
