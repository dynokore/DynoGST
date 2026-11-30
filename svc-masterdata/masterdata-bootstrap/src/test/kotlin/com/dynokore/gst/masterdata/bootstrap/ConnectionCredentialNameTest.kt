package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.adapters.persistence.JooqCallRecords
import com.dynokore.gst.masterdata.application.connection.ConnectionStore
import com.dynokore.gst.masterdata.application.connection.ConnectionTester
import com.dynokore.gst.masterdata.application.connection.CredentialGate
import com.dynokore.gst.masterdata.application.connection.EvaluateConnectionStatus
import com.dynokore.gst.masterdata.application.connection.RotationSettings
import com.dynokore.gst.masterdata.domain.connection.ConnectionRecord
import com.dynokore.gst.masterdata.domain.connection.EnvironmentTag
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import com.dynokore.platform.serviceruntime.binding.Secret
import com.dynokore.platform.serviceruntime.binding.SecretRef
import com.dynokore.platform.serviceruntime.binding.SecretStore
import com.dynokore.platform.tenancykernel.TransactionRunner
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.BeanFactoryAware
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import com.dynokore.gst.masterdata.application.connection.SecretStore as RotationSecretStore

/**
 * INV-AC-30479 (INV-T-30480; INV-REQ-834 behavior 4): the connection test and the rotation read a secret only as a
 * name in the connection secret directory. The real context over real PostgreSQL and the real
 * [MountedFileSecretStore]. Only the connection tester and the rotation read are given the recording wrapper: both
 * are rebuilt by their production bean methods, so the reads of the other parts of the service are not counted.
 */
class ConnectionCredentialNameTest {
    private val connections = "/internal/v1/masterdata/connections"

    private data class Answer(
        val status: Int,
        val body: String,
    ) {
        val node: JsonNode get() = JsonMapper.builder().build().readTree(body)
    }

    /** Records every reference asked for, then reads it from the real mounted store. */
    private class RecordingSecretStore : SecretStore {
        val asked = CopyOnWriteArrayList<String>()
        lateinit var delegate: SecretStore

        override fun read(ref: SecretRef): Secret {
            asked += ref.value
            return delegate.read(ref)
        }
    }

    private class RecordingWiring(
        private val secrets: RecordingSecretStore,
    ) : BeanPostProcessor,
        BeanFactoryAware {
        private lateinit var beans: BeanFactory
        val replaced = CopyOnWriteArrayList<String>()

        override fun setBeanFactory(beanFactory: BeanFactory) {
            beans = beanFactory
        }

        override fun postProcessAfterInitialization(
            bean: Any,
            beanName: String,
        ): Any {
            val replacement: Any =
                when {
                    beanName == "rotationSecretStore" && bean is RotationSecretStore -> {
                        ConnectionHealthUseCases().rotationSecretStore(secrets)
                    }

                    beanName == "connectionTester" && bean is ConnectionTester -> {
                        ConnectionUseCases().connectionTester(
                            secrets,
                            get(Clock::class.java),
                            get(CredentialGate::class.java),
                            get(JooqCallRecords::class.java),
                            get(EvaluateConnectionStatus::class.java),
                            get(TransactionRunner::class.java),
                        )
                    }

                    else -> {
                        return bean
                    }
                }
            replaced += beanName
            return replacement
        }

        private fun <T : Any> get(type: Class<T>): T = beans.getBean(type)
    }

    /** The endpoint of the records: it keeps the Authorization header of every request. */
    private class Endpoint : AutoCloseable {
        val requests = CopyOnWriteArrayList<List<String>>()
        private val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server ->
                server.createContext("/") { exchange ->
                    requests += exchange.requestHeaders["Authorization"].orEmpty().toList()
                    exchange.sendResponseHeaders(OK, -1)
                    exchange.close()
                }
                server.start()
            }
        val url: String get() = "http://127.0.0.1:${server.address.port}/check"

        override fun close() = server.stop(0)

        private companion object {
            const val OK = 200
        }
    }

    private class Subject(
        val env: RegistryEnv,
        val secrets: RecordingSecretStore,
        val endpoint: Endpoint,
    )

    private fun subject(block: Subject.() -> Unit) {
        val secrets = RecordingSecretStore()
        val wiring = RecordingWiring(secrets)
        Endpoint().use { endpoint ->
            runRegistry(
                customize = { runner: WebApplicationContextRunner ->
                    runner
                        .withPropertyValues(
                            "masterdata.installation-environment=SANDBOX",
                            "masterdata.connections.overlap=PT1H",
                        ).withInitializer { context ->
                            val root =
                                Path.of(
                                    checkNotNull(
                                        context.environment.getProperty("gst.bindings.secret-store.mount-root"),
                                    ),
                                )
                            // a hidden file that exists, so only the name rule keeps it from being read
                            val hidden = root.resolve("masterdata-connection/.hidden")
                            Files.writeString(hidden, "hidden-sentinel-value")
                            hidden.toFile().deleteOnExit()
                            secrets.delegate = MountedFileSecretStore(root)
                        }.withBean(RecordingWiring::class.java, { wiring })
                },
            ) { env ->
                assertThat(env.context.getBean(RotationSettings::class.java).overlap).isEqualTo(Duration.ofHours(1))
                assertThat(wiring.replaced).containsExactlyInAnyOrder("rotationSecretStore", "connectionTester")
                assertMount(secrets.delegate)
                Subject(env, secrets, endpoint).block()
            }
        }
    }

    /** The given of the criterion: the connection secret and the three other secrets, all with distinct values. */
    private fun assertMount(mounted: SecretStore) {
        val values =
            listOf(
                "masterdata-connection/${TestSecrets.CONNECTION_CREDENTIAL_REF}",
                "db/masterdata_runtime",
                "tenancy/binding-key-current",
                "masterdata/register-suggestion-cursor-key",
            ).map { mounted.read(SecretRef(it)).reveal() }
        assertThat(values).doesNotHaveDuplicates().allSatisfy { assertThat(it).isNotBlank() }
    }

    private fun Subject.call(
        method: String,
        path: String,
        body: String = "{}",
    ): Answer =
        env.ce.inTenant(OPERATOR) {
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
                    .webAppContextSetup(env.context.sourceApplicationContext as WebApplicationContext)
                    .build()
                    .perform(builder)
                    .andReturn()
                    .response
            Answer(response.status, response.contentAsString)
        }

    /** Writes a record through the connection store, so a reference of any form can be stored. */
    private fun Subject.stored(
        credentialRef: String,
        externalService: String,
    ): String {
        val store = env.context.getBean(ConnectionStore::class.java)
        val tx = env.context.getBean(TransactionRunner::class.java)
        return env.ce.inTenant(OPERATOR) {
            tx.inTransaction {
                val ref = store.nextRef()
                store.save(
                    ConnectionRecord(
                        ref,
                        externalService,
                        endpoint.url,
                        credentialRef,
                        EnvironmentTag.SANDBOX,
                        "masterdata-svc",
                    ),
                )
                ref
            }
        }
    }

    private fun Subject.test(ref: String) = call("POST", "$connections/$ref/connection-tests")

    private fun Subject.assertRefused(ref: String) {
        val answer = test(ref)
        assertThat(answer.status).isEqualTo(200)
        assertThat(answer.node.get("classification").asString()).isEqualTo("AUTHENTICATION_REFUSED")
        assertThat(answer.node.get("detail").asString()).isEqualTo("CREDENTIAL-REFUSED")
    }

    private fun Subject.rows(table: String) =
        env.count("select count(*) from masterdata.$table where tenant_id = '{tenant}'::uuid")

    @Test
    fun `INV-AC-30479 rejects a rotation to a path reference`() =
        subject {
            val ref = stored(TestSecrets.CONNECTION_CREDENTIAL_REF, "CHECK_GST_REGISTER")
            val mapper = JsonMapper.builder().build()
            listOf(
                "db/masterdata_runtime",
                "../db/masterdata_runtime",
                "masterdata-connection/test-credential",
                "tenancy/binding-key-current",
                ".hidden",
                "..",
                "test-credential ",
                "test-credential\n",
            ).forEach { credentialRef ->
                val body =
                    mapper.writeValueAsString(
                        mapOf("credentialRef" to credentialRef, "credentialExpiresAt" to "2027-01-01T00:00:00Z"),
                    )
                val answer = call("POST", "$connections/$ref/credential-rotations", body)
                val shown = mapper.writeValueAsString(credentialRef)
                assertThat(answer.status).`as`(shown).isEqualTo(400)
                assertThat(answer.node.get("code").asString()).`as`(shown).isEqualTo("SRT-001")
                assertThat(rows("credential_state")).`as`(shown).isZero()
                assertThat(rows("credential_expiry")).`as`(shown).isZero()
                assertThat(
                    call("GET", "$connections/$ref")
                        .node
                        .get("credentialRef")
                        .asString(),
                ).`as`(shown).isEqualTo(TestSecrets.CONNECTION_CREDENTIAL_REF)
                assertThat(secrets.asked).`as`(shown).isEmpty()
            }
            assertThat(endpoint.requests).isEmpty()
        }

    @Test
    fun `INV-AC-30479 reads no secret and sends no request for a stored path reference`() =
        subject {
            val path = stored("db/masterdata_runtime", "CHECK_GST_REGISTER")
            assertRefused(path)
            assertThat(secrets.asked).isEmpty()
            assertThat(endpoint.requests).isEmpty()

            // a well-formed name that exists only outside the connection directory
            val outside = stored("register-suggestion-cursor-key", "DIRECTORY")
            assertRefused(outside)
            assertThat(secrets.asked).containsExactly("masterdata-connection/register-suggestion-cursor-key")
            assertThat(endpoint.requests).isEmpty()
        }

    @Test
    fun `INV-AC-30479 sends only the connection secret of the named reference`() =
        subject {
            val ref = stored(TestSecrets.CONNECTION_CREDENTIAL_REF, "RATE_SOURCE")
            val answer = test(ref)
            assertThat(answer.status).isEqualTo(200)
            assertThat(answer.node.get("classification").asString()).isEqualTo("SUCCESS")
            assertThat(endpoint.requests).containsExactly(listOf("Bearer ${TestSecrets.CONNECTION_SECRET}"))
            assertThat(secrets.asked).containsExactly("masterdata-connection/${TestSecrets.CONNECTION_CREDENTIAL_REF}")
        }
}
