package com.dynokore.gst.masterdata.bootstrap

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * INV-AC-30854 (INV-T-30857; INV-REQ-834 behavior 5; RFC 6750 section 5.3, NIST SP 800-53 SC-8): the connection tester
 * the production composition builds tests over TLS, and sends nothing to a server whose certificate the process does
 * not trust, nor to the target of a redirect. The real context over real PostgreSQL and the certification-kit register
 * simulator behind two test-only TLS fronts on the loopback address. Certificate and host name verification are on.
 */
class ConnectionTlsWiringTest {
    private val connections = "/internal/v1/masterdata/connections"

    private data class Answer(
        val status: Int,
        val body: String,
    ) {
        val node: JsonNode get() = JsonMapper.builder().build().readTree(body)
    }

    private fun RegistryEnv.call(
        method: String,
        path: String,
        body: String = "{}",
    ): Answer =
        ce.inTenant(OPERATOR) {
            val builder =
                if (method == "POST") {
                    MockMvcRequestBuilders
                        .post(path)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                } else {
                    MockMvcRequestBuilders.get(path)
                }
            val response =
                MockMvcBuilders
                    .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                    .build()
                    .perform(builder)
                    .andReturn()
                    .response
            Answer(response.status, response.contentAsString)
        }

    private fun RegistryEnv.create(
        service: String,
        endpoint: String,
    ): String {
        val answer =
            call(
                "POST",
                connections,
                """{"externalService":"$service","endpoint":"$endpoint",""" +
                    """"credentialRef":"${TestSecrets.CONNECTION_CREDENTIAL_REF}",""" +
                    """"environmentTag":"SANDBOX","ownerService":"masterdata-svc"}""",
            )
        assertThat(answer.status).isEqualTo(201)
        return answer.node.get("connectionRef").asString()
    }

    private fun RegistryEnv.test(ref: String): JsonNode {
        val answer = call("POST", "$connections/$ref/connection-tests")
        assertThat(answer.status).isEqualTo(200)
        return answer.node
    }

    @Test
    fun `INV-AC-30854 tests over TLS, refuses an untrusted certificate and does not follow a redirect`() =
        TestTls.withFronts { trusted, untrusted ->
            runRegistry(
                customize = { it.withPropertyValues("masterdata.installation-environment=SANDBOX") },
            ) { env ->
                val register = Simulators.register
                assertThat(register.calls()).isZero()

                // the first: the trusted https front
                val first = env.create("CHECK_GST_REGISTER", "${trusted.baseUrl}/lookup/${Simulators.UEN_REGISTERED}")
                assertThat(env.test(first).get("classification").asString()).isEqualTo("SUCCESS")
                assertThat(register.calls()).isEqualTo(1)

                // the second: a certificate the process does not trust; nothing reaches the simulator
                val second = env.create("DIRECTORY", "${untrusted.baseUrl}/lookup/${Simulators.UEN_REGISTERED}")
                assertThat(env.test(second).get("classification").asString()).isEqualTo("UNREACHABLE")
                assertThat(register.calls()).isEqualTo(1)
                assertThat(untrusted.forwarded).isEmpty()

                // the third: the trusted front answers 302 to its second path; the tester does not follow it
                val third = env.create("RATE_SOURCE", "${trusted.baseUrl}${TlsSimulatorFront.REDIRECT_PATH}")
                val answer = env.test(third)
                assertThat(answer.get("classification").asString()).isEqualTo("UNEXPECTED_RESPONSE")
                assertThat(answer.get("detail").asString()).isEqualTo("HTTP-302")
                assertThat(trusted.secondPathRequests).isEmpty()
                assertThat(register.calls()).isEqualTo(1)
            }
        }
}
