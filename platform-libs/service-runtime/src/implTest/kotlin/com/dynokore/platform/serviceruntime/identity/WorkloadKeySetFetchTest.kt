package com.dynokore.platform.serviceruntime.identity

import com.dynokore.platform.serviceruntime.diagnostics.SystemFlowRefusalMetrics
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * INV-AC-30104: the workload key set is fetched with only the configured certificate authority and the pod bearer
 * token. The certificates are made at run time with the JDK `keytool`; nothing is committed. Every refusal case
 * asserts the number of requests the server received.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkloadKeySetFetchTest {
    private val audience = "canonical-svc"
    private val secret = "pod-token-SECRET-9f3a"
    private lateinit var dir: Path
    private lateinit var authorityA: Authority
    private lateinit var authorityB: Authority
    private lateinit var leafA: Path
    private lateinit var leafAOtherHost: Path
    private lateinit var leafB: Path
    private val servers = mutableListOf<HttpServer>()
    private val savedProperties = mutableMapOf<String, String?>()

    private class Authority(
        val store: Path,
        val pem: Path,
    )

    /** One key-set server: counts its requests and records the Authorization header of each. */
    private inner class KeySetServer(
        keyStore: Path?,
        val keys: MutableList<RSAKey>,
        private val expected: () -> String? = { "Bearer $secret" },
    ) {
        val requests = CopyOnWriteArrayList<String?>()
        var redirectTo: String? = null
        val server: HttpServer =
            if (keyStore == null) {
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            } else {
                HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
                    it.httpsConfigurator = HttpsConfigurator(serverContext(keyStore))
                }
            }

        init {
            server.createContext("/jwks") { exchange -> answer(exchange) }
            server.start()
            servers += server
        }

        val port: Int get() = server.address.port
        val url: String get() = "${if (server is HttpsServer) "https" else "http"}://localhost:$port/jwks"

        private fun answer(exchange: HttpExchange) {
            val header = exchange.requestHeaders.getFirst("Authorization")
            requests += header
            val target = redirectTo
            val want = expected()
            if (target != null) {
                exchange.responseHeaders.add("Location", target)
                exchange.sendResponseHeaders(302, -1)
            } else if (want != null && header != want) {
                exchange.sendResponseHeaders(401, -1)
            } else {
                val body = JWKSet(keys.map { it.toPublicJWK() }).toString().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
    }

    @BeforeAll
    fun makeCertificates() {
        dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "keyset-fetch-")
        authorityA = authority("a")
        authorityB = authority("b")
        leafA = leaf("leaf-a", authorityA, "dns:localhost,ip:127.0.0.1")
        leafAOtherHost = leaf("leaf-a-other", authorityA, "dns:other.test")
        leafB = leaf("leaf-b", authorityB, "dns:localhost,ip:127.0.0.1")
    }

    @AfterEach
    fun stop() {
        servers.forEach { it.stop(0) }
        servers.clear()
        savedProperties.forEach { (k, v) -> if (v == null) System.clearProperty(k) else System.setProperty(k, v) }
        savedProperties.clear()
    }

    @AfterAll
    fun removeCertificates() {
        dir.toFile().deleteRecursively()
    }

    // ---- accepted and refused tokens --------------------------------------------------------------------------

    @Test
    fun `INV-AC-30104 a valid token signed with a key of the served key set is accepted with the bearer token`() {
        val key = rsa("k1")
        val server = KeySetServer(leafA, mutableListOf(key))
        val bundle = bundleOf(authorityA)
        val token = write("token", "  $secret \n")
        verifier(server.url, bundle, token) { verifier ->
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Verified("svc-caller")
        }
        server.requests shouldBe listOf("Bearer $secret")
    }

    @Test
    fun `INV-AC-30104 a token with another audience or a wrong signature is refused as on main`() {
        val key = rsa("k1")
        val server = KeySetServer(leafA, mutableListOf(key))
        verifier(server.url, bundleOf(authorityA), tokenFile()) { verifier ->
            verifier.verify(WorkloadToken(sign(key, "other-svc"))) shouldBe WorkloadVerification.Refused("invalid")
            verifier.verify(WorkloadToken(sign(rsa("k1"), audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
    }

    // ---- read on each fetch -----------------------------------------------------------------------------------

    @Test
    fun `INV-AC-30104 a rewritten token file is sent on the next fetch`() {
        val first = rsa("k1")
        val second = rsa("k2")
        val keys = mutableListOf(first)
        val token = write("token", "first-token")
        val server = KeySetServer(leafA, keys) { Files.readString(token).trim().let { "Bearer $it" } }
        verifier(server.url, bundleOf(authorityA), token) { verifier ->
            verifier.verify(WorkloadToken(sign(first, audience))) shouldBe WorkloadVerification.Verified("svc-caller")
            Files.writeString(token, "second-token\n")
            keys += second
            // an unknown key id makes the decoder fetch the key set again
            verifier.verify(WorkloadToken(sign(second, audience))) shouldBe WorkloadVerification.Verified("svc-caller")
        }
        server.requests shouldBe listOf("Bearer first-token", "Bearer second-token")
    }

    @Test
    fun `INV-AC-30104 a replaced bundle file takes effect on the next fetch`() {
        val first = rsa("k1")
        val second = rsa("k2")
        val keys = mutableListOf(first)
        val bundle = bundleOf(authorityA)
        val server = KeySetServer(leafA, keys)
        verifier(server.url, bundle, tokenFile()) { verifier ->
            verifier.verify(WorkloadToken(sign(first, audience))) shouldBe WorkloadVerification.Verified("svc-caller")
            Files.writeString(bundle, Files.readString(authorityB.pem))
            keys += second
            verifier.verify(WorkloadToken(sign(second, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 1
    }

    // ---- trust and host name ----------------------------------------------------------------------------------

    @Test
    fun `INV-AC-30104 a server whose certificate chains to another authority is refused and receives no request`() {
        val key = rsa("k1")
        val server = KeySetServer(leafB, mutableListOf(key))
        verifier(server.url, bundleOf(authorityA), tokenFile()) { verifier ->
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 0
    }

    @Test
    fun `INV-AC-30104 a server of an authority of the Java default trust store is refused and receives no request`() {
        // authority B is made the default trust store of this JVM for the case; the bundle holds authority A only
        for ((k, v) in mapOf(
            "javax.net.ssl.trustStore" to authorityB.store.toString(),
            "javax.net.ssl.trustStorePassword" to PASSWORD,
            "javax.net.ssl.trustStoreType" to "PKCS12",
        )) {
            savedProperties[k] = System.getProperty(k)
            System.setProperty(k, v)
        }
        val defaults =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        val accepted = (defaults.trustManagers.single() as X509TrustManager).acceptedIssuers
        (accepted.any { it.subjectX500Principal.name.contains("CN=ca-b") }) shouldBe true
        val key = rsa("k1")
        val server = KeySetServer(leafB, mutableListOf(key))
        verifier(server.url, bundleOf(authorityA), tokenFile()) { verifier ->
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 0
    }

    @Test
    fun `INV-AC-30104 a certificate for another host name is refused and the server receives no request`() {
        val key = rsa("k1")
        val server = KeySetServer(leafAOtherHost, mutableListOf(key))
        verifier(server.url, bundleOf(authorityA), tokenFile()) { verifier ->
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 0
    }

    @Test
    fun `INV-AC-30104 a redirect answer is not followed and the redirect target receives no request`() {
        val key = rsa("k1")
        val target = KeySetServer(leafA, mutableListOf(key))
        val server = KeySetServer(leafA, mutableListOf(key))
        server.redirectTo = target.url
        verifier(server.url, bundleOf(authorityA), tokenFile()) { verifier ->
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 1
        target.requests.size shouldBe 0
    }

    // ---- unusable files at fetch time -------------------------------------------------------------------------

    @Test
    fun `INV-AC-30104 a missing or empty token file at fetch time sends no request and the token is refused`() {
        val key = rsa("k1")
        val server = KeySetServer(leafA, mutableListOf(key))
        val bundle = bundleOf(authorityA)
        val token = tokenFile()
        verifier(server.url, bundle, token) { verifier ->
            Files.writeString(token, " \n")
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
            Files.delete(token)
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 0
    }

    @Test
    fun `INV-AC-30104 an unusable bundle file at fetch time sends no request and the token is refused`() {
        val key = rsa("k1")
        val server = KeySetServer(leafA, mutableListOf(key))
        val bundle = bundleOf(authorityA)
        verifier(server.url, bundle, tokenFile()) { verifier ->
            Files.writeString(bundle, "")
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
            Files.writeString(bundle, "no certificate here")
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
            Files.delete(bundle)
            verifier.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
        }
        server.requests.size shouldBe 0
    }

    // ---- start-up checks --------------------------------------------------------------------------------------

    @Test
    fun `INV-AC-30104 the context does not start when exactly one of the two properties is set`() {
        val bundle = bundleOf(authorityA)
        val token = tokenFile()
        startFailure("jwks-ca-bundle-path" to bundle.toString()) shouldContain "jwks-bearer-token-path"
        startFailure("jwks-bearer-token-path" to token.toString()) shouldContain "jwks-ca-bundle-path"
    }

    @Test
    fun `INV-AC-30104 the context does not start when a set property is blank or names a file that is not readable`() {
        val bundle = bundleOf(authorityA)
        val token = tokenFile()
        startWith(" ", token.toString()) shouldContain "jwks-ca-bundle-path"
        startWith(bundle.toString(), " ") shouldContain "jwks-bearer-token-path"
        startWith(dir.resolve("absent").toString(), token.toString()) shouldContain
            "jwks-ca-bundle-path"
        startWith(bundle.toString(), dir.resolve("absent").toString()) shouldContain
            "jwks-bearer-token-path"
    }

    @Test
    fun `INV-AC-30104 the context does not start when the bundle holds no certificate, naming no file content`() {
        val bundle = write("junk.pem", "junk-content-$secret")
        val token = tokenFile()
        val message = startWith(bundle.toString(), token.toString())
        message shouldContain "jwks-ca-bundle-path"
        message shouldNotContain secret
    }

    @Test
    fun `INV-AC-30104 the context does not start when the key-set address is not https`() {
        val bundle = bundleOf(authorityA)
        val token = tokenFile()
        val message =
            startFailure(
                "jwks-ca-bundle-path" to bundle.toString(),
                "jwks-bearer-token-path" to token.toString(),
                "jwk-set-uri" to "http://localhost:1/jwks",
            )
        message shouldContain "jwk-set-uri"
        message shouldNotContain secret
    }

    // ---- neither property, defaults, other clients ------------------------------------------------------------

    @Test
    fun `INV-AC-30104 with neither property set the fetch sends no Authorization header`() {
        val key = rsa("k1")
        val server = KeySetServer(null, mutableListOf(key)) { null }
        runner("jwk-set-uri" to server.url).run { context ->
            context.startupFailure shouldBe null
            context
                .getBean(WorkloadTokenVerifier::class.java)
                .verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Verified("svc-caller")
        }
        server.requests shouldBe listOf<String?>(null)
    }

    @Test
    fun `INV-AC-30104 neither property has a default value`() {
        val properties = WorkloadIdentityProperties(audience = audience)
        properties.jwksCaBundlePath shouldBe null
        properties.jwksBearerTokenPath shouldBe null
    }

    @Test
    fun `INV-AC-30104 the bearer token is in no exception message of a refused fetch`() {
        val key = rsa("k1")
        val server = KeySetServer(leafB, mutableListOf(key))
        val bundle = bundleOf(authorityA)
        runner(
            "jwk-set-uri" to server.url,
            "jwks-ca-bundle-path" to bundle.toString(),
            "jwks-bearer-token-path" to tokenFile().toString(),
        ).run { context ->
            val decoder = context.getBean(WorkloadTokenVerifier::class.java)
            decoder.verify(WorkloadToken(sign(key, audience))) shouldBe WorkloadVerification.Refused("invalid")
            val rest = WorkloadKeySetFetch.restOperations(bundle.toString(), dir.resolve("token").toString())
            val failure = runCatching { rest.getForObject(server.url, String::class.java) }.exceptionOrNull()
            generateSequence(failure) { it.cause }.forEach { (it.message ?: "") shouldNotContain secret }
        }
    }

    // ---- support ----------------------------------------------------------------------------------------------

    private fun runner(vararg settings: Pair<String, String>): ApplicationContextRunner =
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdentityAutoConfiguration::class.java))
            .withBean(SystemFlowRefusalMetrics::class.java, { SystemFlowRefusalMetrics { _, _, _ -> } })
            .withPropertyValues(
                "service-runtime.workload-identity.audience=$audience",
                *settings.map { (k, v) -> "service-runtime.workload-identity.$k=$v" }.toTypedArray(),
            )

    private fun verifier(
        url: String,
        bundle: Path,
        token: Path,
        block: (WorkloadTokenVerifier) -> Unit,
    ) {
        runner(
            "jwk-set-uri" to url,
            "jwks-ca-bundle-path" to bundle.toString(),
            "jwks-bearer-token-path" to token.toString(),
        ).run { context ->
            context.startupFailure shouldBe null
            block(context.getBean(WorkloadTokenVerifier::class.java))
        }
    }

    private fun startWith(
        bundle: String,
        token: String,
    ): String = startFailure("jwks-ca-bundle-path" to bundle, "jwks-bearer-token-path" to token)

    private fun startFailure(vararg settings: Pair<String, String>): String {
        var message = ""
        runner(*settings).run { context ->
            val failure = context.startupFailure
            (failure != null) shouldBe true
            message = generateSequence(failure) { it.cause }.joinToString(" | ") { it.message ?: "" }
        }
        return message
    }

    private fun bundleOf(authority: Authority): Path = write("bundle.pem", Files.readString(authority.pem))

    private fun tokenFile(): Path = write("token", secret)

    private fun write(
        name: String,
        content: String,
    ): Path = Files.writeString(dir.resolve("${UUID.randomUUID()}-$name"), content)

    private fun rsa(kid: String): RSAKey {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return RSAKey
            .Builder(pair.public as RSAPublicKey)
            .privateKey(pair.private as RSAPrivateKey)
            .keyID(kid)
            .build()
    }

    private fun sign(
        key: RSAKey,
        aud: String,
    ): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .subject("svc-caller")
                .audience(aud)
                .expirationTime(Date(System.currentTimeMillis() + 3_600_000))
                .build()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(), claims)
            .apply { sign(RSASSASigner(key)) }
            .serialize()
    }

    private fun serverContext(keyStore: Path): SSLContext {
        val store =
            KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(keyStore).use { load(it, PASSWORD.toCharArray()) }
            }
        val managers =
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(store, PASSWORD.toCharArray())
            }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun authority(name: String): Authority {
        val store = dir.resolve("ca-$name.p12")
        keytool(
            "-genkeypair",
            "-alias",
            "ca",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-dname",
            "CN=ca-$name",
            "-ext",
            "bc:c",
            "-validity",
            "2",
            "-keystore",
            "$store",
            "-storetype",
            "PKCS12",
            "-storepass",
            PASSWORD,
        )
        val pem = dir.resolve("ca-$name.pem")
        keytool("-exportcert", "-rfc", "-alias", "ca", "-keystore", "$store", "-storepass", PASSWORD, "-file", "$pem")
        return Authority(store, pem)
    }

    /** A PKCS12 key store of a leaf certificate signed by [authority], valid for [san]. */
    private fun leaf(
        name: String,
        authority: Authority,
        san: String,
    ): Path {
        val store = dir.resolve("$name.p12")
        val csr = dir.resolve("$name.csr")
        val signed = dir.resolve("$name.pem")
        val host = san.substringAfter("dns:").substringBefore(',')
        keytool(
            "-genkeypair",
            "-alias",
            "leaf",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-dname",
            "CN=$host",
            "-validity",
            "2",
            "-keystore",
            "$store",
            "-storetype",
            "PKCS12",
            "-storepass",
            PASSWORD,
        )
        keytool("-certreq", "-alias", "leaf", "-keystore", "$store", "-storepass", PASSWORD, "-file", "$csr")
        keytool(
            "-gencert",
            "-alias",
            "ca",
            "-keystore",
            "${authority.store}",
            "-storepass",
            PASSWORD,
            "-infile",
            "$csr",
            "-outfile",
            "$signed",
            "-rfc",
            "-ext",
            "san=$san",
            "-validity",
            "2",
        )
        keytool(
            "-importcert",
            "-noprompt",
            "-alias",
            "ca",
            "-file",
            "${authority.pem}",
            "-keystore",
            "$store",
            "-storepass",
            PASSWORD,
        )
        keytool(
            "-importcert",
            "-noprompt",
            "-alias",
            "leaf",
            "-file",
            "$signed",
            "-keystore",
            "$store",
            "-storepass",
            PASSWORD,
        )
        return store
    }

    private fun keytool(vararg args: String) {
        val exe = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(listOf(exe) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        check(finished && process.exitValue() == 0) { "keytool ${args.first()} failed: $output" }
    }

    private companion object {
        const val PASSWORD = "changeit"
    }
}
