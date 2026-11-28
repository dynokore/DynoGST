package com.dynokore.gst.consoleBff.acceptance

import com.dynokore.gst.catalogue.Disposition
import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.consoleBff.application.override.Route
import com.dynokore.gst.consoleBff.application.override.RouteTable
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * INV-AC-26978: every OVERRIDABLE catalogue code that carries both consequence texts has an override route, so a code
 * the user is told the consequence of can be overridden. Fails closed.
 */
class OverrideRouteCompletenessTest {
    /** The members of a catalogue entry that the check reads, so a synthetic entry can be probed. */
    private data class Entry(
        val code: String,
        val disposition: Disposition?,
        val willTransmit: String?,
        val residualRisk: String?,
    )

    private val catalogue = ErrorCode.entries.map { Entry(it.code, it.disposition, it.willTransmit, it.residualRisk) }

    private fun overridableWithTexts(entries: List<Entry>): Set<String> =
        entries
            .filter { it.disposition == Disposition.OVERRIDABLE }
            .filter { it.willTransmit != null && it.residualRisk != null }
            .map { it.code }
            .toSet()

    /** Every offence, each naming its code. */
    private fun findings(
        entries: List<Entry>,
        routeOf: (String) -> Route?,
        unrouted: Set<String>,
    ): List<String> {
        val wanted = overridableWithTexts(entries)
        val missing =
            wanted
                .filter { routeOf(it) == null && it !in unrouted }
                .map { "$it: OVERRIDABLE with consequence texts and no route" }
        val notWanted =
            (unrouted - wanted).map { "$it: stale exception, not an OVERRIDABLE code with consequence texts" }
        val routed = unrouted.filter { routeOf(it) != null }.map { "$it: stale exception, it has a route" }
        return missing + notWanted + routed
    }

    private fun synthetic(
        code: String,
        disposition: Disposition? = Disposition.OVERRIDABLE,
        willTransmit: String? = "transmits",
        residualRisk: String? = "risk",
    ) = Entry(code, disposition, willTransmit, residualRisk)

    private fun offences(
        extra: List<Entry> = emptyList(),
        routeOf: (String) -> Route? = RouteTable::routeOf,
        unrouted: Set<String> = UNROUTED,
    ) = findings(catalogue + extra, routeOf, unrouted)

    @Test
    fun `INV-AC-26978 the pinned catalogue and the route table give no offence over a non-vacuous set`() {
        overridableWithTexts(catalogue).shouldContainAll(
            "MDM-003",
            "PAY-006",
            "PAY-011",
            "PER-001",
            "RUL-007",
            "SUB-015",
        )
        findings(catalogue, RouteTable::routeOf, UNROUTED).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-26978 the routes of MDM-003 PAY-006 PAY-011 and PER-001 are as ruled`() {
        RouteTable.routeOf("MDM-003") shouldBe Route.PAYLOAD
        RouteTable.routeOf("PAY-006") shouldBe Route.PAYLOAD
        RouteTable.routeOf("PAY-011") shouldBe Route.PAYLOAD
        RouteTable.routeOf("PER-001") shouldBe Route.SUBMISSION
    }

    @Test
    fun `INV-AC-26978 the exception list is exactly RUL-007 and SUB-015`() {
        UNROUTED shouldBe setOf("RUL-007", "SUB-015")
    }

    @Test
    fun `INV-AC-26978 a new OVERRIDABLE entry with both texts and no route is an offence that names it`() {
        offences(extra = listOf(synthetic("NEW-001"))) shouldContainExactly
            listOf("NEW-001: OVERRIDABLE with consequence texts and no route")
    }

    @Test
    fun `INV-AC-26978 a TERMINAL entry or one lacking a text needs no route`() {
        offences(
            extra =
                listOf(
                    synthetic("NEW-002", disposition = Disposition.TERMINAL),
                    synthetic("NEW-003", disposition = null),
                    synthetic("NEW-004", willTransmit = null),
                    synthetic("NEW-005", residualRisk = null),
                ),
        ).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-26978 look-alikes of the exceptions are not exceptions`() {
        for ((lookAlike, real) in listOf("RUL-0070" to "RUL-007", "SUB-15" to "SUB-015", "rul-007" to "RUL-007")) {
            offences(unrouted = UNROUTED - real + lookAlike) shouldContainExactly
                listOf(
                    "$real: OVERRIDABLE with consequence texts and no route",
                    "$lookAlike: stale exception, not an OVERRIDABLE code with consequence texts",
                )
        }
    }

    @Test
    fun `INV-AC-26978 an exception that has a route is stale`() {
        val routeOf = { code: String -> if (code == "RUL-007") Route.PAYLOAD else RouteTable.routeOf(code) }
        offences(routeOf = routeOf) shouldContainExactly listOf("RUL-007: stale exception, it has a route")
    }

    @Test
    fun `INV-AC-26978 an exception that is no longer OVERRIDABLE with both texts is stale`() {
        val changed =
            catalogue.map { if (it.code == "SUB-015") it.copy(disposition = Disposition.TERMINAL) else it }
        findings(changed, RouteTable::routeOf, UNROUTED) shouldContainExactly
            listOf("SUB-015: stale exception, not an OVERRIDABLE code with consequence texts")
    }

    private companion object {
        /**
         * RUL-007 and SUB-015 are not yet routable until a later decision (the answered owner question on who
         * decides those overrides). Compared by exact equality; a name that is routed or not needed is an offence.
         */
        val UNROUTED = setOf("RUL-007", "SUB-015")
    }
}
