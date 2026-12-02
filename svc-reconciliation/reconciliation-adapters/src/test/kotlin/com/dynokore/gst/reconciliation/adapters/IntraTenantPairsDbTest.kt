package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.reconciliation.adapters.persistence.JooqIntraTenantPairs
import com.dynokore.gst.reconciliation.adapters.persistence.JooqRunReadModel
import com.dynokore.gst.reconciliation.application.run.DocumentLineFacts
import com.dynokore.gst.reconciliation.application.run.DocumentVersionFacts
import com.dynokore.gst.reconciliation.application.run.IntraTenantPairsView
import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.PairSide
import com.dynokore.gst.reconciliation.application.run.UnpairedSide
import com.dynokore.gst.reconciliation.domain.boxes.Direction
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * INV-AC-29693 (INV-T-29696, INV-REQ-740): the jOOQ reader of the pairing use case over a real PostgreSQL schema,
 * filled by the real read-model store.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class IntraTenantPairsDbTest : RunStoreDbFixture() {
    private val seller = "201912345K"
    private val buyer = "T08XX1234A"
    private val other = "E2"

    private fun doc(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')

    @Suppress("LongParameterList")
    private fun store(
        tenant: UUID,
        entity: String,
        direction: Direction,
        docUuid: String,
        version: Int = 1,
        taxCodes: List<String> = listOf("SR"),
        period: String = PERIOD,
        buyerUen: String? = buyer,
        acknowledged: Boolean = false,
    ) = asTenant(tenant) {
        session.runner.inTransaction {
            val model = JooqRunReadModel(session.dsl())
            model.recordVersion(
                tenant.toString(),
                entity,
                facts(direction, docUuid, version, taxCodes, period, buyerUen),
            )
            if (acknowledged) {
                model.recordAcknowledgement(
                    tenant.toString(),
                    entity,
                    direction,
                    docUuid,
                    version,
                    "ACK-$docUuid-$entity-$version",
                    Instant.parse("2026-02-11T00:00:00Z"),
                )
            }
        }
    }

    @Suppress("LongParameterList")
    private fun facts(
        direction: Direction,
        docUuid: String,
        version: Int,
        taxCodes: List<String>,
        period: String,
        buyerUen: String?,
    ) = DocumentVersionFacts(
        docUuid = docUuid,
        version = version,
        docsequence = version.toLong(),
        periodRef = period,
        transactionDate = LocalDate.of(2026, 2, 10),
        scopeVerdict = "SUBMITTABLE",
        notSubmittableReason = null,
        direction = direction,
        currency = "SGD",
        exchangeRate = null,
        sgdTotalExcludingTax = null,
        sgdTotalTax = null,
        lines =
            taxCodes.mapIndexed { i, code ->
                DocumentLineFacts(i + 1, code, BigDecimal(100 * version + i), BigDecimal(9 * version + i))
            },
        sellerUen = seller,
        buyerUen = buyerUen,
    )

    private fun read(
        tenant: UUID,
        entity: String = ENTITY,
        limit: Int? = null,
        cursor: String? = null,
    ): IntraTenantPairsView =
        asTenant(tenant) {
            session.runner.inTransaction {
                ListIntraTenantPairs(JooqIntraTenantPairs(session.dsl()))
                    .execute(tenant.toString(), entity, PERIOD, limit, cursor) { true }
            }
        }

    private fun codes(side: PairSide) = side.lines.map { it.taxCode }

    @Test
    fun `INV-AC-29693 a supply and its purchase pair, and each side without a match is listed as unpaired`() {
        val tenant = UUID.randomUUID()
        store(tenant, ENTITY, Direction.SALE, doc(1))
        store(tenant, other, Direction.PURCHASE, doc(1))
        store(tenant, ENTITY, Direction.SALE, doc(2))
        store(tenant, ENTITY, Direction.PURCHASE, doc(3))
        store(tenant, ENTITY, Direction.SALE, doc(4))
        store(tenant, other, Direction.PURCHASE, doc(4), buyerUen = null)
        // the requested entity holds no record of this document in the period
        store(tenant, other, Direction.SALE, doc(5))
        store(tenant, ENTITY, Direction.SALE, doc(6), period = "P2")

        val view = read(tenant)

        view.items.map { Triple(it.docUuid, it.supply.entityRef, it.purchase.entityRef) } shouldBe
            listOf(Triple(doc(1), ENTITY, other))
        view.unpaired.map { Triple(it.docUuid, it.side, it.entry.entityRef) } shouldBe
            listOf(
                Triple(doc(2), UnpairedSide.SUPPLY, ENTITY),
                Triple(doc(3), UnpairedSide.PURCHASE, ENTITY),
                Triple(doc(4), UnpairedSide.SUPPLY, ENTITY),
            )
        view.nextCursor.shouldBeNull()
    }

    @Test
    fun `INV-AC-29693 the counterpart in another period does not pair`() {
        val tenant = UUID.randomUUID()
        store(tenant, ENTITY, Direction.SALE, doc(1))
        store(tenant, other, Direction.PURCHASE, doc(1), period = "P2")

        val view = read(tenant)

        view.items.shouldBeEmpty()
        view.unpaired.map { it.docUuid } shouldBe listOf(doc(1))
    }

    @Test
    fun `INV-AC-29693 pages of every size cross both lists without loss or repeat`() {
        val tenant = UUID.randomUUID()
        (1..7).forEach { n ->
            store(tenant, ENTITY, Direction.SALE, doc(n))
            if (n % 2 == 0) store(tenant, other, Direction.PURCHASE, doc(n))
        }
        // one document with two entries: its sale pairs with two purchases
        store(tenant, "E3", Direction.PURCHASE, doc(2))
        val whole = read(tenant)
        val expected = keys(whole)
        expected.size shouldBe 8

        (1..8).forEach { size ->
            val seen = mutableListOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = read(tenant, limit = size, cursor = cursor)
                val entries = keys(page)
                entries.size shouldBe minOf(size, expected.size - seen.size)
                seen += entries
                cursor = page.nextCursor
                pages++
            } while (cursor != null && pages <= expected.size)
            seen.sorted() shouldBe expected.sorted()
        }
    }

    private fun keys(view: IntraTenantPairsView) =
        view.items.map { "${it.docUuid}|${it.supply.entityRef}|${it.purchase.entityRef}" } +
            view.unpaired.map { "${it.docUuid}|${it.side}|${it.entry.entityRef}" }

    @Test
    fun `INV-AC-29693 a record of another tenant is never returned and never completes a pair`() {
        val tenant = UUID.randomUUID()
        val foreign = UUID.randomUUID()
        store(tenant, ENTITY, Direction.SALE, doc(1))
        store(foreign, other, Direction.PURCHASE, doc(1))
        store(foreign, ENTITY, Direction.SALE, doc(2))

        val view = read(tenant)

        view.items.shouldBeEmpty()
        view.unpaired.map { it.docUuid } shouldBe listOf(doc(1))
    }

    @Test
    fun `INV-AC-29693 the reader names the tenant in its statement, not only the bound tenant`() {
        val tenant = UUID.randomUUID()
        val foreign = UUID.randomUUID()
        store(tenant, ENTITY, Direction.SALE, doc(1))

        val asked =
            asTenant(tenant) {
                session.runner.inTransaction {
                    val reader = JooqIntraTenantPairs(session.dsl())
                    listOf(tenant, foreign).map { reader.documents(it.toString(), ENTITY, PERIOD, null, 10).size }
                }
            }

        asked shouldBe listOf(1, 0)
    }

    @Test
    fun `INV-AC-29693 every side returns its effective version and exactly that version's lines`() {
        val tenant = UUID.randomUUID()
        // paired: the supply's effective version is the acknowledged 1, the purchase's the highest stored 2
        store(tenant, ENTITY, Direction.SALE, doc(1), 1, listOf("SR", "ZR"), acknowledged = true)
        store(tenant, ENTITY, Direction.SALE, doc(1), 2, listOf("ES", "OS", "SR"))
        store(tenant, other, Direction.PURCHASE, doc(1), 1, listOf("TX"))
        store(tenant, other, Direction.PURCHASE, doc(1), 2, listOf("IM", "ZP"))
        // unpaired, one on each side
        store(tenant, ENTITY, Direction.SALE, doc(2), 1, listOf("SR"))
        store(tenant, ENTITY, Direction.SALE, doc(2), 2, listOf("ZR", "ES"))
        store(tenant, ENTITY, Direction.PURCHASE, doc(3), 1, listOf("TX", "ZP"), acknowledged = true)
        store(tenant, ENTITY, Direction.PURCHASE, doc(3), 2, listOf("BL"))

        val view = read(tenant)

        val pair = view.items.single()
        pair.supply.documentVersion shouldBe 1
        codes(pair.supply) shouldBe listOf("SR", "ZR")
        pair.supply.lines.map { it.netAmount.toInt() to it.taxAmount.toInt() } shouldBe listOf(100 to 9, 101 to 10)
        pair.purchase.documentVersion shouldBe 2
        codes(pair.purchase) shouldBe listOf("IM", "ZP")
        pair.purchase.lines.map { it.netAmount.toInt() to it.taxAmount.toInt() } shouldBe listOf(200 to 18, 201 to 19)
        view.unpaired.map { Triple(it.side, it.entry.documentVersion, codes(it.entry)) } shouldBe
            listOf(
                Triple(UnpairedSide.SUPPLY, 2, listOf("ZR", "ES")),
                Triple(UnpairedSide.PURCHASE, 1, listOf("TX", "ZP")),
            )
    }
}
