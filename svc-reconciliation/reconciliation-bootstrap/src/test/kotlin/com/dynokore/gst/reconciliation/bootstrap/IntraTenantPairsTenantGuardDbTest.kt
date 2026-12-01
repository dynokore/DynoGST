package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.gst.reconciliation.adapters.persistence.JooqRunReadModel
import com.dynokore.gst.reconciliation.application.run.DocumentLineFacts
import com.dynokore.gst.reconciliation.application.run.DocumentVersionFacts
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.gst.reconciliation.application.run.StoredPairDocument
import com.dynokore.gst.reconciliation.domain.boxes.Direction
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-31593 (INV-T-31594, INV-REQ-740): the pairing reader bean of the composed service reads through the
 * tenant-guarded DSLContext bean. The reader is never built by hand, so the guard cannot be bypassed.
 */
class IntraTenantPairsTenantGuardDbTest {
    private val actor = "svc:reconciliation-svc"
    private val entity = "E1"
    private val period = "P1"
    private val docUuid = "00000000-0000-4000-8000-000000000001"

    private fun facts() =
        DocumentVersionFacts(
            docUuid = docUuid,
            version = 1,
            docsequence = 1L,
            periodRef = period,
            transactionDate = LocalDate.of(2026, 2, 10),
            scopeVerdict = "SUBMITTABLE",
            notSubmittableReason = null,
            direction = Direction.SALE,
            currency = "SGD",
            exchangeRate = null,
            sgdTotalExcludingTax = null,
            sgdTotalTax = null,
            lines = listOf(DocumentLineFacts(1, "SR", BigDecimal(100), BigDecimal(9))),
            sellerUen = "201912345K",
            buyerUen = "T08XX1234A",
        )

    private fun read(
        dir: Path,
        t1: UUID,
        t2: UUID,
    ): Pair<List<StoredPairDocument>, List<StoredPairDocument>> {
        lateinit var result: Pair<List<StoredPairDocument>, List<StoredPairDocument>>
        ReconciliationContext.online(dir).run { context ->
            val scope = context.getBean(TenantScope::class.java)
            val runner = context.getBean(TransactionRunner::class.java)
            val dsl = context.getBean(DSLContext::class.java)
            val reader = context.getBean(PairingRecordsReader::class.java)
            scope.bind(TenantId(t1), actor) {
                runner.inTransaction { JooqRunReadModel(dsl).recordVersion(t1.toString(), entity, facts()) }
            }
            val one =
                scope.bind(TenantId(t1), actor) {
                    runner.inTransaction { reader.documents(t1.toString(), entity, period, null, 10) }
                }
            val two =
                scope.bind(TenantId(t2), actor) {
                    runner.inTransaction { reader.documents(t2.toString(), entity, period, null, 10) }
                }
            result = one to two
        }
        return result
    }

    @Test
    fun `INV-AC-31593 the guarded reader returns the stored document of the bound tenant and nothing of another`(
        @TempDir dir: Path,
    ) {
        val (one, two) = read(dir, UUID.randomUUID(), UUID.randomUUID())
        one.size shouldBe 1
        one.single().docUuid shouldBe docUuid
        one.single().records.map { it.entityRef } shouldBe listOf(entity)
        two.shouldBeEmpty()
    }
}
