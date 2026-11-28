package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.catalogue.ErrorCode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.time.LocalDate
import java.util.UUID

/**
 * INV-T-28563: the review gate as served. The real context and routes, and an `importRates` request that is sent
 * exactly as written: no helper adds a `dryRunId`. INV-REQ-506.
 */
internal class RateDryRunServedTest : RateImportHarness() {
    private fun RegistryEnv.send(
        path: String,
        content: String,
    ): Answer =
        ce.inTenant(OPERATOR) {
            val response =
                MockMvcBuilders
                    .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                    .build()
                    .perform(
                        MockMvcRequestBuilders
                            .post("/internal/v1/masterdata/exchange-rates/$path")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(content),
                    ).andReturn()
                    .response
            Answer(response.status, response.contentAsString)
        }

    private fun RegistryEnv.dryRun(content: String): String {
        val answer = send("import/dry-runs", content)
        assertThat(answer.status).describedAs(answer.body).isEqualTo(200)
        return answer.node.get("dryRunId").asString()
    }

    private fun naming(
        dryRunId: String,
        content: String,
    ) = """{"dryRunId":"$dryRunId",""" + content.removePrefix("{")

    private fun RegistryEnv.outboxRows(): Int =
        count("select count(*) from masterdata.outbox where tenant_id = '{tenant}'::uuid")

    private fun RegistryEnv.assertNothingWritten(
        answer: Answer,
        case: String,
        outboxBefore: Int,
    ) {
        assertThat(answer.status).describedAs("$case: ${answer.body}").isEqualTo(422)
        assertThat(answer.code).describedAs(case).isEqualTo(ErrorCode.MDM_019.code)
        assertThat(rateRows("MAS")).describedAs(case).isZero()
        assertThat(loadedEvents()).describedAs(case).isZero()
        assertThat(outboxRows()).describedAs(case).isEqualTo(outboxBefore)
        assertThat(importRecords()).describedAs(case).isZero()
    }

    private fun refusedRequests(
        file: String,
        reviewed: String,
        ofAnotherFile: String,
    ): Map<String, String> {
        val oneCharacterOff = reviewed.dropLast(1) + if (reviewed.last() == '0') '1' else '0'
        return linkedMapOf(
            "no dryRunId" to file,
            "an empty dryRunId" to naming("", file),
            "a blank dryRunId" to naming(" ", file),
            "an unknown dryRunId" to naming("RDR-unknown", file),
            "a look-alike dryRunId" to naming(oneCharacterOff, file),
            "the dry run of another file" to naming(ofAnotherFile, file),
        )
    }

    @Test
    fun `INV-AC-28562 the served importRates applies a file only when it names the dry run of that file`() =
        run { env ->
            val d0 = env.businessDate()
            val entity = env.entity()
            env.elect(entity, "MAS", "DAILY", d0)
            env.approve(d0, "MAS")
            // a file that the file rules accept
            val file = body("MAS", d0, d0.plusDays(1) to "1.35", d0.plusDays(2) to "1.36", entity = entity)
            val reviewed = env.dryRun(file)
            val otherFile: LocalDate = d0.plusDays(3)
            val ofAnotherFile = env.dryRun(body("MAS", d0, otherFile to "1.37", entity = entity))
            val outboxBefore = env.outboxRows()
            refusedRequests(file, reviewed, ofAnotherFile).forEach { (case, content) ->
                env.assertNothingWritten(env.send("import", content), case, outboxBefore)
            }

            val applied = env.send("import", naming(reviewed, file))
            assertThat(applied.status).describedAs(applied.body).isEqualTo(201)
            assertThat(env.rateRows("MAS")).isEqualTo(2)
            assertThat(env.loadedEvents()).isEqualTo(1)
            assertThat(env.outboxRows()).isGreaterThan(outboxBefore)
            assertThat(env.importRecords()).isEqualTo(1)
            assertThat(
                env.count(
                    "select count(*) from masterdata.rate_import where tenant_id = '{tenant}'::uuid " +
                        "and dry_run_id = '$reviewed'",
                ),
            ).isEqualTo(1)
        }
}
