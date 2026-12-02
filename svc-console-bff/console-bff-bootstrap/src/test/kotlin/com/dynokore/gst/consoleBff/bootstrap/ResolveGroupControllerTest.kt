package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptions
import com.dynokore.gst.consoleBff.application.override.OverrideException
import com.dynokore.gst.consoleBff.application.override.OwnerRefusal
import com.dynokore.gst.consoleBff.application.override.OwnerReply
import com.dynokore.gst.consoleBff.application.override.PreviewOverride
import com.dynokore.gst.consoleBff.application.resolvegroup.BoundaryResult
import com.dynokore.gst.consoleBff.application.resolvegroup.BulkCommand
import com.dynokore.gst.consoleBff.application.resolvegroup.BulkOutcome
import com.dynokore.gst.consoleBff.application.resolvegroup.MasterdataBulk
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroupAuthority
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroupOutcome
import com.dynokore.gst.consoleBff.application.resolvegroup.SubmissionBoundary
import com.dynokore.gst.consoleBff.application.resolvegroup.SubmittedMember
import com.dynokore.platform.serviceruntime.http.Problems
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.objenesis.ObjenesisStd
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** INV-AC-21324: ExceptionsController.resolveGroup over the real use case with fake ports. */
class ResolveGroupControllerTest {
    private val json = JsonMapper.builder().build()
    private val strictMapper = JsonMapper.builder().addModule(ResolveGroupJacksonModule()).build()
    private val key = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
    private val doc = UUID(7, 7).toString()
    private val owner =
        OwnerRefusal(422, "MDM-003", "Owner title", "BLOCK", "MANUAL", "MASTERDATA_OWNER", "owner detail")

    private class Fakes(
        var allow: Boolean = true,
        var boundary: OwnerReply<BoundaryResult> = OwnerReply.Ok(BoundaryResult(1, 0, emptyList())),
        var bulk: OwnerReply<BulkOutcome> = OwnerReply.Ok(BulkOutcome(1, 0)),
    ) {
        var authorityCalls = 0
        var boundaryCalls = 0
        var bulkCalls = 0
        var seenEntity: String? = null
        var seenTenant: String? = null
        var seenUser: String? = null
        var seenKey: String? = null
        var seenCommand: BulkCommand? = null
    }

    private fun mvc(fakes: Fakes): MockMvc {
        val authority =
            ResolveGroupAuthority { tenant, user, entity ->
                fakes.authorityCalls++
                fakes.seenTenant = tenant
                fakes.seenUser = user
                fakes.seenEntity = entity
                fakes.allow
            }
        val boundary =
            SubmissionBoundary {
                fakes.boundaryCalls++
                fakes.boundary
            }
        val bulk =
            MasterdataBulk { command ->
                fakes.bulkCalls++
                fakes.seenKey = command.idempotencyKey
                fakes.seenCommand = command
                fakes.bulk
            }
        return MockMvcBuilders
            .standaloneSetup(
                ExceptionsController(
                    ObjenesisStd(false).newInstance(ListExceptions::class.java),
                    ObjenesisStd(false).newInstance(OverrideException::class.java),
                    OverridesProblemMapper(),
                    ObjenesisStd(false).newInstance(PreviewOverride::class.java),
                    ResolveGroup(authority, boundary, bulk),
                    ResolveGroupProblemMapper(),
                ),
            ).setControllerAdvice(ExceptionsProblemAdvice())
            .setMessageConverters(StringHttpMessageConverter(), JacksonJsonHttpMessageConverter(strictMapper))
            .build()
    }

    private fun payload(docs: String = "\"$doc\"") =
        """{"errorCode":"MDM-003","counterpartyRef":"C1","docUuids":[$docs],""" +
            """"resolvedIdentifiers":[{"scheme":"UEN","value":"201912345A"}],"evidenceRef":"EV-1"}"""

    private fun call(
        mvc: MockMvc,
        content: String = payload(),
        header: String? = key,
        authenticated: Boolean = true,
        entity: String = "E1",
    ): MvcResult {
        val request =
            post("/bff/entities/$entity/group-resolutions")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.ALL)
                .content(content)
        if (header != null) request.header("Idempotency-Key", header)
        if (authenticated) {
            request.requestAttr(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "U1")
            request.requestAttr(ConsoleSessionFilter.TENANT_ATTRIBUTE, "T1")
        }
        return mvc.perform(request).andReturn()
    }

    private fun body(result: MvcResult): JsonNode = json.readTree(result.response.contentAsString)

    private fun problem(
        result: MvcResult,
        status: Int,
        code: String,
    ) {
        result.response.status shouldBe status
        result.response.contentType shouldContain Problems.CONTENT_TYPE
        body(result)["code"].asString() shouldBe code
    }

    @Test
    fun `INV-AC-21324 Resolved gives 200 with the owner's counts`() {
        val fakes = Fakes(bulk = OwnerReply.Ok(BulkOutcome(3, 2)))
        val result = call(mvc(fakes))
        result.response.status shouldBe 200
        body(result)["resolvedCount"].asInt() shouldBe 3
        body(result)["unchangedCount"].asInt() shouldBe 2
    }

    @Test
    fun `INV-AC-21324 the use case receives the path entity, the key as received and the request attributes`() {
        val fakes = Fakes()
        call(mvc(fakes), header = key.uppercase(), entity = "E9").response.status shouldBe 200
        fakes.seenEntity shouldBe "E9"
        fakes.seenTenant shouldBe "T1"
        fakes.seenUser shouldBe "U1"
        fakes.seenKey shouldBe key.uppercase()
        fakes.seenCommand!!.docUuids shouldBe listOf(doc)
    }

    @Test
    fun `INV-AC-21324 an entityRef or principal in the body is never used`() {
        val fakes = Fakes()
        val content = payload().dropLast(1) + ""","entityRef":"EVIL","tenantId":"T9","userId":"U9"}"""
        call(mvc(fakes), content = content).response.status shouldBe 200
        fakes.seenEntity shouldBe "E1"
        fakes.seenTenant shouldBe "T1"
        fakes.seenUser shouldBe "U1"
    }

    @Test
    fun `INV-AC-21324 GroupSubmitted gives 409 SRT-015 with integer submittedCount and this request's correlation`() {
        val second = UUID(8, 8).toString()
        val members = listOf(SubmittedMember(doc, "SENT"), SubmittedMember(second, "ACKNOWLEDGED"))
        val fakes = Fakes(boundary = OwnerReply.Ok(BoundaryResult(2, 2, members)))
        val consistent = call(mvc(fakes), content = payload("\"$doc\",\"$second\""))
        problem(consistent, 409, "SRT-015")
        val b = body(consistent)
        b["submittedCount"].isInt shouldBe true
        b["submittedCount"].asInt() shouldBe 2
        b["correlationId"].asString() shouldContain "http:"
        fakes.bulkCalls shouldBe 0
    }

    @Test
    fun `INV-AC-21324 TooMany maps to 413 SRT-014, a list over the contract bound is refused first`() {
        val answer = ResolveGroupProblemMapper().refusal(ResolveGroupOutcome.TooMany, "http:test")!!
        answer.status shouldBe 413
        json.readTree(answer.body)["code"].asString() shouldBe "SRT-014"
        json.readTree(answer.body)["correlationId"].asString() shouldBe "http:test"
        val many = (1..5001).joinToString(",") { "\"${UUID(1, it.toLong())}\"" }
        val fakes = Fakes()
        problem(call(mvc(fakes), content = payload(many)), 400, "SRT-001")
        fakes.boundaryCalls shouldBe 0
    }

    @Test
    fun `INV-AC-21324 Invalid gives 400 SRT-001`() {
        val fakes = Fakes()
        problem(
            call(mvc(fakes), content = payload().replace("\"counterpartyRef\":\"C1\"", "\"counterpartyRef\":\" \"")),
            400,
            "SRT-001",
        )
        fakes.boundaryCalls shouldBe 0
    }

    @Test
    fun `INV-AC-21324 Forbidden gives 403 SRT-004`() {
        val fakes = Fakes(allow = false)
        problem(call(mvc(fakes)), 403, "SRT-004")
        fakes.boundaryCalls shouldBe 0
    }

    @Test
    fun `INV-AC-21324 Relayed gives the owner status and the relay envelope with this request's correlation id`() {
        val fakes = Fakes(bulk = OwnerReply.Refused(owner))
        val result = call(mvc(fakes))
        problem(result, 422, "MDM-003")
        val b = body(result)
        b["title"].asString() shouldBe "Owner title"
        b["severity"].asString() shouldBe "BLOCK"
        b["detail"].asString() shouldBe "owner detail"
        b["correlationId"].asString() shouldContain "http:"
        result.response.contentAsString shouldBe
            Problems
                .renderRelayed(
                    com.dynokore.platform.serviceruntime.http.RelayedRefusal(
                        422,
                        "MDM-003",
                        "Owner title",
                        "BLOCK",
                        "MANUAL",
                        "MASTERDATA_OWNER",
                        "owner detail",
                    ),
                    b["correlationId"].asString(),
                ).body
    }

    @Test
    fun `INV-AC-21324 Unavailable gives 503 SRT-013 with no member of the owner's text`() {
        val fakes = Fakes(bulk = OwnerReply.Unavailable("owner reason: connection refused to masterdata-svc"))
        val result = call(mvc(fakes))
        problem(result, 503, "SRT-013")
        result.response.contentAsString shouldNotContain "owner reason"
        result.response.contentAsString shouldNotContain "masterdata-svc"
        val boundaryDown = call(mvc(Fakes(boundary = OwnerReply.Unavailable("submission reason"))))
        problem(boundaryDown, 503, "SRT-013")
        boundaryDown.response.contentAsString shouldNotContain "submission reason"
    }

    @Test
    fun `INV-AC-21324 a missing or malformed Idempotency-Key gives 400 SRT-001 and no port is called`() {
        for (bad in listOf(null, "", " ", "not-a-uuid", "1-1-1-1-1", key.dropLast(1), key + "0", "{$key}", " $key")) {
            val fakes = Fakes()
            io.kotest.assertions.withClue("header <$bad>") { problem(call(mvc(fakes), header = bad), 400, "SRT-001") }
            fakes.authorityCalls shouldBe 0
            fakes.boundaryCalls shouldBe 0
            fakes.bulkCalls shouldBe 0
        }
    }

    @Test
    fun `INV-AC-21324 a docUuids member that is not a UUID gives 400 SRT-001 and no port is called`() {
        for (bad in listOf(
            "not-a-uuid",
            "1-1-1-1-1",
            "",
            doc.dropLast(1),
            doc + "0",
            "AAAAAAAAAAAAAAAAAAAAAA==",
            "AAAAAAAAAAAAAAAAAAAAAAAA",
        )) {
            val fakes = Fakes()
            problem(call(mvc(fakes), content = payload("\"$bad\"")), 400, "SRT-001")
            fakes.authorityCalls shouldBe 0
            fakes.boundaryCalls shouldBe 0
            fakes.bulkCalls shouldBe 0
        }
    }

    @Test
    fun `INV-AC-21324 a docUuids member that is a number, null, object or nested list gives 400 SRT-001`() {
        for (bad in listOf("5", "null", "{}", "[\"$doc\"]", "true")) {
            val fakes = Fakes()
            problem(call(mvc(fakes), content = payload(bad)), 400, "SRT-001")
            fakes.authorityCalls shouldBe 0
        }
    }

    @Test
    fun `INV-AC-21324 canonical UUID text in either case is accepted and the module is scoped to this request type`() {
        val fakes = Fakes()
        call(mvc(fakes), content = payload("\"${doc.uppercase()}\"")).response.status shouldBe 200
        // Other types keep the default UUID reading: the mix-in is on ResolveGroupRequest alone.
        val other = strictMapper.readValue("\"AAAAAAAAAAAAAAAAAAAAAA==\"", UUID::class.java)
        other.toString().length shouldBe 36
    }

    @Test
    fun `INV-AC-21324 the configuration publishes the strict module`() {
        ResolveGroupConfiguration().resolveGroupJacksonModule().moduleName shouldBe "resolveGroupStrictDocUuids"
    }

    @Test
    fun `INV-AC-21324 a body that misses a required member gives 400 SRT-001 and no port is called`() {
        for (member in listOf("errorCode", "counterpartyRef", "docUuids", "resolvedIdentifiers", "evidenceRef")) {
            val fakes = Fakes()
            val tree = json.readTree(payload()) as tools.jackson.databind.node.ObjectNode
            tree.remove(member)
            problem(call(mvc(fakes), content = tree.toString()), 400, "SRT-001")
            fakes.authorityCalls shouldBe 0
        }
        problem(call(mvc(Fakes()), content = "not json"), 400, "SRT-001")
    }

    @Test
    fun `INV-AC-21324 a request without a session gives 401 SRT-003 and no port is called`() {
        val fakes = Fakes()
        problem(call(mvc(fakes), authenticated = false), 401, "SRT-003")
        fakes.authorityCalls shouldBe 0
    }
}
