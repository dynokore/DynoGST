package com.dynokore.gst.tenancy.bootstrap

import com.dynokore.gst.tenancy.contract.model.EntityResponse
import com.dynokore.gst.tenancy.syncedge.EntityFactsIdentity
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.tenancykernel.TenantId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Two concurrent goLive calls, and two concurrent suspendEntity calls, for one entity over HTTP through the filter
 * chain of service-runtime, over PostgreSQL (INV-REQ-963). The interleaving is forced, not timed: a separate
 * owner-connection transaction holds the row lock of the entity until two other database sessions wait on a lock, so
 * both calls are inside their transition at the same time. The pause between two reads of `pg_stat_activity` proves
 * nothing; the case passes only on the observed count, and fails when [WAIT_LIMIT] ends first.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LifecycleConcurrencyHttpTest {
    private class HttpAnswer(
        val status: Int,
        val body: String,
    )

    private val http = HttpClient.newHttpClient()
    private val json = JsonMapper.builder().build()
    private lateinit var dir: Path
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var lab: Lab

    @BeforeAll
    fun start() {
        dir = Files.createTempDirectory("inv-t-29445-")
        context =
            BoundaryFixture.startServlet(
                dir,
                listOf(EntityFactsIdentity::class.java, GoLiveAuditHttpTest.CoveredPorts::class.java),
                arrayOf(
                    "service-runtime.workload-identity.callers[0].service=console-bff",
                    "service-runtime.workload-identity.callers[0].subject=sa-console-bff",
                    "management.server.port=0",
                ),
                javaClass.classLoader,
            )
        val env = ProfileEnv(context)
        lab = Lab(env, CertificationEnv(env, TopicLog()), ElectionEnv(env), Ports(), Clock.systemUTC())
    }

    @AfterAll
    fun stop() {
        context.close()
        dir.toFile().deleteRecursively()
    }

    /** A DRAFT entity whose gate is met; the caller of every call is [ADMIN]. */
    private fun scenario(block: (EntityResponse) -> Unit) =
        lab.env.withGroup(1) { tenant: TenantId, _, entities ->
            val entity = entities.single()
            lifecycleReady(lab, entity)
            EntityFactsIdentity.principal =
                EndUserPrincipal("user-a", tenant, setOf(EntityRef(entity.entityRef)))
            assertThat(storedState(entity)).isEqualTo("DRAFT")
            block(entity)
        }

    private fun post(
        entity: EntityResponse,
        action: String,
        body: String,
    ): HttpAnswer {
        val port = context.environment.getProperty("local.server.port")
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$ENTITIES/${entity.entityRef}/$action"))
                .timeout(WAIT_LIMIT)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-Flow-Context", FIXED_FLOW_CONTEXT)
                .header("X-Workload-Token", "token-console-bff")
                .header("Authorization", "Bearer ${EntityFactsIdentity.TOKEN}")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).let { HttpAnswer(it.statusCode(), it.body()) }
    }

    private fun goLive(entity: EntityResponse) = post(entity, "go-live", """{"secondConfirmationBy":"$APPROVER"}""")

    private fun suspend(entity: EntityResponse) = post(entity, "suspend", """{"reason":"pause"}""")

    /**
     * Starts [call] twice, each with its own Idempotency-Key, while the owner connection holds the row of [entity],
     * and releases the row only after two other sessions of this database wait on a lock.
     */
    private fun raceBehindRowLock(
        entity: EntityResponse,
        call: () -> HttpAnswer,
    ): List<HttpAnswer> {
        val executor = Executors.newFixedThreadPool(CALLS)
        try {
            val calls =
                BoundaryFixture.asSuperuser { owner ->
                    owner.autoCommit = false
                    try {
                        owner.prepareStatement("select ref from tenancy.entity where ref = ? for update").use { s ->
                            s.setString(1, entity.entityRef)
                            s.executeQuery().use { check(it.next()) { "no entity row to lock" } }
                        }
                        val started = List(CALLS) { executor.submit<HttpAnswer> { call() } }
                        awaitLockWaiters(backendPid(owner), started)
                        started
                    } finally {
                        owner.rollback()
                    }
                }
            return calls.map { it.get(WAIT_LIMIT.toSeconds(), TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun backendPid(connection: java.sql.Connection): Int =
        connection.prepareStatement("select pg_backend_pid()").use { s ->
            s.executeQuery().use {
                it.next()
                it.getInt(1)
            }
        }

    /**
     * Waits until exactly [CALLS] sessions other than the lock owner and this reader wait on a lock. The reader is an
     * autocommit connection of its own: inside one transaction PostgreSQL keeps the first view of `pg_stat_activity`.
     */
    private fun awaitLockWaiters(
        ownerPid: Int,
        calls: List<Future<HttpAnswer>>,
    ) = BoundaryFixture.asSuperuser { reader ->
        reader
            .prepareStatement(
                "select count(*) from pg_stat_activity where datname = current_database() " +
                    "and wait_event_type = 'Lock' and pid <> pg_backend_pid() and pid <> ?",
            ).use { s ->
                s.setInt(1, ownerPid)
                val deadline = System.nanoTime() + WAIT_LIMIT.toNanos()
                var waiting: Int
                do {
                    waiting =
                        s.executeQuery().use {
                            it.next()
                            it.getInt(1)
                        }
                    if (waiting != CALLS) Thread.sleep(POLL_MILLIS)
                } while (waiting != CALLS && System.nanoTime() < deadline)
                assertThat(waiting)
                    .describedAs(
                        "sessions waiting on a lock; answered: %s",
                        calls.filter { it.isDone }.map { done -> done.get().let { "${it.status} ${it.body}" } },
                    ).isEqualTo(CALLS)
            }
    }

    private fun actions(entity: EntityResponse) = auditRows(entity, "").map { it.get("action")?.asString() }

    /** Both calls answer 200 with [state]; the state, one audit entry [action] and one profile change are written. */
    private fun assertWrittenOnce(
        entity: EntityResponse,
        state: String,
        action: String,
        call: () -> HttpAnswer,
    ) {
        val audits = actions(entity)
        val changes = profileEventRows(entity).size

        val answers = raceBehindRowLock(entity, call)

        assertThat(answers.map { it.status }).describedAs(answers.joinToString { it.body }).containsExactly(200, 200)
        assertThat(answers.map { json.readTree(it.body).get("lifecycleState")?.asString() })
            .containsExactly(state, state)
        assertThat(storedState(entity)).isEqualTo(state)
        val newChanges = profileEventRows(entity).drop(changes)
        val newAudits = actions(entity).drop(audits.size)
        assertThat(listOf(newAudits.size, newChanges.size))
            .describedAs("new audit entries %s, new profile changes %s", newAudits, newChanges)
            .isEqualTo(listOf(1, 1))
        assertThat(newAudits).containsExactly(action)
    }

    @Test
    fun `INV-AC-29442 two concurrent goLive calls write the state, the audit entry and the profile change once`() =
        scenario { entity ->
            assertWrittenOnce(entity, "LIVE", "entity.went-live") { goLive(entity) }
        }

    @Test
    fun `INV-AC-29442 two concurrent suspendEntity calls write the state, the audit entry and the change once`() =
        scenario { entity ->
            val live = goLive(entity)
            assertThat(live.status).describedAs(live.body).isEqualTo(200)
            assertThat(storedState(entity)).isEqualTo("LIVE")

            assertWrittenOnce(entity, "SUSPENDED", "entity.suspended") { suspend(entity) }
        }

    private companion object {
        const val ENTITIES = "/internal/v1/tenancy/entities"
        const val CALLS = 2
        const val POLL_MILLIS = 20L
        val WAIT_LIMIT: Duration = Duration.ofSeconds(30)
    }
}
