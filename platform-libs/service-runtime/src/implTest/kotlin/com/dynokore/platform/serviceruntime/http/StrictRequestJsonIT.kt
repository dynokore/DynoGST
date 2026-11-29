package com.dynokore.platform.serviceruntime.http

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** A plain enum, read by its name. */
enum class StrictProbeColour { RED, GREEN }

/** An enum read through a string factory; a wire value is the text of a number. */
enum class StrictProbeWire(
    @get:JsonValue val wire: String,
) {
    ONE("1"),
    TWO("2"),
    ;

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(value: String): StrictProbeWire = entries.first { it.wire == value }
    }
}

/**
 * The probe body. No parameter has a default, so Jackson binds through this constructor; the module has no Jackson
 * Kotlin module. [amount] is marked as the contract generator marks money.
 */
data class StrictProbeBody(
    @param:JsonProperty("text") @get:JsonProperty("text") val text: String?,
    @param:JsonProperty("texts") @get:JsonProperty("texts") val texts: List<String>?,
    @param:JsonProperty("textMap") @get:JsonProperty("textMap") val textMap: Map<String, String>?,
    @param:JsonProperty("int") @get:JsonProperty("int") val int: Int,
    @param:JsonProperty("boxedInt") @get:JsonProperty("boxedInt") val boxedInt: Int?,
    @param:JsonProperty("long") @get:JsonProperty("long") val long: Long,
    @param:JsonProperty("boxedLong") @get:JsonProperty("boxedLong") val boxedLong: Long?,
    @param:JsonProperty("double") @get:JsonProperty("double") val double: Double,
    @param:JsonProperty("boxedDouble") @get:JsonProperty("boxedDouble") val boxedDouble: Double?,
    @param:JsonProperty("short") @get:JsonProperty("short") val short: Short?,
    @param:JsonProperty("float") @get:JsonProperty("float") val float: Float?,
    @param:JsonProperty("bigInteger") @get:JsonProperty("bigInteger") val bigInteger: BigInteger?,
    @param:JsonProperty("flag") @get:JsonProperty("flag") val flag: Boolean,
    @param:JsonProperty("boxedFlag") @get:JsonProperty("boxedFlag") val boxedFlag: Boolean?,
    @param:JsonProperty("ints") @get:JsonProperty("ints") val ints: List<Int>?,
    @param:JsonProperty("flags") @get:JsonProperty("flags") val flags: List<Boolean>?,
    @param:JsonProperty("intMap") @get:JsonProperty("intMap") val intMap: Map<String, Int>?,
    @param:JsonProperty("number") @get:JsonProperty("number") val number: BigDecimal?,
    @get:JsonFormat(shape = JsonFormat.Shape.STRING)
    @param:JsonProperty("amount")
    @get:JsonProperty("amount")
    val amount: BigDecimal?,
    @param:JsonProperty("colour") @get:JsonProperty("colour") val colour: StrictProbeColour?,
    @param:JsonProperty("wire") @get:JsonProperty("wire") val wire: StrictProbeWire?,
    @param:JsonProperty("dateTime") @get:JsonProperty("dateTime") val dateTime: OffsetDateTime?,
    @param:JsonProperty("instant") @get:JsonProperty("instant") val instant: Instant?,
    @param:JsonProperty("date") @get:JsonProperty("date") val date: LocalDate?,
    @param:JsonProperty("dates") @get:JsonProperty("dates") val dates: List<LocalDate>?,
    @param:JsonProperty("dateTimeMap") @get:JsonProperty("dateTimeMap") val dateTimeMap: Map<String, OffsetDateTime>?,
    @param:JsonProperty("uri") @get:JsonProperty("uri") val uri: URI?,
    @param:JsonProperty("uuid") @get:JsonProperty("uuid") val uuid: UUID?,
    @param:JsonProperty("bytes") @get:JsonProperty("bytes") val bytes: ByteArray?,
    @param:JsonProperty("free") @get:JsonProperty("free") val free: Any?,
)

@RestController
class StrictProbeController {
    val received = mutableListOf<StrictProbeBody>()

    @PostMapping("/strict")
    fun post(
        @RequestBody body: StrictProbeBody,
    ): String {
        received.add(body)
        return "ran"
    }

    @GetMapping("/strict")
    fun query(
        @RequestParam limit: Int,
    ) = "limit:${limit + 1}"
}

@Configuration
@ImportAutoConfiguration(
    TomcatServletWebServerAutoConfiguration::class,
    DispatcherServletAutoConfiguration::class,
    WebMvcAutoConfiguration::class,
    HttpMessageConvertersAutoConfiguration::class,
    JacksonAutoConfiguration::class,
    BindingFailureAutoConfiguration::class,
    StrictRequestJsonAutoConfiguration::class,
)
class StrictProbeApplication

/** A setting of the application's own mapper. */
@Configuration(proxyBeanMethods = false)
class CaseInsensitiveEnumsSetting {
    @Bean
    fun caseInsensitiveEnums() = JsonMapperBuilderCustomizer { it.enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS) }
}

/** INV-T-29718 (INV-AC-29712, INV-REQ-827 b3): real HTTP requests to a servlet application on service-runtime. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StrictRequestJsonIT {
    private val http = HttpClient.newHttpClient()
    private val running = mutableListOf<ConfigurableApplicationContext>()

    private fun start(vararg sources: Class<*>): ConfigurableApplicationContext =
        SpringApplicationBuilder(*sources)
            .web(WebApplicationType.SERVLET)
            .run("--server.port=0", "--spring.main.banner-mode=off")
            .also(running::add)

    private val app by lazy { start(StrictProbeApplication::class.java, StrictProbeController::class.java) }
    private val controller by lazy { app.getBean(StrictProbeController::class.java) }

    @BeforeEach
    fun clear() = controller.received.clear()

    @AfterAll
    fun stop() = running.forEach(ConfigurableApplicationContext::close)

    private fun send(
        context: ConfigurableApplicationContext,
        builder: (String) -> HttpRequest,
    ): HttpResponse<String> {
        val port = checkNotNull((context as WebServerApplicationContext).webServer).port
        return http.send(builder("http://localhost:$port"), HttpResponse.BodyHandlers.ofString())
    }

    private fun post(
        body: String,
        context: ConfigurableApplicationContext = app,
    ): HttpResponse<String> =
        send(context) { base ->
            HttpRequest
                .newBuilder(URI.create("$base/strict"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        }

    /** A body the operation accepts, with [member] replaced by the JSON text [json]: only that value can refuse it. */
    private fun body(
        member: String,
        json: String,
    ): String {
        val tree = MAPPER.readTree(VALID) as ObjectNode
        check(tree.has(member)) { "no member $member" }
        tree.set(member, MAPPER.readTree(json))
        return MAPPER.writeValueAsString(tree)
    }

    /** The controller's object for the valid body with one member replaced; the status must be 200. */
    private fun accepted(
        member: String,
        json: String,
    ): StrictProbeBody {
        val response = post(body(member, json))
        withClue("$member = $json: ${response.body()}") { response.statusCode() shouldBe 200 }
        return controller.received.single().also { controller.received.clear() }
    }

    private fun withoutCorrelationId(response: String): ObjectNode =
        (MAPPER.readTree(response) as ObjectNode).also { it.remove("correlationId") }

    /** The fixed refusal of an unreadable body: a response equal to it holds nothing of what was sent. */
    private val fixedRefusal by lazy { withoutCorrelationId(post("not json").body()) }

    private fun refused(
        member: String,
        json: String,
    ) {
        val response = post(body(member, json))
        withClue("$member = $json: ${response.statusCode()} ${response.body()}") {
            response.statusCode() shouldBe 400
            MAPPER.readTree(response.body()).get("code").asString() shouldBe "SRT-001"
            controller.received.size shouldBe 0
            withoutCorrelationId(response.body()) shouldBe fixedRefusal
        }
    }

    @Test
    fun `INV-AC-29712 control the valid body is accepted and the fixed refusal is the SRT-001 detail`() {
        post(VALID).statusCode() shouldBe 200
        fixedRefusal.get("detail").asString() shouldBe "the request body does not match the contract"
    }

    @ParameterizedTest(name = "INV-AC-29712 ({0}) refused: {1} = {2}")
    @MethodSource("refusedCases")
    fun `INV-AC-29712 a value of the wrong type is 400 SRT-001 and never converted`(
        case: String,
        member: String,
        json: String,
    ) {
        withClue(case) { refused(member, json) }
    }

    @Test
    fun `INV-AC-29712 (m) correctly typed values reach the operation unchanged`() {
        listOf("5", "", "   ", "null", " padded ", "true").forEach {
            accepted("text", quote(it)).text shouldBe it
        }
        accepted("texts", """["5",""," ","null"]""").texts shouldBe listOf("5", "", " ", "null")
        accepted("textMap", """{"a":"5","b":"  "}""").textMap shouldBe mapOf("a" to "5", "b" to "  ")
        accepted("colour", "\"GREEN\"").colour shouldBe StrictProbeColour.GREEN
        accepted("int", "-7").int shouldBe -7
        accepted("boxedInt", "7").boxedInt shouldBe 7
        accepted("long", "9000000000").long shouldBe 9_000_000_000L
        accepted("boxedLong", "-9000000000").boxedLong shouldBe -9_000_000_000L
        accepted("double", "1.25").double shouldBe 1.25
        accepted("boxedDouble", "3").boxedDouble shouldBe 3.0
        accepted("short", "12").short shouldBe 12.toShort()
        accepted("float", "2.5").float shouldBe 2.5f
        accepted("bigInteger", "123456789012345678901").bigInteger shouldBe BigInteger("123456789012345678901")
        accepted("flag", "false").flag shouldBe false
        accepted("boxedFlag", "true").boxedFlag shouldBe true
        accepted("ints", "[1,2]").ints shouldBe listOf(1, 2)
        accepted("flags", "[true,false]").flags shouldBe listOf(true, false)
        accepted("intMap", """{"a":1}""").intMap shouldBe mapOf("a" to 1)
    }

    @Test
    fun `INV-AC-29712 (n) an integer is read for a number member`() {
        accepted("number", "5").number shouldBe BigDecimal("5")
    }

    @Test
    fun `INV-AC-29712 (o) explicit nulls for optional members reach the operation as null`() {
        val nulls = MAPPER.readTree(VALID) as ObjectNode
        val primitives = setOf("int", "long", "double", "flag")
        nulls
            .propertyNames()
            .toList()
            .filterNot { it in primitives }
            .forEach { nulls.putNull(it) }
        post(MAPPER.writeValueAsString(nulls)).statusCode() shouldBe 200
        controller.received.single() shouldBe
            StrictProbeBody(
                null,
                null,
                null,
                1,
                null,
                2L,
                null,
                1.5,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
            )
    }

    @Test
    fun `INV-AC-29712 (o) JSON nulls as list items and map values are not affected`() {
        accepted("dates", "[null]").dates shouldBe listOf(null)
        accepted("ints", "[null]").ints shouldBe listOf(null)
        accepted("dateTimeMap", """{"a":null}""").dateTimeMap shouldBe mapOf("a" to null)
    }

    @Test
    fun `INV-AC-29712 (p) any JSON is read inside a free-form member`() {
        accepted("free", "5").free shouldBe 5
        accepted("free", "true").free shouldBe true
        accepted("free", "\"  \"").free shouldBe "  "
        accepted("free", """{"n":5,"b":false,"o":{"x":[1.5,"null",""]}}""").free shouldBe
            mapOf("n" to 5, "b" to false, "o" to mapOf("x" to listOf(1.5, "null", "")))
    }

    // The application's own ADJUST_DATES_TO_CONTEXT_TIME_ZONE setting (Jackson's default) gives the instant in UTC.
    @Test
    fun `INV-AC-29712 (y) valid texts are read into dates, URI, UUID, bytes and the string-factory enum`() {
        val sent = OffsetDateTime.parse("2026-01-02T03:04:05+08:00")
        val utc = sent.withOffsetSameInstant(ZoneOffset.UTC)
        accepted("dateTime", "\"$sent\"").dateTime shouldBe utc
        accepted("dateTime", "\"2026-01-02t03:04:05Z\"").dateTime shouldBe OffsetDateTime.parse("2026-01-02T03:04:05Z")
        accepted("instant", "\"2026-01-02T03:04:05Z\"").instant shouldBe Instant.parse("2026-01-02T03:04:05Z")
        accepted("date", "\"2026-01-02\"").date shouldBe LocalDate.of(2026, 1, 2)
        accepted("uri", "\"https://example.invalid/a?b=1\"").uri shouldBe URI("https://example.invalid/a?b=1")
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        accepted("uuid", "\"$uuid\"").uuid shouldBe UUID.fromString(uuid)
        accepted("bytes", "\"aGVsbG8=\"").bytes?.toList() shouldBe "hello".toByteArray().toList()
        accepted("bytes", "\"\"").bytes?.toList() shouldBe emptyList()
        accepted("wire", "\"1\"").wire shouldBe StrictProbeWire.ONE
        accepted("dates", """["2026-01-02","2026-03-04"]""").dates shouldBe
            listOf(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 3, 4))
        accepted("dateTimeMap", """{"a":"$sent"}""").dateTimeMap shouldBe mapOf("a" to utc)
    }

    @Test
    fun `INV-AC-29712 (z) the marked decimal reads the string 12_50 and the unmarked one reads numbers`() {
        accepted("amount", "\"12.50\"").amount shouldBe BigDecimal("12.50")
        accepted("amount", "\"-0.5\"").amount shouldBe BigDecimal("-0.5")
        accepted("amount", "\"7\"").amount shouldBe BigDecimal("7")
        accepted("number", "5").number shouldBe BigDecimal("5")
        accepted("number", "1.5").number shouldBe BigDecimal("1.5")
    }

    @Test
    fun `INV-AC-29712 (q) the application's JsonMapper bean still reads a number into a string and a date-time`() {
        val mapper = app.getBean(JsonMapper::class.java)
        mapper.readValue("5", String::class.java) shouldBe "5"
        mapper.readValue("5", OffsetDateTime::class.java).toInstant() shouldBe Instant.ofEpochSecond(5)
    }

    @Test
    fun `INV-AC-29712 (r) a query parameter still binds to an integer`() {
        val response = send(app) { HttpRequest.newBuilder(URI.create("$it/strict?limit=5")).GET().build() }
        response.statusCode() shouldBe 200
        response.body() shouldBe "limit:6"
    }

    @Test
    fun `INV-AC-29712 (s) a setting of the application's mapper also holds in the request reader`() {
        val set =
            start(
                StrictProbeApplication::class.java,
                StrictProbeController::class.java,
                CaseInsensitiveEnumsSetting::class.java,
            )
        val lowerCase = body("colour", "\"green\"")
        post(lowerCase, set).statusCode() shouldBe 200
        set
            .getBean(StrictProbeController::class.java)
            .received
            .single()
            .colour shouldBe StrictProbeColour.GREEN
        // Without the setting the same body is refused, so the 200 above comes from the setting.
        post(lowerCase).statusCode() shouldBe 400
        // The strict settings hold beside it.
        post(body("text", "5"), set).statusCode() shouldBe 400
    }

    companion object {
        private val MAPPER = JsonMapper.builder().build()

        private val VALID =
            """
            {"text":"a","texts":["a"],"textMap":{"a":"b"},"int":1,"boxedInt":1,"long":2,"boxedLong":2,"double":1.5,
             "boxedDouble":1.5,"short":1,"float":1.5,"bigInteger":1,"flag":true,"boxedFlag":true,"ints":[1],
             "flags":[true],"intMap":{"a":1},"number":1.5,"amount":"1.50","colour":"RED","wire":"2",
             "dateTime":"2026-01-01T00:00:00Z","instant":"2026-01-01T00:00:00Z","date":"2026-01-01",
             "dates":["2026-01-01"],"dateTimeMap":{"a":"2026-01-01T00:00:00Z"},"uri":"urn:a",
             "uuid":"123e4567-e89b-12d3-a456-426614174000","bytes":"YQ==","free":null}
            """.trimIndent()

        private fun quote(text: String): String = MAPPER.writeValueAsString(text)

        private fun item(text: String) = "[${quote(text)}]"

        private fun entry(text: String) = """{"a":${quote(text)}}"""

        private fun cases(
            case: String,
            members: List<String>,
            values: List<String>,
        ): List<Arguments> = members.flatMap { member -> values.map { Arguments.of(case, member, it) } }

        private fun one(
            case: String,
            member: String,
            json: String,
        ): List<Arguments> = listOf(Arguments.of(case, member, json))

        private val TEXT_CARRIED = listOf("dateTime", "instant", "date", "uri", "uuid")

        @JvmStatic
        fun refusedCases(): List<Arguments> =
            listOf(
                one("a", "text", "5"),
                one("b", "text", "1.5"),
                one("c", "text", "true"),
                one("d", "texts", """["a",true]"""),
                one("e", "textMap", """{"a":5}"""),
                cases("f", listOf("int", "boxedInt"), listOf("\"5\"", "\"\"")),
                one("g", "number", "\"5\""),
                cases("h", listOf("flag", "boxedFlag"), listOf("\"true\"")),
                cases("i", listOf("flag", "boxedFlag"), listOf("0")),
                cases("j", listOf("int", "boxedInt", "long", "boxedLong", "short", "bigInteger"), listOf("1.5")),
                cases("k", listOf("int", "boxedInt", "long", "boxedLong", "short", "bigInteger"), listOf("1.0")),
                one("l", "colour", "0"),
                cases("t", TEXT_CARRIED + listOf("bytes", "amount"), listOf("5", "1.5", "true", "[2026,1,1]")),
                one("u", "dates", "[5]"),
                one("u", "dateTimeMap", """{"a":5}"""),
                one("v", "wire", "1"),
                cases("w", listOf("dateTime", "instant"), listOf("5", "1700000000", "-5", "1.5").map(::quote)),
                one("x", "amount", quote("   ")),
                one("x", "uuid", quote("")),
                cases(
                    "aa",
                    listOf("boxedInt", "int", "boxedLong", "long", "boxedFlag", "flag", "boxedDouble", "number"),
                    listOf("", "  ", "\t\n", "null").map(::quote),
                ),
                cases("aa", listOf("ints", "flags"), listOf("  ", "null").map(::item)),
                cases("aa", listOf("intMap"), listOf("  ", "null").map(::entry)),
                // The other named number targets, as the number rule covers them.
                cases("aa", listOf("double", "short", "float", "bigInteger"), listOf("", "  ", "5").map(::quote)),
                cases("bb", listOf("amount"), listOf("", "null", " null ", " 12.50 ", "1e3", "+5").map(::quote)),
                cases("bb", listOf("amount"), listOf(".5", "5.", "--5", "1,5", "12.50\n").map(::quote)),
                cases("cc", TEXT_CARRIED + listOf("colour", "wire"), listOf("", "  ").map(::quote)),
                one("cc", "bytes", quote("  ")),
                one("cc", "dates", item("  ")),
                one("cc", "dateTimeMap", entry("  ")),
                one("cc", "uri", quote(" https://example.invalid/a ")),
                one("cc", "colour", quote(" RED ")),
            ).flatten()
    }
}
