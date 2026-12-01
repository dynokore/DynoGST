package com.dynokore.gst.consoleBff.adapters.clients

import com.dynokore.gst.consoleBff.application.override.OwnerReply
import com.dynokore.gst.consoleBff.application.promotion.ConfigurationChange
import com.dynokore.gst.consoleBff.application.promotion.PromotionDiffPort
import com.dynokore.platform.serviceruntime.resilience.http.CurrentEndUserToken
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

private class PromoSeen(
    val method: String,
    val path: String,
    val body: String,
    val authorization: String?,
)

/** A loopback stub of one owning service: answers by path, records every request. */
private class PromoStub(
    private val delayMillis: Long = 0,
    private val onRequest: () -> Unit = {},
) {
    val seen = CopyOnWriteArrayList<PromoSeen>()
    private val answers = mutableMapOf<String, Triple<Int, String, String>>()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { x ->
                seen +=
                    PromoSeen(
                        x.requestMethod,
                        x.requestURI.rawPath,
                        String(x.requestBody.readAllBytes()),
                        x.requestHeaders.getFirst("Authorization"),
                    )
                onRequest()
                if (delayMillis > 0) Thread.sleep(delayMillis)
                val (status, type, body) = answers[x.requestURI.path] ?: Triple(404, "application/json", "{}")
                val bytes = body.toByteArray()
                x.responseHeaders.add("Content-Type", type)
                x.sendResponseHeaders(status, bytes.size.toLong())
                x.responseBody.write(bytes)
                x.close()
            }
            start()
        }
    val url = "http://127.0.0.1:${server.address.port}"

    fun answer(
        path: String,
        status: Int,
        type: String,
        body: String,
    ) {
        answers[path] = Triple(status, type, body)
    }

    fun stop() = server.stop(0)
}

private const val MAPPING_EXPORT = "/internal/v1/rules/mapping-packs/BUNDLE-1/export"
private const val MAPPING_DIFF = "/internal/v1/rules/mapping-pack-diffs"
private const val IDENTITY_EXPORT = "/internal/v1/masterdata/identity-triple-bundles/BUNDLE-1"
private const val IDENTITY_DIFF = "/internal/v1/masterdata/identity-triple-diffs"
private const val CSV =
    "internalTaxCode,description,irasCode,rate,sourceClass,citation\r\n" +
        "SALES-STD,\"Standard, \"\"rated\"\" sales\",SR,9,PRIMARY,IRAS e-Tax Guide\r\n" +
        "ZERO,,ZR,,SECONDARY,\r\n"
private const val CHANGES =
    """{"changes":[{"path":"rules/SALES-STD/rate","change":"CHANGED","current":"8","proposed":"9"},{"path":"rules/ZERO","change":"ADDED","proposed":"x"}]}"""
private val EXPECTED_CHANGES =
    listOf(
        ConfigurationChange("rules/SALES-STD/rate", "CHANGED", "8", "9"),
        ConfigurationChange("rules/ZERO", "ADDED", null, "x"),
    )
private const val TRIPLES =
    """{"bundleId":"BUNDLE-1","triples":[{"entityRef":"E-001","constitution":"PTE_LTD","senderId":"0195:201912345A","supplierId":"0195:201912345A","supplierGstn":"201912345A","effectiveFrom":"2026-04-01"}]}"""

/** INV-AC-27037: the clients of the export and the diff of rules-svc and masterdata-svc over loopback stubs. */
class PromotionBundleClientsTest {
    private val rules = PromoStub()
    private val masterdata = PromoStub()
    private val extra = mutableListOf<PromoStub>()
    private val mapper = JsonMapper.builder().build()

    @AfterEach
    fun stop() {
        rules.stop()
        masterdata.stop()
        extra.forEach { it.stop() }
    }

    private fun env(
        rulesUrl: String = rules.url,
        masterdataUrl: String = masterdata.url,
    ) = MockEnvironment()
        .withProperty(RULES_URL_PROPERTY, rulesUrl)
        .withProperty(OwningService.MASTERDATA.urlProperty, masterdataUrl)

    private fun <T> asUser(block: () -> T): T = CurrentEndUserToken.callWith("Bearer u-1", block)

    private fun mappingClient(
        registry: com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry = TestEdges.passThrough,
        builder: RestClient.Builder = TestEdges.builder(),
        clock: Clock = TestEdges.clock,
        environment: MockEnvironment = env(),
    ): PromotionDiffPort = RulesPromotionClient(builder, registry, clock, environment)

    private fun identityClient(
        registry: com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry = TestEdges.passThrough,
        builder: RestClient.Builder = TestEdges.builder(),
        clock: Clock = TestEdges.clock,
        environment: MockEnvironment = env(),
    ): PromotionDiffPort = MasterdataPromotionClient(builder, registry, clock, environment)

    private fun serveMapping() {
        rules.answer(MAPPING_EXPORT, 200, "text/csv", CSV)
        rules.answer(MAPPING_DIFF, 200, "application/json", CHANGES)
    }

    private fun serveIdentity() {
        masterdata.answer(IDENTITY_EXPORT, 200, "application/json", TRIPLES)
        masterdata.answer(IDENTITY_DIFF, 200, "application/json", CHANGES)
    }

    private fun slowBuilder(): RestClient.Builder {
        val factory = JdkClientHttpRequestFactory()
        factory.setReadTimeout(Duration.ofMillis(200))
        return TestEdges.builder().requestFactory(factory)
    }

    @Test
    @DisplayName(
        "INV-AC-27037 mapping-pack: export with packId, then diff with the CSV entries, changes unchanged",
    )
    fun mappingPack() {
        serveMapping()
        val reply = asUser { mappingClient().diff("BUNDLE-1") }
        assertEquals(OwnerReply.Ok(EXPECTED_CHANGES), reply)
        assertEquals(listOf("GET $MAPPING_EXPORT", "POST $MAPPING_DIFF"), rules.seen.map { "${it.method} ${it.path}" })
        assertEquals(0, masterdata.seen.size)
        assertTrue(rules.seen.all { it.authorization == "Bearer u-1" })
        val body = mapper.readTree(rules.seen[1].body)
        assertEquals("BUNDLE-1", body.get("bundleId").stringValue())
        val expected =
            mapper.readTree(
                """[{"internalTaxCode":"SALES-STD","description":"Standard, \"rated\" sales","irasCode":"SR","rate":"9","sourceClass":"PRIMARY","citation":"IRAS e-Tax Guide"},
                   {"internalTaxCode":"ZERO","irasCode":"ZR","sourceClass":"SECONDARY"}]""",
            )
        assertEquals(expected, body.get("entries"))
        assertEquals(setOf("bundleId", "entries"), body.propertyNames().toSet())
    }

    @Test
    @DisplayName("INV-AC-27037 identity-triple: export with the bundle id, then diff with the same bundle id and part")
    fun identityTriple() {
        serveIdentity()
        val reply = asUser { identityClient().diff("BUNDLE-1") }
        assertEquals(OwnerReply.Ok(EXPECTED_CHANGES), reply)
        assertEquals(
            listOf("GET $IDENTITY_EXPORT", "POST $IDENTITY_DIFF"),
            masterdata.seen.map { "${it.method} ${it.path}" },
        )
        assertEquals(0, rules.seen.size)
        assertEquals("BUNDLE-1", mapper.readTree(masterdata.seen[1].body).get("bundleId").stringValue())
        assertEquals(mapper.readTree(TRIPLES), mapper.readTree(masterdata.seen[1].body))
    }

    @Test
    @DisplayName("INV-AC-27037 two bundle ids in turn: each diff carries the bundle id of its own export")
    fun diffCarriesItsOwnBundleId() {
        serveMapping()
        rules.answer("/internal/v1/rules/mapping-packs/BUNDLE-2/export", 200, "text/csv", CSV)
        asUser {
            mappingClient().diff("BUNDLE-1")
            mappingClient().diff("BUNDLE-2")
        }
        val ids =
            rules.seen.filter { it.method == "POST" }.map {
                mapper
                    .readTree(
                        it.body,
                    ).get("bundleId")
                    .stringValue()
            }
        assertEquals(listOf("BUNDLE-1", "BUNDLE-2"), ids)
    }

    @Test
    @DisplayName("INV-AC-27037 a stub answering 500 gives Unavailable, never an empty change list, in both domains")
    fun status500() {
        rules.answer(MAPPING_EXPORT, 500, "application/json", """{"code":"SRT-010"}""")
        masterdata.answer(IDENTITY_EXPORT, 500, "application/json", """{"code":"SRT-010"}""")
        val m = asUser { mappingClient().diff("BUNDLE-1") }
        val i = asUser { identityClient().diff("BUNDLE-1") }
        assertInstanceOf(OwnerReply.Unavailable::class.java, m)
        assertInstanceOf(OwnerReply.Unavailable::class.java, i)
        serveMapping()
        rules.answer(MAPPING_DIFF, 500, "application/json", "{}")
        assertInstanceOf(OwnerReply.Unavailable::class.java, asUser { mappingClient().diff("BUNDLE-1") })
    }

    @Test
    @DisplayName(
        "INV-AC-27037 a stub that exceeds the deadline, an open breaker and a refused connection give Unavailable",
    )
    fun timeoutAndEdgeFailures() {
        val slow = PromoStub(delayMillis = 1500)
        val slowMd = PromoStub(delayMillis = 1500)
        extra += listOf(slow, slowMd)
        slow.answer(MAPPING_EXPORT, 200, "text/csv", CSV)
        slowMd.answer(IDENTITY_EXPORT, 200, "application/json", TRIPLES)
        assertInstanceOf(
            OwnerReply.Unavailable::class.java,
            asUser { mappingClient(builder = slowBuilder(), environment = env(rulesUrl = slow.url)).diff("BUNDLE-1") },
        )
        assertInstanceOf(
            OwnerReply.Unavailable::class.java,
            asUser {
                identityClient(
                    builder = slowBuilder(),
                    environment = env(masterdataUrl = slowMd.url),
                ).diff("BUNDLE-1")
            },
        )
        serveMapping()
        for (registry in listOf(TestEdges.timedOut, TestEdges.breakerOpen, TestEdges.connectRefused)) {
            assertInstanceOf(OwnerReply.Unavailable::class.java, asUser { mappingClient(registry).diff("BUNDLE-1") })
        }
    }

    @Test
    @DisplayName(
        "INV-AC-27037 a mapping bundle id of 41 characters gives a typed failure and the stubs record 0 requests",
    )
    fun bundleId41() {
        serveMapping()
        serveIdentity()
        val id41 = "B".repeat(41)
        val reply = asUser { mappingClient().diff(id41) }
        assertInstanceOf(OwnerReply.Unavailable::class.java, reply)
        assertEquals(0, rules.seen.size)
        assertEquals(0, masterdata.seen.size)
        assertInstanceOf(OwnerReply.Unavailable::class.java, asUser { mappingClient().diff("") })
        assertEquals(0, rules.seen.size)
    }

    @Test
    @DisplayName("INV-AC-27037 a mapping bundle id of 40 characters is sent whole, not cut")
    fun bundleId40() {
        val id40 = "B".repeat(40)
        rules.answer("/internal/v1/rules/mapping-packs/$id40/export", 200, "text/csv", CSV)
        rules.answer(MAPPING_DIFF, 200, "application/json", CHANGES)
        assertEquals(OwnerReply.Ok(EXPECTED_CHANGES), asUser { mappingClient().diff(id40) })
        assertEquals("/internal/v1/rules/mapping-packs/$id40/export", rules.seen[0].path)
        assertEquals(id40, mapper.readTree(rules.seen[1].body).get("bundleId").stringValue())
    }

    @Test
    @DisplayName(
        "INV-AC-27037 the second call is not made when the first fails, and not after the deadline of 3000 ms ran out",
    )
    fun noSecondCall() {
        rules.answer(MAPPING_EXPORT, 500, "application/json", "{}")
        masterdata.answer(IDENTITY_EXPORT, 403, "application/json", """{"code":"SRT-004","title":"Denied"}""")
        asUser { mappingClient().diff("BUNDLE-1") }
        val refused = asUser { identityClient().diff("BUNDLE-1") }
        assertInstanceOf(OwnerReply.Refused::class.java, refused)
        assertEquals(listOf("GET $MAPPING_EXPORT"), rules.seen.map { "${it.method} ${it.path}" })
        assertEquals(listOf("GET $IDENTITY_EXPORT"), masterdata.seen.map { "${it.method} ${it.path}" })

        var now = Instant.parse("2026-11-14T00:00:00Z")
        val clock =
            object : Clock() {
                override fun getZone() = ZoneOffset.UTC

                override fun withZone(zone: java.time.ZoneId?) = this

                override fun instant(): Instant = now
            }
        val slowClockStub = PromoStub(onRequest = { now = now.plusMillis(3001) })
        extra += slowClockStub
        slowClockStub.answer(MAPPING_EXPORT, 200, "text/csv", CSV)
        slowClockStub.answer(MAPPING_DIFF, 200, "application/json", CHANGES)
        val reply =
            asUser { mappingClient(clock = clock, environment = env(rulesUrl = slowClockStub.url)).diff("BUNDLE-1") }
        assertInstanceOf(OwnerReply.Unavailable::class.java, reply)
        assertEquals(1, slowClockStub.seen.size)
    }

    @Test
    @DisplayName(
        "INV-AC-27037 an unreadable export or diff answer is Unavailable and a CSV with another header is refused",
    )
    fun unreadableAnswers() {
        rules.answer(MAPPING_EXPORT, 200, "text/csv", "a,b\r\n1,2\r\n")
        assertInstanceOf(OwnerReply.Unavailable::class.java, asUser { mappingClient().diff("BUNDLE-1") })
        assertEquals(1, rules.seen.size)
        serveMapping()
        rules.answer(MAPPING_DIFF, 200, "application/json", """{"rows":[]}""")
        assertInstanceOf(OwnerReply.Unavailable::class.java, asUser { mappingClient().diff("BUNDLE-1") })
        masterdata.answer(IDENTITY_EXPORT, 200, "application/json", "[]")
        assertInstanceOf(OwnerReply.Unavailable::class.java, asUser { identityClient().diff("BUNDLE-1") })
    }
}
