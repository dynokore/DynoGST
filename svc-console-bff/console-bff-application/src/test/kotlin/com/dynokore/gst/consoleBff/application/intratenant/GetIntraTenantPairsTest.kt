package com.dynokore.gst.consoleBff.application.intratenant

import com.dynokore.gst.consoleBff.application.override.OwnerRefusal
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** INV-AC-29931: the pairing use case over a recording port. */
class GetIntraTenantPairsTest {
    private data class Asked(
        val entityRef: String,
        val periodRef: String,
        val limit: Int,
        val cursor: String?,
    )

    private val asked = mutableListOf<Asked>()

    private fun recording(reply: IntraTenantPairsOutcome): IntraTenantPairsRead =
        object : IntraTenantPairsRead {
            override fun page(
                entityRef: String,
                periodRef: String,
                limit: Int,
                cursor: String?,
            ): IntraTenantPairsOutcome {
                asked += Asked(entityRef, periodRef, limit, cursor)
                return reply
            }
        }

    private fun handsBackUnchanged(reply: IntraTenantPairsOutcome) {
        listOf("c-1", null).forEach { cursor ->
            asked.clear()

            val outcome = GetIntraTenantPairs(recording(reply)).get("E1", "2026-Q1", 37, cursor)

            outcome shouldBeSameInstanceAs reply
            asked shouldBe listOf(Asked("E1", "2026-Q1", 37, cursor))
        }
    }

    private fun side(
        entityRef: String,
        net: String,
        tax: String,
    ) = PairSide(
        entityRef,
        2,
        listOf(
            PairLine(2, "SR", BigDecimal(net), BigDecimal(tax)),
            PairLine(1, "SR", BigDecimal(net), BigDecimal(tax)),
        ),
    )

    private fun refusal(status: Int) =
        OwnerRefusal(status, "EXAMPLE-000", "Example error", "ERROR", "REJECT", "CUSTOMER", "detail")

    @Test
    fun `INV-AC-29931 a page comes back as the same instance with nothing added, removed, reordered or summed`() {
        // Differing figures, lines out of order and an empty next cursor: all are relayed as received.
        val supply = side("E1", "100.0", "9.00")
        val purchase = side("E2", "-90", "8.1")
        val pairs = listOf(IntraTenantPair("d-2", supply, purchase), IntraTenantPair("d-1", supply, purchase))
        val unpaired =
            listOf(
                IntraTenantUnpaired("d-4", IntraTenantSide.PURCHASE, purchase),
                IntraTenantUnpaired("d-3", IntraTenantSide.SUPPLY, supply),
            )
        val page = IntraTenantPairPage(pairs.toList(), unpaired.toList(), "")
        val reply = IntraTenantPairsOutcome.Page(page)

        handsBackUnchanged(reply)

        page shouldBe IntraTenantPairPage(pairs, unpaired, "")
        supply shouldBe side("E1", "100.0", "9.00")
        purchase shouldBe side("E2", "-90", "8.1")
    }

    @Test
    fun `INV-AC-29931 an empty last page without unpaired or nextCursor comes back as the same instance`() {
        handsBackUnchanged(IntraTenantPairsOutcome.Page(IntraTenantPairPage(emptyList(), null, null)))
    }

    @Test
    fun `INV-AC-29931 forbidden comes back as the same instance`() {
        handsBackUnchanged(IntraTenantPairsOutcome.Forbidden(refusal(403)))
    }

    @Test
    fun `INV-AC-29931 not found comes back as the same instance`() {
        handsBackUnchanged(IntraTenantPairsOutcome.NotFound(refusal(404)))
    }

    @Test
    fun `INV-AC-29931 invalid request comes back as the same instance`() {
        handsBackUnchanged(IntraTenantPairsOutcome.Invalid(refusal(400)))
    }

    @Test
    fun `INV-AC-29931 unavailable comes back as the same instance`() {
        handsBackUnchanged(IntraTenantPairsOutcome.Unavailable("timeout"))
    }

    @Test
    fun `INV-AC-29931 the two sides of a record are exactly SUPPLY and PURCHASE`() {
        IntraTenantSide.entries.map { it.name } shouldBe listOf("SUPPLY", "PURCHASE")
    }
}
