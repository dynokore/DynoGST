package com.dynokore.platform.serviceruntime.identity

import com.dynokore.platform.serviceruntime.ServiceRuntimeConfiguration
import com.dynokore.platform.serviceruntime.composition.L1CompositionAutoConfiguration
import com.dynokore.platform.serviceruntime.datasource.withBindingKey
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.web.client.RestClient
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * INV-AC-30019: each destination gets only the workload token configured for its origin, and nothing goes to any other
 * address. The stubs are the JDK's own HTTP server on the wildcard address, so that a look-alike address of the
 * loopback network (127.0.0.10 for a mapped 127.0.0.1) really reaches the mapped server if the request is sent.
 */
@Timeout(60)
class CalleeWorkloadTokenTest {
    @TempDir
    lateinit var mount: Path

    private lateinit var first: Stub
    private lateinit var second: Stub
    private lateinit var unmapped: Stub

    /** One received request: its path and every value of the workload token header. */
    private data class Received(
        val path: String,
        val tokens: List<String>,
    )

    private class Stub {
        val received = CopyOnWriteArrayList<Received>()

        @Volatile
        var redirect: Pair<Int, String>? = null

        private val server =
            HttpServer.create(InetSocketAddress(0), 0).apply {
                createContext("/") { exchange ->
                    received +=
                        Received(
                            exchange.requestURI.path,
                            exchange.requestHeaders[WorkloadToken.HEADER_NAME].orEmpty().toList(),
                        )
                    val answer = redirect
                    if (answer != null) exchange.responseHeaders.add("Location", answer.second)
                    exchange.sendResponseHeaders(answer?.first ?: 200, -1)
                    exchange.close()
                }
                start()
            }

        val port: Int get() = server.address.port

        fun stop() = server.stop(0)
    }

    @BeforeEach
    fun startStubs() {
        first = Stub()
        second = Stub()
        unmapped = Stub()
        Files.writeString(mount.resolve("first"), "token-for-first")
        Files.writeString(mount.resolve("second"), "token-for-second")
    }

    @AfterEach
    fun stopStubs() = listOf(first, second, unmapped).forEach { it.stop() }

    private val runner =
        ApplicationContextRunner()
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withBindingKey()
            .withConfiguration(
                AutoConfigurations.of(
                    ServiceRuntimeConfiguration::class.java,
                    L1CompositionAutoConfiguration::class.java,
                ),
            ).withPropertyValues("service-runtime.workload-identity.audience=canonical-svc")

    private fun entries(vararg entries: Pair<String, String>): ApplicationContextRunner =
        runner.withPropertyValues(
            *entries
                .flatMapIndexed { index, (baseUrl, tokenPath) ->
                    listOf(
                        "$PREFIX.callee-tokens[$index].base-url=$baseUrl",
                        "$PREFIX.callee-tokens[$index].token-path=$tokenPath",
                    )
                }.toTypedArray(),
        )

    private fun file(name: String): String = mount.resolve(name).toString()

    private fun mapped(): ApplicationContextRunner =
        entries(
            "http://127.0.0.1:${first.port}" to file("first"),
            "HTTP://LocalHost:${second.port}/base/path" to file("second"),
        )

    private fun ApplicationContextRunner.withClient(block: (RestClient) -> Unit) {
        run { context ->
            context.startupFailure shouldBe null
            block(context.getBean("internalRestClientBuilder", RestClient.Builder::class.java).build())
        }
    }

    private fun RestClient.send(url: String) {
        get().uri(URI(url)).retrieve().toBodilessEntity()
    }

    private fun RestClient.refused(url: String): WorkloadTokenUnavailable =
        withClue(url) { shouldThrow<WorkloadTokenUnavailable> { send(url) } }

    private fun assertNothingReceived() {
        first.received.shouldBeEmpty()
        second.received.shouldBeEmpty()
        unmapped.received.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30019 each server receives exactly the content of the file mapped to its origin`() {
        mapped().withClient { client ->
            client.send("http://127.0.0.1:${first.port}/a")
            client.send("http://localhost:${second.port}/b")

            first.received.shouldContainExactly(Received("/a", listOf("token-for-first")))
            second.received.shouldContainExactly(Received("/b", listOf("token-for-second")))
        }
    }

    @Test
    fun `INV-AC-30019 a rewritten file is sent on the next request`() {
        mapped().withClient { client ->
            client.send("http://127.0.0.1:${first.port}/a")
            Files.writeString(mount.resolve("first"), "rotated-token")
            client.send("http://127.0.0.1:${first.port}/a")

            first.received.map { it.tokens } shouldBe listOf(listOf("token-for-first"), listOf("rotated-token"))
        }
    }

    @Test
    fun `INV-AC-30019 a token header set by the caller is replaced by the mapped token`() {
        mapped().withClient { client ->
            client
                .get()
                .uri(URI("http://127.0.0.1:${first.port}/a"))
                .header(WorkloadToken.HEADER_NAME, "set-by-the-caller")
                .retrieve()
                .toBodilessEntity()

            first.received.single().tokens shouldBe listOf("token-for-first")
        }
    }

    @Test
    fun `INV-AC-30019 a path or query in the request or a path in base-url does not change the choice`() {
        mapped().withClient { client ->
            client.send("http://127.0.0.1:${first.port}/base/path?to=http://localhost:${second.port}")
            client.send("http://localhost:${second.port}/elsewhere?q=1")
            client.send("http://localhost:${second.port}")

            first.received.map { it.tokens } shouldBe listOf(listOf("token-for-first"))
            second.received.map { it.tokens } shouldBe List(2) { listOf("token-for-second") }
        }
    }

    @Test
    fun `INV-AC-30019 scheme and host of the request compare without case`() {
        mapped().withClient { client ->
            client.send("HTTP://LOCALHOST:${second.port}/a")

            second.received.single().tokens shouldBe listOf("token-for-second")
        }
    }

    @Test
    fun `INV-AC-30019 an absent port equals the default port of the scheme in either direction`() {
        val source =
            ProjectedServiceAccountTokenSource(
                listOf(
                    CalleeToken("http://plain", file("first")),
                    CalleeToken("https://secure:443/x", file("second")),
                ),
            )

        source.current(URI("http://plain:80/a")).value shouldBe "token-for-first"
        source.current(URI("HTTP://PLAIN/a")).value shouldBe "token-for-first"
        source.current(URI("https://secure/a")).value shouldBe "token-for-second"
        listOf("http://plain:443", "https://plain", "https://secure:80", "http://secure").forEach {
            withClue(it) { shouldThrow<WorkloadTokenUnavailable> { source.current(URI(it)) } }
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped other port is refused and nothing is sent`() {
        mapped().withClient { client ->
            client.refused("http://127.0.0.1:${unmapped.port}/a")
            client.refused("http://localhost:${unmapped.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped other host on a mapped port is refused and nothing is sent`() {
        mapped().withClient { client ->
            // Both reach the stubs if sent: the mapped names are 127.0.0.1 for the first and localhost for the second.
            client.refused("http://localhost:${first.port}/a")
            client.refused("http://127.0.0.1:${second.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped look-alike host with a mapped host as prefix is refused`() {
        mapped().withClient { client ->
            // 127.0.0.10 has the mapped 127.0.0.1 as a prefix and is a loopback address: it reaches the stub if sent.
            client.refused("http://127.0.0.10:${first.port}/a")
            client.refused("http://localhost.:${second.port}/a")
            client.refused("http://localhost.attacker.invalid:${second.port}/a")
            client.refused("http://127.0.0.1.attacker.invalid:${first.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped look-alike host with a mapped host as suffix is refused`() {
        mapped().withClient { client ->
            client.refused("http://attackerlocalhost:${second.port}/a")
            client.refused("http://attacker.localhost:${second.port}/a")
            client.refused("http://x-localhost:${second.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped scheme, https where the entry is http, is refused`() {
        mapped().withClient { client ->
            client.refused("https://127.0.0.1:${first.port}/a")
            client.refused("https://localhost:${second.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped destination behind a mapped origin in user information is refused`() {
        mapped().withClient { client ->
            client.refused("http://127.0.0.1:${first.port}@127.0.0.1:${unmapped.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unmapped refusal names no token, path or query of the request`() {
        mapped().withClient { client ->
            val message =
                client
                    .refused("http://someone:hunter2@127.0.0.1:${unmapped.port}/private-path?private-query=1")
                    .message
                    .shouldNotBeNull()

            listOf("token-for", "private-path", "private-query", "hunter2").forEach { message shouldNotContain it }
        }
    }

    @Test
    fun `INV-AC-30019 with an empty list the context starts and every destination is unmapped`() {
        runner.withClient { client ->
            client.refused("http://127.0.0.1:${first.port}/a")
            client.refused("http://localhost:${second.port}/a")
            client.refused("https://kubernetes.default.svc/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 a missing mapped file fails the call and sends no other token`() {
        Files.delete(mount.resolve("first"))

        mapped().withClient { client ->
            client.refused("http://127.0.0.1:${first.port}/a")
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 an unreadable mapped file fails the call and sends nothing`() {
        // Not UTF-8, so the read itself fails whatever user runs the test; then a directory and a blank file.
        val spoilers: List<() -> Unit> =
            listOf(
                { Files.write(mount.resolve("first"), byteArrayOf(0xC3.toByte(), 0x28)) },
                {
                    Files.delete(mount.resolve("first"))
                    Files.createDirectory(mount.resolve("first"))
                },
                {
                    Files.delete(mount.resolve("first"))
                    Files.writeString(mount.resolve("first"), " \n")
                },
            )

        mapped().withClient { client ->
            spoilers.forEach { spoil ->
                spoil()
                client.refused("http://127.0.0.1:${first.port}/a")
            }
            assertNothingReceived()
        }
    }

    @Test
    fun `INV-AC-30019 a redirect answer is not followed, so the token reaches no second address`() {
        mapped().withClient { client ->
            val statuses = listOf(301, 302, 303, 307, 308)
            statuses.forEach { status ->
                listOf(unmapped, second).forEach { target ->
                    first.redirect = status to "http://127.0.0.1:${target.port}/elsewhere"
                    client.send("http://127.0.0.1:${first.port}/a")
                }
            }

            first.received.size shouldBe statuses.size * 2
            second.received.shouldBeEmpty()
            unmapped.received.shouldBeEmpty()
        }
    }

    private fun assertStartFails(
        vararg listed: Pair<String, String>,
        expected: String,
    ) {
        entries(*listed).run { context ->
            withClue(listed.toList()) {
                val messages =
                    generateSequence(context.startupFailure.shouldNotBeNull()) { it.cause }
                        .joinToString("\n") { it.message.orEmpty() }
                messages shouldContain expected
                messages shouldNotContain "hunter2"
            }
        }
    }

    @Test
    fun `INV-AC-30019 the start fails for a base-url that is not a bare absolute http or https URI with a host`() {
        listOf(
            "",
            "callee",
            "/relative",
            "//callee",
            "callee:8080",
            "http:callee",
            "ftp://callee",
            "httpx://callee",
            "http://",
            "http:///path",
            "http://under_score",
            "http://bad host",
            "http://someone@callee",
            "http://someone:hunter2@callee",
            "http://@callee",
            "http://callee?a=1",
            "http://callee?",
            "http://callee#part",
            "http://callee#",
        ).forEach {
            assertStartFails(it to file("first"), expected = "callee-tokens[0]: base-url must be")
        }
    }

    @Test
    fun `INV-AC-30019 the start fails for a blank token-path`() {
        listOf("", "   ").forEach {
            assertStartFails("http://callee" to it, expected = "callee-tokens[0]: token-path is blank")
        }
    }

    @Test
    fun `INV-AC-30019 the start fails for two entries with the same origin`() {
        listOf(
            "http://callee" to "http://callee",
            "http://callee" to "HTTP://CALLEE:80/other",
            "https://callee:443" to "https://callee/",
            "http://callee:8080/a" to "http://callee:8080/b",
        ).forEach { (one, other) ->
            assertStartFails(
                one to file("first"),
                other to file("second"),
                expected = "two entries have the same origin",
            )
        }
    }

    @Test
    fun `INV-AC-30019 the context starts with entries that differ in scheme, host or port`() {
        entries(
            "http://callee" to file("first"),
            "https://callee" to file("first"),
            "http://callee:8080" to file("first"),
            "http://callee.namespace/base" to file("second"),
            "http://[::1]:8080" to file("second"),
        ).run { context -> context.startupFailure shouldBe null }
    }

    @Test
    fun `INV-AC-30019 the system environment names bind the first entry`() {
        val environment =
            SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                mapOf<String, Any>(
                    "SERVICERUNTIME_WORKLOADIDENTITY_CALLEETOKENS_0_BASEURL" to "http://127.0.0.1:${first.port}",
                    "SERVICERUNTIME_WORKLOADIDENTITY_CALLEETOKENS_0_TOKENPATH" to file("first"),
                ),
            )

        runner
            .withInitializer {
                it.environment.propertySources.replace(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    environment,
                )
            }.withClient { client ->
                client.send("http://127.0.0.1:${first.port}/a")

                first.received.single().tokens shouldBe listOf("token-for-first")
            }
    }

    @Test
    fun `INV-AC-30019 the single token-path property no longer exists, so its destination is unmapped`() {
        WorkloadIdentityProperties::class.java.declaredFields.none { it.name == "tokenPath" } shouldBe true

        runner.withPropertyValues("$PREFIX.token-path=${file("first")}").withClient { client ->
            client.refused("http://127.0.0.1:${first.port}/a")
            assertNothingReceived()
        }
    }

    private companion object {
        const val PREFIX = "service-runtime.workload-identity"
    }
}
