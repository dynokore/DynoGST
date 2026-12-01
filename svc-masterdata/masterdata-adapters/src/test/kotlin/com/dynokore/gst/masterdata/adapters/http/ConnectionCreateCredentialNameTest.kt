package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.adapters.connection.InstallationEnvironment
import com.dynokore.gst.masterdata.adapters.persistence.JooqCredentialExpiries
import com.dynokore.gst.masterdata.application.connection.CallRecords
import com.dynokore.gst.masterdata.application.connection.ConnectionStore
import com.dynokore.gst.masterdata.application.connection.CreateConnection
import com.dynokore.gst.masterdata.application.connection.CredentialStateStore
import com.dynokore.gst.masterdata.application.connection.GetConnection
import com.dynokore.gst.masterdata.application.connection.GetConnectionHealth
import com.dynokore.gst.masterdata.application.connection.HealthPorts
import com.dynokore.gst.masterdata.application.connection.RotateCredential
import com.dynokore.gst.masterdata.application.connection.RotationPorts
import com.dynokore.gst.masterdata.application.connection.RotationSettings
import com.dynokore.gst.masterdata.application.connection.SecretStore
import com.dynokore.gst.masterdata.application.connection.TestConnection
import com.dynokore.gst.masterdata.contract.model.CreateConnectionRequest
import com.dynokore.gst.masterdata.domain.connection.ConnectionRecord
import com.dynokore.gst.masterdata.domain.connection.EnvironmentTag
import com.dynokore.gst.masterdata.domain.connection.HealthSettings
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** INV-AC-30486: createConnection stores a credential reference only when it is a name (INV-REQ-834 behavior 4). */
class ConnectionCreateCredentialNameTest {
    private object Tx : TransactionRunner {
        override fun <T> inTransaction(block: () -> T): T = block()
    }

    /** Records every call, so a refusal can prove that the store was not touched. */
    private class RecordingStore : ConnectionStore {
        val calls = mutableListOf<String>()
        val saved = mutableListOf<ConnectionRecord>()

        override fun find(connectionRef: String): ConnectionRecord? {
            calls += "find"
            return null
        }

        override fun findByServiceAndTag(
            externalService: String,
            environmentTag: EnvironmentTag,
        ): ConnectionRecord? {
            calls += "findByServiceAndTag"
            return saved.firstOrNull { it.externalService == externalService && it.environmentTag == environmentTag }
        }

        override fun save(record: ConnectionRecord) {
            calls += "save"
            saved += record
        }

        override fun nextRef(): String {
            calls += "nextRef"
            return "CON-${saved.size + 1}"
        }
    }

    private val store = RecordingStore()
    private val expiries = mutableListOf<String>()
    private var actor: String? = "USR-1"

    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = error("not used")

            override fun currentActor(): String? = actor

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    /** A port the create path never touches: any call fails the test. */
    private inline fun <reified T : Any> unused(): T =
        T::class.java.cast(
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                error("unused port called: ${method.name}")
            },
        )

    private val controller =
        ConnectionsController(
            create = CreateConnection(Tx, store, { it.value == "USR-1" }, { ref, _, _ -> expiries += ref }),
            read = GetConnection(Tx, store, { true }),
            test = TestConnection(Tx, store, { _, _ -> error("unused") }, { true }),
            health =
                GetConnectionHealth(
                    Tx,
                    HealthPorts(store, unused<CallRecords>()),
                    { _, _ -> true },
                    HealthSettings(Duration.ofMinutes(5), 3, Duration.ofMinutes(1), 95),
                    Clock.systemUTC(),
                ),
            rotate =
                RotateCredential(
                    Tx,
                    RotationPorts(store, unused<CredentialStateStore>(), unused<SecretStore>()) { _, _, _ -> },
                    { _, _ -> true },
                    RotationSettings(Duration.ofMinutes(10)),
                    Clock.systemUTC(),
                ),
            extras =
                HealthExtras(
                    Tx,
                    JooqCredentialExpiries(DSL.using(SQLDialect.POSTGRES)),
                    unused<CredentialStateStore>(),
                    store,
                ),
            tenants = tenants,
            installation = InstallationEnvironment { "PRODUCTION" },
            clock = Clock.systemUTC(),
        )

    private fun request(
        credentialRef: String,
        service: CreateConnectionRequest.ExternalService = CreateConnectionRequest.ExternalService.DIRECTORY,
    ) = CreateConnectionRequest(
        externalService = service,
        endpoint = "https://api.example.sg",
        credentialRef = credentialRef,
        environmentTag = CreateConnectionRequest.EnvironmentTag.PRODUCTION,
        ownerService = "masterdata-svc",
        credentialExpiresAt = OffsetDateTime.of(2027, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
    )

    private fun create(request: CreateConnectionRequest) = controller.createConnection(UUID.randomUUID(), request)

    @Test
    fun `INV-AC-30486 refuses another form and stores nothing`() {
        val others =
            listOf(
                "db/masterdata_runtime",
                "../db/masterdata_runtime",
                "masterdata-connection/test-credential",
                "tenancy/binding-key-current",
                ".hidden",
                "..",
                "test-credential ",
                "test-credential\n",
                "a".repeat(101),
            )
        for (value in others) {
            val refusal = assertThrows(ApiRefusal::class.java, { create(request(value)) }, "value: [$value]")
            assertEquals(ClosedErrorCode.CONTRACT_VIOLATION, refusal.code)
            assertEquals("SRT-001", refusal.code.code)
        }
        assertEquals(emptyList<String>(), store.calls, "no lookup, no reference allocation, no save")
        assertEquals(emptyList<String>(), expiries, "no credential expiry is recorded")
    }

    @Test
    fun `INV-AC-30486 stores a name unchanged`() {
        val names =
            listOf(
                CreateConnectionRequest.ExternalService.DIRECTORY to "test-credential",
                CreateConnectionRequest.ExternalService.CHECK_GST_REGISTER to "SECRET-REG-PROD",
                CreateConnectionRequest.ExternalService.RATE_SOURCE to "a".repeat(100),
            )
        for ((service, name) in names) {
            val answer = create(request(name, service))
            assertEquals(201, answer.statusCode.value())
            assertEquals(name, answer.body?.credentialRef)
        }
        assertEquals(names.map { it.second }, store.saved.map { it.credentialRef })
        assertTrue(expiries.size == 3)
    }

    @Test
    fun `INV-AC-30486 refuses an unpermitted caller before the name check`() {
        actor = "USR-2"
        val refusal = assertThrows(ApiRefusal::class.java) { create(request("db/masterdata_runtime")) }
        assertEquals(ClosedErrorCode.ACCESS_DENIED, refusal.code)
        assertEquals("SRT-004", refusal.code.code)
        assertEquals(emptyList<String>(), store.calls)
        assertEquals(emptyList<String>(), expiries)
    }
}
