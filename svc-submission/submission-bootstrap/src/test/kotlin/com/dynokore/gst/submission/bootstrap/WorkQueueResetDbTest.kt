package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SubmissionDb
import com.dynokore.platform.outboxandqueue.Lane
import com.dynokore.platform.outboxandqueue.QueueEntry
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import com.dynokore.platform.outboxandqueue.WorkQueue as WorkQueuePort

/** [resetWorkQueue] against the real database the bootstrap tests share. */
class WorkQueueResetDbTest {
    private val actor = "svc:submission-svc"

    /** Every row of the queue, of all tenants, in enqueue order: tenant, partition key and state. */
    private fun rows(): List<Triple<UUID, String, String>> =
        SubmissionDb.superuser().use { connection ->
            connection
                .prepareStatement("select tenant_id, partition_key, state from submission.work_queue order by seq")
                .use { statement ->
                    val result = statement.executeQuery()
                    generateSequence {
                        if (result.next()) {
                            Triple(result.getObject(1, UUID::class.java), result.getString(2), result.getString(3))
                        } else {
                            null
                        }
                    }.toList()
                }
        }

    @Test
    fun `INV-AC-29793 the reset removes every item, a claim not yet due included`(
        @TempDir dir: Path,
    ) {
        SubmissionContext.online(dir).run { context ->
            val tenants = context.getBean(TenantContext::class.java)
            val runner = context.getBean(TransactionRunner::class.java)
            val workQueue = context.getBean(WorkQueuePort::class.java)

            fun enqueue(
                tenant: UUID,
                partitionKey: String,
            ) = tenants.bind(TenantId(tenant), actor) {
                runner.inTransaction { workQueue.enqueue(QueueEntry(partitionKey, Lane.LIVE, "{}")) }
            }

            // the table starts empty whatever earlier tests left
            resetWorkQueue()
            val claimedTenant = UUID.randomUUID()
            val claimedKey = "claimed-${UUID.randomUUID()}"
            val pendingTenant = UUID.randomUUID()
            val pendingKey = "pending-${UUID.randomUUID()}"
            enqueue(claimedTenant, claimedKey)
            enqueue(pendingTenant, pendingKey)
            val claimed = checkNotNull(workQueue.claimNext())
            (claimed.tenant to claimed.partitionKey) shouldBe (TenantId(claimedTenant) to claimedKey)
            rows() shouldBe
                listOf(
                    Triple(claimedTenant, claimedKey, "CLAIMED"),
                    Triple(pendingTenant, pendingKey, "PENDING"),
                )

            resetWorkQueue()

            rows() shouldBe emptyList()
            enqueue(claimedTenant, claimedKey)
            val first = checkNotNull(workQueue.claimNext())
            (first.tenant to first.partitionKey) shouldBe (TenantId(claimedTenant) to claimedKey)
            workQueue.claimNext() shouldBe null
        }
    }
}
