package com.dynokore.gst.consoleBff.adapters.session

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/** INV-AC-31672: the CSRF filter in front of a probe endpoint (the chain counts how often it is reached). */
class ConsoleCsrfFilterTest {
    private val token = "T".repeat(43)
    private val stored = sha256(token)
    private val cookie = "A".repeat(43)
    private val refusedMethods = listOf("POST", "PUT", "PATCH", "DELETE", "TRACE", "PURGE")
    private val passedMethods = listOf("POST", "PUT", "PATCH", "DELETE")

    private data class Shape(
        val query: String? = null,
        val extraCookies: List<Cookie> = emptyList(),
        val sessionCookies: Int = 1,
    )

    private class Result(
        val response: MockHttpServletResponse,
        val probeCalls: Int,
    )

    private fun filter(row: String? = stored) = ConsoleCsrfFilter { if (it == cookie) row else null }

    private fun call(
        method: String,
        headers: List<Pair<String, String>> = emptyList(),
        principal: Boolean = true,
        row: String? = stored,
        shape: Shape = Shape(),
    ): Result {
        val (query, extraCookies, sessionCookies) = shape
        val request = MockHttpServletRequest(method, "/probe").apply { requestURI = "/probe" }
        headers.forEach { (n, v) -> request.addHeader(n, v) }
        if (query != null) request.queryString = query
        if (principal) request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p-1")
        val cookies = List(sessionCookies) { Cookie(SessionCookie.NAME, cookie) } + extraCookies
        if (cookies.isNotEmpty()) request.setCookies(*cookies.toTypedArray())
        val response = MockHttpServletResponse()
        var calls = 0
        val probe =
            jakarta.servlet.FilterChain { _, res ->
                calls++
                (res as jakarta.servlet.http.HttpServletResponse).status = 200
            }
        filter(row).doFilter(request, response, probe)
        return Result(response, calls)
    }

    private fun refused(r: Result) {
        r.response.status shouldBe 403
        r.response.contentAsString shouldContain "SRT-004"
        r.probeCalls shouldBe 0
    }

    private fun h(value: String) = listOf(ConsoleCsrfFilter.HEADER to value)

    @Test
    fun `INV-AC-31672 GET HEAD and OPTIONS without the header reach the probe`() {
        listOf("GET", "HEAD", "OPTIONS").forEach {
            val r = call(it)
            r.response.status shouldBe 200
            r.probeCalls shouldBe 1
        }
    }

    @Test
    fun `INV-AC-31672 every unsafe method without the header is 403 SRT-004 and the probe is not called`() {
        refusedMethods.forEach { refused(call(it)) }
    }

    @Test
    fun `INV-AC-31672 an empty header is refused for every unsafe method`() {
        refusedMethods.forEach { refused(call(it, h(""))) }
    }

    @Test
    fun `INV-AC-31672 two header lines and a comma-joined pair are refused for every unsafe method`() {
        refusedMethods.forEach {
            refused(call(it, h(token) + h(token)))
            refused(call(it, h("$token,$token")))
        }
    }

    @Test
    fun `INV-AC-31672 a wrong token of the same length is refused for every unsafe method`() {
        refusedMethods.forEach { refused(call(it, h("U".repeat(43)))) }
    }

    @Test
    fun `INV-AC-31672 the stored hash itself as the header value is refused for every unsafe method`() {
        refusedMethods.forEach { refused(call(it, h(stored))) }
    }

    @Test
    fun `INV-AC-31672 the token with one trailing space is refused for every unsafe method`() {
        refusedMethods.forEach { refused(call(it, h("$token "))) }
    }

    @Test
    fun `INV-AC-31672 the token in a query parameter or a cookie instead of the header is refused`() {
        refusedMethods.forEach {
            refused(call(it, shape = Shape(query = "X-CSRF-Token=$token")))
            refused(call(it, shape = Shape(extraCookies = listOf(Cookie("X-CSRF-Token", token)))))
        }
    }

    @Test
    fun `INV-AC-31672 exactly one header value equal to the token passes for POST PUT PATCH and DELETE`() {
        passedMethods.forEach {
            val r = call(it, h(token))
            r.response.status shouldBe 200
            r.probeCalls shouldBe 1
        }
    }

    @Test
    fun `INV-AC-31672 the header name is matched case-insensitively`() {
        passedMethods.forEach {
            call(it, listOf("x-csrf-token" to token)).probeCalls shouldBe 1
            call(it, listOf("X-CSRF-TOKEN" to token)).probeCalls shouldBe 1
        }
    }

    @Test
    fun `INV-AC-31672 an unsafe request with no principal attribute is 401 SRT-003 even with a good token`() {
        passedMethods.forEach {
            val r = call(it, h(token), principal = false)
            r.response.status shouldBe 401
            r.response.contentAsString shouldContain "SRT-003"
            r.probeCalls shouldBe 0
        }
    }

    @Test
    fun `INV-AC-31672 a session row deleted between the two filters is 401 SRT-003`() {
        val r = call("POST", h(token), row = null)
        r.response.status shouldBe 401
        r.response.contentAsString shouldContain "SRT-003"
        r.probeCalls shouldBe 0
    }

    @Test
    fun `INV-AC-31672 no session cookie or two session cookies is 401 SRT-003`() {
        call("POST", h(token), shape = Shape(sessionCookies = 0)).response.status shouldBe 401
        call("POST", h(token), shape = Shape(sessionCookies = 2)).response.status shouldBe 401
    }

    @Test
    fun `INV-AC-31672 neither the log nor the body of a refusal contains the presented value or the stored hash`() {
        val logger = LoggerFactory.getLogger(ConsoleCsrfFilter::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val before = logger.level
        logger.level = Level.TRACE
        logger.addAppender(appender)
        try {
            val presented = "SECRET-presented-value-0123456789"
            val r = call("POST", h(presented))
            refused(r)
            (appender.list.isNotEmpty()) shouldBe true
            val logged = appender.list.joinToString("\n") { it.formattedMessage + it.throwableProxy?.message.orEmpty() }
            val body = r.response.contentAsString
            listOf(presented, sha256(presented), stored).forEach {
                logged shouldNotContain it
                body shouldNotContain it
            }
        } finally {
            logger.detachAppender(appender)
            logger.level = before
        }
    }

    @Test
    fun `INV-AC-31672 the comparison is MessageDigest isEqual on the ASCII bytes and no String equality`() {
        val source =
            java.nio.file.Path
                .of("src/main/kotlin/com/dynokore/gst/consoleBff/adapters/session/ConsoleCsrfFilter.kt")
                .let {
                    java.nio.file.Files
                        .readString(it)
                }
        val code = source.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
        val text = code.joinToString("\n")
        text shouldContain "MessageDigest.isEqual("
        text shouldContain "StandardCharsets.US_ASCII"
        text shouldNotContain ".equals("
        text shouldNotContain "!= stored"
        text shouldNotContain "== stored"
    }
}
