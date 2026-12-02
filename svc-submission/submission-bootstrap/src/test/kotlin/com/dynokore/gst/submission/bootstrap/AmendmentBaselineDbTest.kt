package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Submission
import com.dynokore.gst.submission.application.queue.NewAttempt
import com.dynokore.gst.submission.application.queue.WaitingSweeper
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

/**
 * INV-REQ-577 behaviour 4, cases 2 and 3, in the running service: the enqueue funnel decides the baseline case on
 * arrival and on release. Real database, the composed beans, the real `PayloadReady` handler and sweeper.
 */
class AmendmentBaselineDbTest {
    private inner class Kit(
        context: ApplicationContext,
    ) {
        val f = OutcomeFixture(context)
        val handler: EventHandler = context.getBean("payloadReadyHandler", EventHandler::class.java)
        val tenant: UUID = UUID.randomUUID()

        fun doc(): String = UUID.randomUUID().toString()

        /** Seeds version 1 of [doc] in [state] with [attempts] attempt rows and a register entry. */
        fun seedWithHistory(
            doc: String,
            state: LifecycleState,
            attempts: Int,
        ) {
            val ack = if (state == LifecycleState.ACKNOWLEDGED) "ACK-1" else null
            f.seed(tenant, doc, state, attempts = attempts, ack = ack)
            repeat(attempts) { n ->
                f.asTenant(tenant) {
                    f.store.insertAttempt(
                        TenantId(tenant),
                        NewAttempt(doc, 1, n + 1, f.payload, UUID.randomUUID(), Instant.parse("2026-11-01T09:00:00Z")),
                    )
                }
            }
            f.register(tenant, doc)
        }

        fun arrive(
            doc: String,
            version: Int,
            payload: ByteArray = "<Invoice v$version/>".toByteArray(),
        ) {
            f.asTenant(tenant) { handler.handle(envelope(doc, version, payload)) }
        }

        fun sweep() = WaitingSweeper({ listOf(TenantId(tenant)) }, f.scope, f.versions, f.queue).sweep()

        fun state(
            doc: String,
            version: Int,
        ): String = f.stateOf(tenant, doc, version)

        fun payloadOf(
            doc: String,
            version: Int,
        ): ByteArray =
            f.asTenant(tenant) {
                checkNotNull(
                    f.dsl
                        .select(Submission.SUBMISSION_.PAYLOAD_BYTES)
                        .from(Submission.SUBMISSION_)
                        .where(Submission.SUBMISSION_.DOC_UUID.eq(doc))
                        .and(Submission.SUBMISSION_.VERSION.eq(version))
                        .fetchSingle(Submission.SUBMISSION_.PAYLOAD_BYTES),
                )
            }

        /** Version 2 is held with SUB-015 and nothing else was written for it. */
        fun assertHeldOnly(doc: String) {
            state(doc, 2) shouldBe "READY"
            f.holds(tenant, doc) shouldBe listOf(2 to "SUB-015")
            f.raisedCodes(tenant, doc) shouldBe listOf(2 to "SUB-015")
            f.itemStates(tenant, doc).shouldBeEmpty()
            f.attempts(tenant, doc).count { it.version == 2 } shouldBe 0
            f.outboxTypes(tenant, doc).none { it.contains("AmendmentComparisonRequested") } shouldBe true
        }

        fun envelope(
            doc: String,
            version: Int,
            payload: ByteArray,
        ): Envelope {
            val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload))
            return Envelope(
                id = EventId(UUID.randomUUID().toString()),
                source = "/gst/payload-svc",
                type = "com.dynokore.gst.payload.PayloadReady.v1",
                subject = doc,
                time = Instant.parse("2026-10-19T08:00:00Z"),
                tenant = TenantId(tenant),
                entity = EntityRef("E-001"),
                docUuid = DocUuid(UUID.fromString(doc)),
                transactionDate = LocalDate.parse("2026-10-19"),
                docSequence = null,
                instanceId = "payload-svc-0",
                correlation = CorrelationId("corr-1"),
                causation = CausationId("cause-1"),
                dataJson =
                    """{"docUuid":"$doc","version":$version,"docsequence":1,"submissionType":"2",
                    |"specificationVersion":"1.0","payloadBytes":"${Base64.getEncoder().encodeToString(payload)}",
                    |"payloadSha256":"$sha"}
                    """.trimMargin(),
            )
        }
    }

    private fun run(
        dir: Path,
        block: Kit.() -> Unit,
    ) {
        SubmissionContext.online(dir).run { context -> Kit(context).block() }
    }

    @Test
    fun `INV-AC-30716 arrival of version 2 after a dead-lettered version 1 holds it with SUB-015`(
        @TempDir dir: Path,
    ) = run(dir) {
        val u = doc()
        seedWithHistory(u, LifecycleState.DEAD_LETTERED, 1)

        arrive(u, 2)

        state(u, 1) shouldBe "DEAD_LETTERED"
        assertHeldOnly(u)
    }

    @Test
    fun `INV-AC-30716 version 2 waiting behind an in-flight version is held on release and a second sweep adds nothing`(
        @TempDir dir: Path,
    ) = run(dir) {
        val u = doc()
        seedWithHistory(u, LifecycleState.SENT, 1)
        arrive(u, 2)
        state(u, 2) shouldBe "READY"
        f.holds(tenant, u).shouldBeEmpty()
        f.raisedCodes(tenant, u).shouldBeEmpty()

        f.asTenant(tenant) {
            f.dsl
                .update(Submission.SUBMISSION_)
                .set(Submission.SUBMISSION_.STATE, "DEAD_LETTERED")
                .where(Submission.SUBMISSION_.DOC_UUID.eq(u))
                .and(Submission.SUBMISSION_.VERSION.eq(1))
                .execute() shouldBe 1
        }
        sweep()

        state(u, 1) shouldBe "DEAD_LETTERED"
        assertHeldOnly(u)

        sweep()

        assertHeldOnly(u)
    }

    @Test
    fun `INV-AC-30716 version 3 cancels the held version 2 and is held under its own hold`(
        @TempDir dir: Path,
    ) = run(dir) {
        val u = doc()
        seedWithHistory(u, LifecycleState.DEAD_LETTERED, 1)
        arrive(u, 2)

        arrive(u, 3)

        state(u, 2) shouldBe "CANCELLED"
        state(u, 3) shouldBe "READY"
        f.holds(tenant, u) shouldBe listOf(2 to "SUB-015", 3 to "SUB-015")
        f.raisedCodes(tenant, u) shouldBe listOf(2 to "SUB-015", 3 to "SUB-015")
        f.itemStates(tenant, u).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30716 an acknowledged version 1 is case 1 and version 2 is queued without a hold`(
        @TempDir dir: Path,
    ) = run(dir) {
        val u = doc()
        seedWithHistory(u, LifecycleState.ACKNOWLEDGED, 1)

        arrive(u, 2)

        state(u, 2) shouldBe "QUEUED"
        f.itemStates(tenant, u) shouldBe listOf("PENDING")
        f.holds(tenant, u).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30432 a version 1 rejected with one attempt makes version 2 a first submission`(
        @TempDir dir: Path,
    ) = run(dir) {
        val u = doc()
        seedWithHistory(u, LifecycleState.REJECTED, 1)
        val bytes = "<Other v2/>".toByteArray()

        arrive(u, 2, bytes)

        state(u, 1) shouldBe "REJECTED"
        state(u, 2) shouldBe "QUEUED"
        state(u, 2) shouldNotBe "CANCELLED"
        f.itemStates(tenant, u) shouldBe listOf("PENDING")
        payloadOf(u, 2).contentEquals(bytes) shouldBe true
        f.holds(tenant, u).shouldBeEmpty()
        f.raisedCodes(tenant, u).none { it.second == "ING-012" } shouldBe true
        f.outboxTypes(tenant, u).none { it.contains("AmendmentComparisonRequested") } shouldBe true
    }
}
