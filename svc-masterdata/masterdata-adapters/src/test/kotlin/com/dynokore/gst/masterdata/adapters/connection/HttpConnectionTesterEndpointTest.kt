package com.dynokore.gst.masterdata.adapters.connection

import com.dynokore.gst.masterdata.domain.connection.ConnectionRecord
import com.dynokore.gst.masterdata.domain.connection.ConnectionTestResult
import com.dynokore.gst.masterdata.domain.connection.EnvironmentTag
import com.dynokore.gst.masterdata.domain.connection.TestClass
import com.dynokore.platform.adapterruntime.BulkheadPolicy
import com.dynokore.platform.adapterruntime.CircuitBreakerPolicy
import com.dynokore.platform.adapterruntime.ResiliencePolicy
import com.dynokore.platform.adapterruntime.RetryPolicy
import com.dynokore.platform.adapterruntime.TimeoutPolicy
import com.dynokore.platform.adapterruntime.deadletter.InMemoryDeadLetterSink
import com.dynokore.platform.adapterruntime.resilience4j.Resilience4jResilientExecutor
import com.dynokore.platform.serviceruntime.binding.Secret
import com.dynokore.platform.serviceruntime.binding.SecretRef
import com.dynokore.platform.serviceruntime.binding.SecretStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

class HttpConnectionTesterEndpointTest {
    private lateinit var listener: ServerSocket
    private val accepted = CopyOnWriteArrayList<Int>()
    private val reads = CopyOnWriteArrayList<String>()

    private val store =
        object : SecretStore {
            override fun read(ref: SecretRef): Secret {
                reads += ref.value
                return Secret("s3cret")
            }
        }

    @BeforeEach
    fun listen() {
        listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val thread =
            Thread {
                try {
                    while (true) {
                        listener.accept().use { accepted += 1 }
                    }
                } catch (_: Exception) {
                    // listener closed
                }
            }
        thread.isDaemon = true
        thread.start()
    }

    @AfterEach
    fun close() = listener.close()

    private fun tester(): HttpConnectionTester {
        val policy =
            ResiliencePolicy(
                TimeoutPolicy(Duration.ofSeconds(5)),
                RetryPolicy(1, Duration.ofMillis(1), Duration.ofMillis(2), 0.0),
                CircuitBreakerPolicy(50.0F, 20, Duration.ofSeconds(1), 3),
                BulkheadPolicy(20, Duration.ofMillis(100)),
            )
        val executor =
            Resilience4jResilientExecutor(policy, "endpoint-test", InMemoryDeadLetterSink(), Clock.systemUTC())
        return HttpConnectionTester(executor, store, HttpClient.newHttpClient())
    }

    private fun test(endpoint: String): ConnectionTestResult =
        tester().test(ConnectionRecord("c-1", "svc", endpoint, "cred-1", EnvironmentTag.SANDBOX, "masterdata-svc"))

    @Test
    fun `INV-AC-30855 refused endpoints answer ENDPOINT-REFUSED with no secret read and no connection`() {
        val p = listener.localPort
        val refused =
            listOf(
                "http://127.0.0.1:$p/x",
                "HTTP://127.0.0.1:$p/x",
                "https://user@127.0.0.1:$p/x",
                "https://user:secret@127.0.0.1:$p/x",
                "httpsx://127.0.0.1:$p/x",
                "ftp://127.0.0.1:$p/x",
                "file:///etc/hosts",
                "//127.0.0.1:$p/x",
                "/x",
                "https:127.0.0.1",
                "https:///x",
                "not a uri",
            )
        assertEquals(12, refused.size)
        for (endpoint in refused) {
            assertEquals(ConnectionTestResult(TestClass.UNREACHABLE, "ENDPOINT-REFUSED"), test(endpoint), endpoint)
        }
        assertTrue(reads.isEmpty(), "secret reads: $reads")
        Thread.sleep(200)
        assertTrue(accepted.isEmpty(), "connections: $accepted")
    }

    @Test
    fun `INV-AC-30855 an https endpoint in either case reads the secret once and is not refused`() {
        val p = listener.localPort
        for ((i, endpoint) in listOf("https://127.0.0.1:$p/x", "HTTPS://127.0.0.1:$p/x").withIndex()) {
            val answer = test(endpoint)
            assertEquals(i + 1, reads.size, endpoint)
            assertNotEquals("ENDPOINT-REFUSED", answer.detail, endpoint)
        }
    }
}
