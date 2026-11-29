package com.dynokore.gst.masterdata.bootstrap

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * INV-T-29741: `getCounterpartyImportDryRun` answers only the principal that started the dry run (API-17). The real
 * context and routes over a real PostgreSQL.
 */
internal class CounterpartyDryRunReadTest {
    private val json = JsonMapper.builder().build()
    private val route = "/internal/v1/masterdata/counterparties/import/dry-runs"
    private val nobody = "IDN-NOBODY"

    private data class Answer(
        val status: Int,
        val body: String,
    )

    /** A stored dry run and the values of its record that no refusal may carry. */
    private data class Started(
        val id: String,
        val recordValues: List<String>,
    )

    private fun CounterpartyEnv.send(
        actor: String,
        request: MockHttpServletRequestBuilder,
    ): Answer =
        inTenant(actor) {
            val response =
                MockMvcBuilders
                    .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                    .build()
                    .perform(request)
                    .andReturn()
                    .response
            Answer(response.status, response.contentAsString)
        }

    private fun CounterpartyEnv.read(
        actor: String,
        dryRunId: String,
    ): Answer = send(actor, MockMvcRequestBuilders.get("$route/{id}", dryRunId))

    private fun CounterpartyEnv.start(actor: String): Started {
        val fileHash = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "")
        val party = unique("CP")
        // an invalid UEN, so the stored result names the row in its rejected rows
        val body =
            """{"fileHash":"$fileHash","rowCount":1,"rows":[{"counterpartyRef":"$party","uen":"5301234X",""" +
                """"legalName":"ACME","addressLine1":"1 Raffles Place","postalCode":"048616"}]}"""
        val answer =
            send(
                actor,
                MockMvcRequestBuilders
                    .post(route)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body),
            )
        assertThat(answer.status).describedAs(answer.body).isEqualTo(200)
        val id = json.readTree(answer.body).get("dryRunId").asString()
        return Started(id, listOf(id, fileHash, party, actor, "SUCCEEDED", "startedAt", "rejectedRows"))
    }

    private fun assertStarterReads(
        answer: Answer,
        started: Started,
    ) {
        assertThat(answer.status).describedAs(answer.body).isEqualTo(200)
        val status = json.readTree(answer.body)
        assertThat(status.get("dryRunId").asString()).isEqualTo(started.id)
        assertThat(status.get("state").asString()).isEqualTo("SUCCEEDED")
        assertThat(status.get("result").get("dryRunId").asString()).isEqualTo(started.id)
        assertThat(status.get("result").get("rowCount").asInt()).isEqualTo(1)
    }

    private fun withoutCorrelation(answer: Answer): ObjectNode {
        val node = json.readTree(answer.body) as ObjectNode
        assertThat(node.remove("correlationId")).describedAs(answer.body).isNotNull()
        return node
    }

    @Test
    fun `INV-AC-29740 only the starter reads a dry run, every other reader gets the 404 of an unknown id`() =
        runCounterparty { env ->
            val started = env.start(OPERATOR)
            assertStarterReads(env.read(OPERATOR, started.id), started)

            val unknownId = "DRY-" + UUID.randomUUID()
            val unknown = env.read(OPERATOR, unknownId)
            assertThat(unknown.status).describedAs(unknown.body).isEqualTo(404)
            assertThat(json.readTree(unknown.body).get("code").asString()).isEqualTo("SRT-005")
            val notFound = withoutCorrelation(unknown)

            // the other tenant is read by the starter's own id: only the tenant differs
            val refused =
                linkedMapOf(
                    "another principal holding the permission" to env.read(TestPermissions.OTHER_OPERATOR, started.id),
                    "the starter's id with a trailing space" to
                        env.read(TestPermissions.LOOKALIKE_OPERATOR, started.id),
                    "the same principal in another tenant" to env.anotherTenant().read(OPERATOR, started.id),
                    "another principal in another tenant" to
                        env.anotherTenant().read(TestPermissions.OTHER_OPERATOR, started.id),
                )
            refused.forEach { (case, answer) ->
                assertThat(answer.status).describedAs("$case: ${answer.body}").isEqualTo(404)
                assertThat(withoutCorrelation(answer)).describedAs(case).isEqualTo(notFound)
                started.recordValues.forEach { assertThat(answer.body).describedAs(case).doesNotContain(it) }
            }
        }

    @Test
    fun `INV-AC-29740 a starter whose id begins with the reader's id is still another principal`() =
        runCounterparty { env ->
            // IDN-OPERATOR is a prefix of IDN-OPERATOR-2: only whole-string equality refuses this read
            val started = env.start(TestPermissions.OTHER_OPERATOR)
            assertStarterReads(env.read(TestPermissions.OTHER_OPERATOR, started.id), started)

            val answer = env.read(OPERATOR, started.id)
            assertThat(answer.status).describedAs(answer.body).isEqualTo(404)
            assertThat(json.readTree(answer.body).get("code").asString()).isEqualTo("SRT-005")
            started.recordValues.forEach { assertThat(answer.body).doesNotContain(it) }
        }

    @Test
    fun `INV-AC-29740 a principal without the permission gets 403 SRT-004 whether or not the dry run is visible`() =
        runCounterparty { env ->
            val started = env.start(OPERATOR)
            val refused =
                linkedMapOf(
                    "a stored dry run" to env.read(nobody, started.id),
                    "an unknown id" to env.read(nobody, "DRY-" + UUID.randomUUID()),
                    "from another tenant" to env.anotherTenant().read(nobody, started.id),
                )
            refused.forEach { (case, answer) ->
                assertThat(answer.status).describedAs("$case: ${answer.body}").isEqualTo(403)
                assertThat(json.readTree(answer.body).get("code").asString()).describedAs(case).isEqualTo("SRT-004")
                started.recordValues.forEach { assertThat(answer.body).describedAs(case).doesNotContain(it) }
            }
        }
}
