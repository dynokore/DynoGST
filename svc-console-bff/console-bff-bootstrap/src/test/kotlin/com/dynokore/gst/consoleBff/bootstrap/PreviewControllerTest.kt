package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptions
import com.dynokore.gst.consoleBff.application.override.OverridableRow
import com.dynokore.gst.consoleBff.application.override.OverrideAuthority
import com.dynokore.gst.consoleBff.application.override.OverrideException
import com.dynokore.gst.consoleBff.application.override.OverrideTargets
import com.dynokore.gst.consoleBff.application.override.OwnerRefusal
import com.dynokore.gst.consoleBff.application.override.OwnerReply
import com.dynokore.gst.consoleBff.application.override.PayloadOverrides
import com.dynokore.gst.consoleBff.application.override.PreviewOverride
import com.dynokore.gst.consoleBff.application.override.Release
import com.dynokore.gst.consoleBff.application.override.SubmissionOverrides
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.platform.serviceruntime.http.Problems
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.objenesis.ObjenesisStd
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** A [PreviewOverride] over ports no case reaches, for controller tests of other operations. */
internal fun unusedPreviewOverride() =
    PreviewOverride(
        { null },
        { _, _, _ -> false },
        { null },
        object : PayloadOverrides {
            override fun latestVersion(docUuid: String): OwnerReply<Long> = OwnerReply.Unavailable("unused")

            override fun override(
                docUuid: String,
                version: Long,
                code: String,
                reason: String,
            ): OwnerReply<Release> = OwnerReply.Unavailable("unused")
        },
    )

/** INV-AC-26980: ExceptionsController.getOverridePreview over the real use case and the generated catalogue. */
class PreviewControllerTest {
    private val json = JsonMapper.builder().build()
    private val id = UUID(1, 1).toString()
    private val doc = UUID(5, 5).toString()
    private val ownerRefusal =
        OwnerRefusal(409, "PAY-017", "Owner title", "BLOCK", "MANUAL", "PAYLOAD_OWNER", "owner detail text")

    private class Fakes(
        var allow: Boolean = true,
        var target: OverridableRow? = null,
        var version: OwnerReply<Long> = OwnerReply.Ok(3),
    ) {
        var reads = 0
    }

    private fun row(
        code: String,
        docUuid: String = UUID(5, 5).toString(),
        periodRef: String = "",
    ) = OverridableRow(UUID(1, 1).toString(), "E1", docUuid, periodRef, code, "OPEN")

    private fun mvc(fakes: Fakes): MockMvc {
        val payload =
            object : PayloadOverrides {
                override fun latestVersion(docUuid: String): OwnerReply<Long> {
                    fakes.reads++
                    return fakes.version
                }

                override fun override(
                    docUuid: String,
                    version: Long,
                    code: String,
                    reason: String,
                ): OwnerReply<Release> = error("the preview never writes")
            }
        val submission =
            object : SubmissionOverrides {
                override fun latestCheck(
                    entityRef: String,
                    periodRef: String,
                ): OwnerReply<String> = error("the preview never reads the submission owner")

                override fun override(
                    entityRef: String,
                    periodRef: String,
                    checkId: String,
                    reason: String,
                ): OwnerReply<Release> = error("the preview never writes")
            }
        val targets = OverrideTargets { fakes.target }
        val authority = OverrideAuthority { _, _, _ -> fakes.allow }
        return MockMvcBuilders
            .standaloneSetup(
                ExceptionsController(
                    ObjenesisStd(false).newInstance(ListExceptions::class.java),
                    OverrideException(targets, authority, payload, submission),
                    OverridesProblemMapper(),
                    PreviewOverride(targets, authority, CatalogueConsequenceTexts(), payload),
                    ObjenesisStd(false).newInstance(ResolveGroup::class.java),
                    ResolveGroupProblemMapper(),
                ),
            ).setControllerAdvice(ExceptionsProblemAdvice())
            .build()
    }

    private fun call(
        mvc: MockMvc,
        authenticated: Boolean = true,
    ): MvcResult {
        val request = get("/bff/exceptions/$id/override-preview").accept(org.springframework.http.MediaType.ALL)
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

    private fun notOffered(result: MvcResult) {
        problem(result, 409, "SRT-016")
        val b = body(result)
        b["title"].asString() shouldBe ErrorCode.SRT_016.condition
        b["severity"].asString() shouldBe ErrorCode.SRT_016.severity.name
        b["disposition"]?.asString() shouldBe ErrorCode.SRT_016.disposition?.name
        b["remediationOwner"].asString() shouldBe ErrorCode.SRT_016.owner
        b["correlationId"].asString() shouldContain "http:"
        b.has("detail") shouldBe false
        result.response.contentAsString shouldNotContain doc
    }

    @Test
    fun `INV-AC-26980 PAY-006, PAY-011 and MDM-003 give 200 with the catalogue texts and the one owner read`() {
        for (entry in listOf(ErrorCode.PAY_006, ErrorCode.PAY_011, ErrorCode.MDM_003)) {
            val fakes = Fakes(target = row(entry.code))
            val result = call(mvc(fakes))
            result.response.status shouldBe 200
            val b = body(result)
            b["exceptionId"].asString() shouldBe id
            b["docUuid"].asString() shouldBe doc
            b["docVersion"].asInt() shouldBe 3
            b["code"].asString() shouldBe entry.code
            b["requesterAuthority"]["permissionKey"].asString() shouldBe "validation.override"
            b["requesterAuthority"]["decision"].asString() shouldBe "ALLOW"
            b["approvalRule"]["kind"].asString() shouldBe "ONE_APPROVER"
            b["willTransmit"].asString() shouldBe entry.willTransmit
            b["residualRisk"].asString() shouldBe entry.residualRisk
            fakes.reads shouldBe 1
            // No role name anywhere in the answer (INV-Q-10027).
            result.response.contentAsString shouldNotContain "tax.approver"
        }
    }

    @Test
    fun `INV-AC-26980 PER-001, a TERMINAL code, RUL-007, SUB-015 and an unknown code give 409 SRT-016`() {
        val terminal = ErrorCode.entries.first { it.disposition == com.dynokore.gst.catalogue.Disposition.TERMINAL }
        for (code in listOf("PER-001", terminal.code, "RUL-007", "SUB-015", "ZZZ-999")) {
            val fakes = Fakes(target = row(code, periodRef = if (code == "PER-001") "2026-Q1" else ""))
            notOffered(call(mvc(fakes)))
            fakes.reads shouldBe 0
        }
    }

    @Test
    fun `INV-AC-26980 a denied caller gives 403 SRT-004 and an unknown exception 404 SRT-005`() {
        problem(call(mvc(Fakes(allow = false, target = row("PAY-006")))), 403, "SRT-004")
        problem(call(mvc(Fakes(target = null))), 404, "SRT-005")
    }

    @Test
    fun `INV-AC-26980 a refused owner read is relayed with the correlation id of this request`() {
        val result = call(mvc(Fakes(target = row("PAY-006"), version = OwnerReply.Refused(ownerRefusal))))
        result.response.status shouldBe 409
        val b = body(result)
        b["code"].asString() shouldBe "PAY-017"
        b["title"].asString() shouldBe "Owner title"
        b["correlationId"].asString() shouldContain "http:"
    }

    @Test
    fun `INV-AC-26980 an unavailable owner and a version outside the Int range give the closed 503`() {
        val unavailable = OwnerReply.Unavailable("owner reason: connection refused to payload-svc")
        val down = call(mvc(Fakes(target = row("PAY-006"), version = unavailable)))
        problem(down, 503, "SRT-013")
        down.response.contentAsString shouldNotContain "payload-svc"
        val big = call(mvc(Fakes(target = row("PAY-006"), version = OwnerReply.Ok(Int.MAX_VALUE.toLong() + 1))))
        problem(big, 503, "SRT-013")
        val edge = call(mvc(Fakes(target = row("PAY-006"), version = OwnerReply.Ok(Int.MAX_VALUE.toLong()))))
        edge.response.status shouldBe 200
        body(edge)["docVersion"].asInt() shouldBe Int.MAX_VALUE
    }

    @Test
    fun `INV-AC-26980 a missing principal gives the closed 401 and no use case call`() {
        val fakes = Fakes(target = row("PAY-006"))
        problem(call(mvc(fakes), authenticated = false), 401, "SRT-003")
        fakes.reads shouldBe 0
    }
}
