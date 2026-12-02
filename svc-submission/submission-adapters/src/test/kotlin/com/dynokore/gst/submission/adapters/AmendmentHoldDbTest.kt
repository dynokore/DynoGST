package com.dynokore.gst.submission.adapters

import com.dynokore.gst.submission.adapters.persistence.JooqAmendmentHoldStore
import com.dynokore.gst.submission.adapters.persistence.JooqDespatchHistory
import com.dynokore.gst.submission.adapters.persistence.JooqInFlightStore
import com.dynokore.gst.submission.adapters.persistence.JooqSubmissionStore
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.Submission
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.SubmissionAttempt
import com.dynokore.gst.submission.application.amendment.AmendmentHolds
import com.dynokore.gst.submission.application.amendment.DecideBaseline
import com.dynokore.gst.submission.application.amendment.DespatchHistory
import com.dynokore.gst.submission.application.arrival.CodeRaising
import com.dynokore.gst.submission.application.arrival.CodeSignals
import com.dynokore.gst.submission.application.arrival.RaisedCode
import com.dynokore.gst.submission.application.arrival.RaisedCodes
import com.dynokore.gst.submission.application.arrival.RegisteredDocument
import com.dynokore.gst.submission.application.arrival.RegisteredDocuments
import com.dynokore.gst.submission.application.queue.CatalogueEntry
import com.dynokore.gst.submission.application.queue.EnqueueResult
import com.dynokore.gst.submission.application.queue.ErrorCatalogue
import com.dynokore.gst.submission.application.queue.ReleaseResult
import com.dynokore.gst.submission.application.queue.SubmissionQueue
import com.dynokore.gst.submission.domain.amendment.EarlierVersion
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.outboxandqueue.ClaimedItem
import com.dynokore.platform.outboxandqueue.QueueEntry
import com.dynokore.platform.outboxandqueue.WorkQueue
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * A version with a SUB-015 amendment hold row is never queued, released or listed as waiting, the despatch history
 * counts an attempt from either source, and the runtime role can only select and insert hold rows (INV-REQ-577,
 * INV-AC-30715). The real adapters over the database as `submission_runtime`.
 */
class AmendmentHoldDbTest {
    private val connection =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).also { it.autoCommit = false }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val bound = ThreadLocal<UUID>()
    private val tenants =
        object : TenantContext {
            override fun current(): TenantId = TenantId(checkNotNull(bound.get()))

            override fun currentActor(): String? = null

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T {
                bound.set(tenant.value)
                try {
                    return block()
                } finally {
                    bound.remove()
                }
            }
        }
    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                SignedBindings.bind(connection, checkNotNull(bound.get()))
                return try {
                    block().also { connection.commit() }
                } catch (e: Throwable) {
                    connection.rollback()
                    throw e
                }
            }
        }
    private val entries = mutableListOf<QueueEntry>()
    private val workQueue =
        object : WorkQueue {
            override fun enqueue(entry: QueueEntry): Long = entries.add(entry).let { entries.size.toLong() }

            override fun claimNext(): ClaimedItem? = null

            override fun payloadOf(item: ClaimedItem): String = error("not used")

            override fun complete(item: ClaimedItem) = Unit

            override fun release(item: ClaimedItem) = Unit
        }
    private val tenant = UUID.randomUUID()
    private val otherTenant = UUID.randomUUID()
    private val id = TenantId(tenant)
    private val versions = JooqInFlightStore(dsl)
    private val holds = JooqAmendmentHoldStore(dsl)
    private val history = JooqDespatchHistory(dsl)

    /** A baseline decision over in-memory ports and an empty history: every version is a first submission. */
    private val emptyBaseline =
        DecideBaseline(
            object : DespatchHistory {
                override fun versionsBelow(
                    tenant: TenantId,
                    docUuid: String,
                    version: Int,
                ): List<EarlierVersion> = emptyList()
            },
            object : AmendmentHolds {
                override fun insert(
                    tenant: TenantId,
                    docUuid: String,
                    version: Int,
                    holdId: UUID,
                    entityRef: String,
                    code: String,
                    raisedAt: Instant,
                ) = error("not used")
            },
            object : RegisteredDocuments {
                override fun find(
                    tenant: TenantId,
                    docUuid: String,
                ): RegisteredDocument? = null
            },
            CodeRaising(
                ErrorCatalogue { CatalogueEntry(it, "Tax operations", null) },
                object : RaisedCodes {
                    override fun append(
                        tenant: TenantId,
                        raised: RaisedCode,
                        raisedAt: Instant,
                    ): Boolean = error("not used")
                },
                object : CodeSignals {
                    override fun stage(raised: RaisedCode) = error("not used")
                },
                Clock.systemUTC(),
            ),
            Clock.systemUTC(),
        ) { UUID.randomUUID() }

    private val submissions =
        SubmissionQueue(tenants, runner, JooqSubmissionStore(dsl), versions, workQueue, emptyBaseline)
    private val sub = Submission.SUBMISSION_
    private val att = SubmissionAttempt.SUBMISSION_ATTEMPT
    private val at = Instant.parse("2026-12-01T10:00:00Z")

    @AfterEach
    fun cleanUp() {
        connection.close()
        SubmissionDb.superuser().use { c ->
            c.createStatement().use {
                it.execute("delete from submission.amendment_hold where tenant_id = '$tenant'")
                it.execute("delete from submission.submission_attempt where tenant_id = '$tenant'")
                it.execute("delete from submission.submission where tenant_id = '$tenant'")
            }
        }
    }

    private fun <T> asTenant(block: () -> T): T = tenants.bind(id, "test", block)

    private fun <T> inTx(block: () -> T): T = asTenant { runner.inTransaction(block) }

    /** Doc UUIDs are real UUIDs; [first] sorts before every other one. */
    private fun doc(first: Boolean = false): String =
        (if (first) "00000000" else "ffffffff") + UUID.randomUUID().toString().drop(8)

    private fun seed(
        doc: String,
        version: Int = 1,
        state: String = "READY",
        attemptCount: Int = 0,
    ) = inTx {
        dsl
            .insertInto(sub)
            .set(sub.TENANT_ID, tenant)
            .set(sub.DOC_UUID, doc)
            .set(sub.VERSION, version)
            .set(sub.STATE, state)
            .set(sub.ENTITY_REF, "E1")
            .set(sub.SUBMISSION_TYPE, "TYPE_1B")
            .set(sub.RETRY_FAILURES, 0)
            .set(sub.ATTEMPT_COUNT, attemptCount)
            .execute()
    }

    private fun attempt(
        doc: String,
        version: Int,
        number: Int,
        requestedAt: Instant,
    ) = inTx {
        dsl
            .insertInto(att)
            .set(att.TENANT_ID, tenant)
            .set(att.DOC_UUID, doc)
            .set(att.VERSION, version)
            .set(att.ATTEMPT_NUMBER, number)
            .set(att.CORRELATION_ID, UUID.randomUUID())
            .set(att.REQUESTED_AT, requestedAt.atOffset(ZoneOffset.UTC))
            .execute()
    }

    private fun hold(
        doc: String,
        version: Int = 1,
    ) = inTx { holds.insert(id, doc, version, UUID.randomUUID(), "E1", "SUB-015", at) }

    private fun stateOf(
        doc: String,
        version: Int = 1,
    ): String? =
        inTx {
            dsl
                .select(sub.STATE)
                .from(sub)
                .where(sub.DOC_UUID.eq(doc))
                .and(sub.VERSION.eq(version))
                .fetchOne(sub.STATE)
        }

    private fun waiting(limit: Int = 100): List<String> = inTx { versions.waitingDocUuids(id, limit) }

    private fun below(
        doc: String,
        version: Int,
    ): List<EarlierVersion> = inTx { history.versionsBelow(id, doc, version) }

    private fun count(): Int =
        connection.createStatement().use { s ->
            s.executeQuery("select count(*) from submission.amendment_hold").use { r ->
                r.next()
                r.getInt(1)
            }
        }

    @Test
    fun `INV-AC-30715 a a held READY version is never enqueued or released and stays READY with no queue item`() {
        val d = doc()
        seed(d)
        hold(d)

        asTenant { submissions.enqueue(d, 1) } shouldBe EnqueueResult.AmendmentHeld
        asTenant { submissions.releaseNext(d) } shouldBe ReleaseResult.NothingToRelease

        stateOf(d) shouldBe "READY"
        entries shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30715 b the waiting read omits a held document that sorts first and lists the unheld one`() {
        val held = doc(first = true)
        val unheld = doc()
        seed(held)
        seed(unheld)
        hold(held)

        waiting(limit = 1) shouldBe listOf(unheld)
    }

    @Test
    fun `INV-AC-30715 c a hold on version 2 or on another document does not hold version 1`() {
        val d = doc()
        val other = doc()
        seed(d, 1)
        seed(d, 2)
        seed(other)
        hold(d, 2)
        hold(other)

        asTenant { submissions.releaseNext(d) } shouldBe ReleaseResult.Released(1)

        stateOf(d, 1) shouldBe "QUEUED"
        stateOf(d, 2) shouldBe "READY"
        stateOf(other) shouldBe "READY"
    }

    @Test
    fun `INV-AC-30715 d the runtime role cannot update or delete a hold and another tenant reads none`() {
        val d = doc()
        seed(d)
        hold(d)

        listOf(
            "update submission.amendment_hold set entity_ref = 'E2'",
            "delete from submission.amendment_hold",
        ).forEach { statement ->
            val e =
                shouldThrow<Exception> {
                    inTx { connection.createStatement().use { it.executeUpdate(statement) } }
                }
            (e as? java.sql.SQLException)?.sqlState shouldBe "42501"
        }
        inTx { count() } shouldBe 1

        tenants.bind(TenantId(otherTenant), "test") { runner.inTransaction { count() } } shouldBe 0
    }

    @Test
    fun `INV-AC-30715 e the despatch history lists the versions below with states, counts and latest request times`() {
        val d = doc()
        seed(d, 1, "SENT", attemptCount = 2)
        attempt(d, 1, 1, at)
        attempt(d, 1, 2, at.plusSeconds(60))
        seed(d, 2, "CANCELLED")
        seed(d, 3)

        below(d, 3) shouldBe
            listOf(
                EarlierVersion(1, LifecycleState.SENT, 2, at.plusSeconds(60)),
                EarlierVersion(2, LifecycleState.CANCELLED, 0, null),
            )
    }

    @Test
    fun `INV-AC-30715 f a counter without a row and a row without a counter each count as an attempt`() {
        val d = doc()
        seed(d, 1, "SENT", attemptCount = 1)
        seed(d, 2, "CANCELLED", attemptCount = 0)
        attempt(d, 2, 1, at)
        seed(d, 3)

        below(d, 3) shouldBe
            listOf(
                EarlierVersion(1, LifecycleState.SENT, 1, null),
                EarlierVersion(2, LifecycleState.CANCELLED, 1, at),
            )
    }
}
