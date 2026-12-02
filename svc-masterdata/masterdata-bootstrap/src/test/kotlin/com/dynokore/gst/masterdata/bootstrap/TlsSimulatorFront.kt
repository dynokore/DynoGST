package com.dynokore.gst.masterdata.bootstrap

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.withLock

/**
 * A test-only key pair and self-signed certificate for `127.0.0.1` and `localhost`, generated while the tests run with
 * the JDK `keytool` (INV-T-30857). The key store lives in a temporary directory that is deleted at once; nothing is
 * committed. Hostname verification stays on: the certificate carries the loopback address as a subject alternative
 * name.
 */
internal class TestIdentity private constructor(
    val keyStore: KeyStore,
    val certificate: Certificate,
) {
    companion object {
        private const val PASSWORD = "changeit"
        private const val ALIAS = "front"
        private const val KEYTOOL_MINUTES = 2L

        private fun keytoolCommand(
            keytool: String,
            file: File,
        ) = listOf(
            keytool,
            "-genkeypair",
            "-alias",
            ALIAS,
            "-keyalg",
            "EC",
            "-groupname",
            "secp256r1",
            "-sigalg",
            "SHA256withECDSA",
            "-dname",
            "CN=127.0.0.1",
            "-ext",
            "san=ip:127.0.0.1,dns:localhost",
            "-validity",
            "1",
            "-storetype",
            "PKCS12",
            "-keystore",
            file.path,
            "-storepass",
            PASSWORD,
        )

        fun generate(): TestIdentity {
            val dir = Files.createTempDirectory("tls-front").toFile()
            try {
                val file = File(dir, "front.p12")
                val keytool = File(File(System.getProperty("java.home"), "bin"), "keytool").path
                val process = ProcessBuilder(keytoolCommand(keytool, file)).redirectErrorStream(true).start()
                val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
                check(process.waitFor(KEYTOOL_MINUTES, TimeUnit.MINUTES) && process.exitValue() == 0) {
                    "keytool failed: $output"
                }
                val store = KeyStore.getInstance("PKCS12")
                file.inputStream().use { store.load(it, PASSWORD.toCharArray()) }
                return TestIdentity(store, store.getCertificate(ALIAS))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    fun serverContext(): SSLContext {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(keyStore, PASSWORD.toCharArray())
        return SSLContext.getInstance("TLS").also { it.init(keys.keyManagers, null, null) }
    }
}

/**
 * The test-only TLS front of INV-AC-30854: an HTTPS server on the loopback address that forwards each request, with its
 * method, path and Authorization header, to the certification-kit simulator at [upstream] and returns the simulator's
 * status. Two paths are answered here: [REDIRECT_PATH] with a 302 whose Location names [SECOND_PATH] of this front, and
 * [SECOND_PATH], whose requests are recorded in [secondPathRequests] and answered 200.
 */
internal class TlsSimulatorFront(
    private val upstream: String,
    identity: TestIdentity,
) : AutoCloseable {
    /** The Authorization header values of every request forwarded to the simulator, in arrival order. */
    val forwarded = CopyOnWriteArrayList<List<String>>()

    /** The requests that reached [SECOND_PATH], as `METHOD path`. */
    val secondPathRequests = CopyOnWriteArrayList<String>()

    private val client = HttpClient.newHttpClient()
    private val server: HttpsServer =
        HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also { server ->
            server.httpsConfigurator = HttpsConfigurator(identity.serverContext())
            server.createContext("/") { exchange -> exchange.use { handle(it) } }
            server.start()
        }

    val baseUrl: String get() = "https://127.0.0.1:${server.address.port}"

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        when (path) {
            REDIRECT_PATH -> {
                exchange.responseHeaders.add("Location", baseUrl + SECOND_PATH)
                exchange.sendResponseHeaders(FOUND, -1)
            }

            SECOND_PATH -> {
                secondPathRequests += "${exchange.requestMethod} $path"
                exchange.sendResponseHeaders(OK, -1)
            }

            else -> {
                val authorization = exchange.requestHeaders["Authorization"].orEmpty().toList()
                forwarded += authorization
                val request =
                    HttpRequest
                        .newBuilder(URI.create(upstream + exchange.requestURI.rawPath + query(exchange)))
                        .method(exchange.requestMethod, HttpRequest.BodyPublishers.noBody())
                authorization.forEach { request.header("Authorization", it) }
                val status = client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
                exchange.sendResponseHeaders(status, -1)
            }
        }
    }

    private fun query(exchange: HttpExchange): String =
        exchange.requestURI.rawQuery
            ?.let { "?$it" }
            .orEmpty()

    override fun close() = server.stop(0)

    companion object {
        /** The fixed path the front itself answers with 302; its Location names [SECOND_PATH] of the same front. */
        const val REDIRECT_PATH = "/redirect-to-second"
        const val SECOND_PATH = "/second"
        private const val OK = 200
        private const val FOUND = 302
    }
}

/**
 * The two identities of a JVM: [trusted] is in the default trust of the tests that use [runRegistryOverTls], [untrusted]
 * is in no trust store. Generated once.
 */
internal object TestTls {
    val trusted: TestIdentity by lazy { TestIdentity.generate() }
    val untrusted: TestIdentity by lazy { TestIdentity.generate() }

    private val lock = ReentrantLock()

    /** The register simulator's address as the front forwards to it (the simulator is a container, plain HTTP). */
    private val upstream: String get() = Simulators.register.baseUrl

    /**
     * Runs [block] with a trusted front and an untrusted front on the loopback address. The default TLS context is
     * replaced by one that trusts only the trusted front's certificate (the tester builds its client from the default
     * context when the application context is created), and is restored in `finally`; the lock keeps two uses apart.
     * Certificate and host name verification stay on.
     */
    fun <T> withFronts(block: (trusted: TlsSimulatorFront, untrusted: TlsSimulatorFront) -> T): T =
        lock.withLock {
            val previous = SSLContext.getDefault()
            val trustStore = KeyStore.getInstance("PKCS12").also { it.load(null, null) }
            trustStore.setCertificateEntry("trusted-front", trusted.certificate)
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(trustStore)
            val context = SSLContext.getInstance("TLS").also { it.init(null, factory.trustManagers, null) }
            TlsSimulatorFront(upstream, trusted).use { front ->
                TlsSimulatorFront(upstream, untrusted).use { other ->
                    SSLContext.setDefault(context)
                    try {
                        block(front, other)
                    } finally {
                        SSLContext.setDefault(previous)
                    }
                }
            }
        }
}

/** [runRegistry] under [TestTls.withFronts]: the context is created while the default TLS context trusts the front. */
internal fun runRegistryOverTls(
    customize: (WebApplicationContextRunner) -> WebApplicationContextRunner = { it },
    block: (RegistryEnv, TlsSimulatorFront) -> Unit,
) = TestTls.withFronts { front, _ -> runRegistry(customize = customize) { env -> block(env, front) } }
