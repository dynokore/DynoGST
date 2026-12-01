package com.dynokore.gst.transport.adapters

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.dynokore.gst.transport.adapters.ap.AccessPointReadException
import com.dynokore.gst.transport.adapters.ap.ApEndpoints
import com.dynokore.gst.transport.adapters.ap.HttpAccessPointAdapter
import com.dynokore.gst.transport.adapters.ap.IrasEnvironment
import com.dynokore.gst.transport.adapters.ap.PackageDocument
import com.dynokore.gst.transport.application.AcknowledgementEvents
import com.dynokore.gst.transport.application.AttemptOwner
import com.dynokore.gst.transport.application.AttemptOwnerRef
import com.dynokore.gst.transport.application.LedgerKind
import com.dynokore.gst.transport.application.LedgerResult
import com.dynokore.gst.transport.application.NotificationLedger
import com.dynokore.gst.transport.application.NotificationUnitOfWork
import com.dynokore.gst.transport.application.PollAccessPoint
import com.dynokore.gst.transport.application.PollCursorStore
import com.dynokore.gst.transport.application.ProbeOutcome
import com.dynokore.gst.transport.application.ReceiveApNotification
import com.dynokore.gst.transport.application.TestClass
import com.dynokore.gst.transport.domain.AcknowledgementReceived
import com.dynokore.gst.transport.domain.AdapterId
import com.dynokore.gst.transport.domain.DocRef
import com.dynokore.gst.transport.domain.TransportOutcome
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The HTTP adapter of the simulator API in PRODUCTION and in SANDBOX against a recording HTTP server. */
class ProductionRefusalTest {
    private val adapterId = AdapterId("primary")
    private val requests = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val logger = LoggerFactory.getLogger(HttpAccessPointAdapter::class.java) as Logger
    private val logs = ListAppender<ILoggingEvent>()

    private val doc = DocRef(UUID.randomUUID(), 1)
    private val payload = "<Invoice>never logged</Invoice>"
    private val member = PackageDocument(doc, "INVOICE", payload.length, payload)
    private val reason = "this adapter speaks the simulator API and is not used in PRODUCTION"

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path}"
            val body =
                if (exchange.requestMethod == "POST") {
                    """{"apSubmissionId":"AP-1"}"""
                } else {
                    """{"notifications":[],"nextCursor":9}"""
                }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        logs.start()
        logger.addAppender(logs)
    }

    @AfterEach
    fun stop() {
        logger.detachAppender(logs)
        server.stop(0)
    }

    private fun serverUri() = URI.create("http://127.0.0.1:${server.address.port}")

    private fun adapter(endpoints: ApEndpoints) =
        HttpAccessPointAdapter(adapterId, endpoints, "primary", Duration.ofSeconds(5))

    private fun production() = adapter(ApEndpoints(IrasEnvironment.PRODUCTION, null, serverUri()))

    private fun sandbox() = adapter(ApEndpoints(IrasEnvironment.SANDBOX, serverUri(), null))

    private fun assertOneRefusalLine() {
        val line = logs.list.single()
        line.formattedMessage shouldContain reason
        line.formattedMessage shouldNotContain payload
    }

    @Test
    fun `INV-AC-31324 submit in PRODUCTION sends nothing, answers transient failure and logs why`() {
        val production = production()

        production.submit(doc, payload) shouldBe TransportOutcome.TransientFailure

        requests.shouldBeEmpty()
        production.lastRequestUri.shouldBeNull()
        assertOneRefusalLine()
    }

    @Test
    fun `INV-AC-31324 submitPackage in PRODUCTION sends nothing, answers transient failure and logs why`() {
        val production = production()

        production.submitPackage("PKG-1", listOf(member)) shouldBe TransportOutcome.TransientFailure

        requests.shouldBeEmpty()
        production.lastRequestUri.shouldBeNull()
        assertOneRefusalLine()
    }

    @Test
    fun `INV-AC-31324 the page read in PRODUCTION sends nothing, throws why and leaves the cursor`() {
        val production = production()
        val writes = mutableListOf<String?>()
        val cursors =
            object : PollCursorStore {
                override fun read(adapter: AdapterId): String = "7"

                override fun write(
                    adapter: AdapterId,
                    cursor: String?,
                ) {
                    writes += cursor
                }
            }

        val thrown =
            shouldThrow<AccessPointReadException> {
                PollAccessPoint(production, cursors, unreachedReceive()).run(adapterId)
            }

        thrown.message shouldContain reason
        writes.shouldBeEmpty()
        requests.shouldBeEmpty()
        production.lastRequestUri.shouldBeNull()
    }

    @Test
    fun `INV-AC-31324 the probe in PRODUCTION sends nothing, answers UNREACHABLE with the code and logs why`() {
        val production = production()

        production.probe() shouldBe ProbeOutcome(TestClass.UNREACHABLE, "AP_NO_PRODUCTION_ADAPTER")

        requests.shouldBeEmpty()
        production.lastRequestUri.shouldBeNull()
        assertOneRefusalLine()
    }

    @Test
    fun `INV-AC-31324 PRODUCTION refuses all four calls before it resolves an endpoint`() {
        val unresolved = adapter(ApEndpoints(IrasEnvironment.PRODUCTION, serverUri(), null))

        unresolved.submit(doc, payload) shouldBe TransportOutcome.TransientFailure
        unresolved.submitPackage("PKG-1", listOf(member)) shouldBe TransportOutcome.TransientFailure
        shouldThrow<AccessPointReadException> { unresolved.pageAfter(adapterId, null) }.message shouldContain reason
        unresolved.probe() shouldBe ProbeOutcome(TestClass.UNREACHABLE, "AP_NO_PRODUCTION_ADAPTER")

        requests.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-31324 SANDBOX sends the request of each of the four calls`() {
        val sandbox = sandbox()

        sandbox.submit(doc, payload) shouldBe TransportOutcome.Accepted("AP-1")
        sandbox.submitPackage("PKG-1", listOf(member)) shouldBe TransportOutcome.Accepted("AP-1")
        sandbox.pageAfter(adapterId, "7").nextCursor shouldBe "9"
        sandbox.probe() shouldBe ProbeOutcome(TestClass.SUCCESS)

        requests.toList() shouldBe
            listOf(
                "POST /ap/v1/primary/submissions",
                "POST /ap/v1/primary/submissions",
                "GET /ap/v1/primary/notifications",
                "GET /ap/v1/primary/notifications",
            )
    }

    /** The page read throws, so the poll run reaches none of these ports. */
    private fun unreachedReceive() =
        ReceiveApNotification(
            object : AttemptOwner {
                override fun ownerOf(doc: DocRef): AttemptOwnerRef = error("not reached")
            },
            object : NotificationLedger {
                override fun record(
                    owner: AttemptOwnerRef,
                    adapter: AdapterId,
                    apNotificationId: String,
                    kind: LedgerKind,
                ): LedgerResult = error("not reached")
            },
            object : AcknowledgementEvents {
                override fun publish(
                    owner: AttemptOwnerRef,
                    event: AcknowledgementReceived,
                ): Unit = error("not reached")
            },
            object : NotificationUnitOfWork {
                override fun <T> run(
                    owner: AttemptOwnerRef,
                    block: () -> T,
                ): T = error("not reached")
            },
        )
}
