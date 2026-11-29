package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Outbox
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.VersionFailure
import com.dynokore.gst.submission.application.queue.FailureSignals
import com.dynokore.gst.submission.application.queue.SentResult
import com.dynokore.gst.submission.application.queue.SubmissionFailure
import com.dynokore.gst.submission.application.queue.TransportResult
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.gst.submission.domain.transitions.RejectionReason
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** The composed `FailureSignals` bean writes the failure fact and `SubmissionFailed` together (INV-AC-29876). */
class FailureFactsWiringDbTest {
    private val type = "com.dynokore.gst.submission.SubmissionFailed.v1"

    private fun run(
        dir: Path,
        block: (OutcomeFixture, FailureSignals, Clock) -> Unit,
    ) {
        SubmissionContext.online(dir).run { context ->
            block(
                OutcomeFixture(context),
                context.getBean(FailureSignals::class.java),
                context.getBean(Clock::class.java),
            )
        }
    }

    private fun OutcomeFixture.failures(
        tenant: UUID,
        doc: String,
    ) = asTenant(tenant) {
        dsl
            .selectFrom(VersionFailure.VERSION_FAILURE)
            .where(VersionFailure.VERSION_FAILURE.DOC_UUID.eq(doc))
            .orderBy(VersionFailure.VERSION_FAILURE.SEQ)
            .fetch()
            .toList()
    }

    private fun OutcomeFixture.events(
        tenant: UUID,
        doc: String,
    ): Int =
        asTenant(tenant) {
            dsl.fetchCount(
                Outbox.OUTBOX,
                Outbox.OUTBOX.DOC_UUID
                    .eq(UUID.fromString(doc))
                    .and(Outbox.OUTBOX.TYPE.eq(type)),
            )
        }

    private fun failure(doc: String) = SubmissionFailure.of(doc, 1, LifecycleState.REJECTED, "X-999", null)

    @Test
    fun `INV-AC-29876 the bean writes the failure row and the SubmissionFailed outbox row`(
        @TempDir dir: Path,
    ) = run(dir) { f, signals, clock ->
        val tenant = UUID.randomUUID()
        val doc = UUID.randomUUID().toString()
        f.seed(tenant, doc, LifecycleState.REJECTED)
        val before = clock.instant()

        f.asTenant(tenant) { signals.stage(failure(doc)) }

        val row = f.failures(tenant, doc).single()
        listOf(row.tenantId, row.version, row.state, row.code, row.entityRef, row.periodRef) shouldBe
            listOf(tenant, 1, "REJECTED", "X-999", "E-001", null)
        val raised = checkNotNull(row.raisedAt).toInstant()
        // the column holds microseconds, so the lower bound is widened by one millisecond
        (raised >= before.minusMillis(1) && raised <= clock.instant().plusMillis(1)) shouldBe true
        f.events(tenant, doc) shouldBe 1
    }

    @Test
    fun `INV-AC-29876 a rollback after the bean leaves no failure row and no outbox row`(
        @TempDir dir: Path,
    ) = run(dir) { f, signals, _ ->
        val tenant = UUID.randomUUID()
        val doc = UUID.randomUUID().toString()
        // committed as REJECTED, so a writer outside the outcome transaction would find the state and keep its rows
        f.seed(tenant, doc, LifecycleState.REJECTED)

        runCatching {
            f.asTenant(tenant) {
                signals.stage(failure(doc))
                error("outcome refused")
            }
        }.exceptionOrNull()?.message shouldBe "outcome refused"

        f.failures(tenant, doc) shouldBe emptyList()
        f.events(tenant, doc) shouldBe 0
    }

    @Test
    fun `INV-AC-29876 a rejection and a dead letter of the attempt outcome each store one failure row`(
        @TempDir dir: Path,
    ) = run(dir) { f, _, _ ->
        val tenant = UUID.randomUUID()
        val rejected = UUID.randomUUID().toString()
        f.queued(tenant, rejected)
        f.applier().apply(
            (f.worker.takeNext() as SentResult.Sent).dispatch,
            TransportResult.Rejected(listOf(RejectionReason("SUB-003", null, "bad")), "r".toByteArray()),
        )
        val dead = UUID.randomUUID().toString()
        f.queued(tenant, dead)
        val cycle = f.cycle(FakeTransport(TransportResult.TransientFailure("X-998", "t".toByteArray())))
        cycle.runOnce() shouldBe true
        f.failures(tenant, dead) shouldBe emptyList()
        f.clock.now = f.clock.now.plus(Duration.ofHours(1))
        f.dueRunner { listOf(TenantId(tenant)) }.runOnce(f.clock.now)
        // no retry boundary is left, so the second transient failure is a dead letter
        f.boundary = null
        cycle.runOnce() shouldBe true

        f.stateOf(tenant, dead, 1) shouldBe "DEAD_LETTERED"
        f.failures(tenant, rejected).map { it.state to it.code } shouldBe listOf("REJECTED" to "SUB-003")
        f.failures(tenant, dead).map { it.state to it.code } shouldBe listOf("DEAD_LETTERED" to "X-998")
    }
}
