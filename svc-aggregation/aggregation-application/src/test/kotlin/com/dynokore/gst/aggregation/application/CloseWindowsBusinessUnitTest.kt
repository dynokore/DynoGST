package com.dynokore.gst.aggregation.application

import com.dynokore.gst.aggregation.domain.AggregateLine
import com.dynokore.gst.aggregation.domain.AggregateType
import com.dynokore.gst.aggregation.domain.AggregationWindow
import com.dynokore.gst.aggregation.domain.Cadence
import com.dynokore.gst.aggregation.domain.PeriodSpan
import com.dynokore.gst.aggregation.domain.WindowPart
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** INV-AC-29423 with fake ports: each business unit's window part has an aggregate of its own (INV-REQ-434). */
class CloseWindowsBusinessUnitTest {
    private val day = LocalDate.of(2027, 3, 29)
    private val tick = LocalDate.of(2027, 4, 6)
    private val march = PeriodSpan(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 31), "2027-03")
    private val april = PeriodSpan(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 4, 30), "2027-04")

    private fun window(
        businessUnit: String,
        cadence: Cadence = Cadence.DAILY,
    ) = OpenWindow("E-001", businessUnit, AggregateType.POS, AggregationWindow.containing(cadence, day))

    private val one = window("BU-01")
    private val two = window("BU-02")

    private class Codes : ShortCodes {
        override fun entityCode(entityRef: String) = "E"

        override fun businessUnitCode(businessUnitRef: String) = "B"
    }

    private class AggregateRepo : AggregateRepository {
        val rows = mutableListOf<StoredAggregate>()
        var lookups = 0
        private var sequence = 0L

        override fun findByIntakeKey(
            entityRef: String,
            sourceKey: String,
            sourceRevision: Long,
        ): StoredAggregate? {
            lookups++
            return rows.firstOrNull {
                it.aggregate.entityRef == entityRef &&
                    it.aggregate.sourceKey == sourceKey &&
                    it.aggregate.sourceRevision == sourceRevision
            }
        }

        override fun highestRevision(
            entityRef: String,
            sourceKey: String,
        ) = rows
            .filter { it.aggregate.entityRef == entityRef && it.aggregate.sourceKey == sourceKey }
            .maxOfOrNull { it.aggregate.sourceRevision }

        override fun nextSequence() = ++sequence

        override fun store(aggregate: NewAggregate) = StoredAggregate(aggregate, UUID.randomUUID()).also { rows += it }

        fun byId(id: UUID) = rows.single { it.aggregateId == id }

        fun fill(
            id: UUID,
            lines: List<AggregateLine>,
        ) = change(id) { it.copy(aggregate = it.aggregate.copy(lines = lines)) }

        fun change(
            id: UUID,
            edit: (StoredAggregate) -> StoredAggregate,
        ) {
            val at = rows.indexOfFirst { it.aggregateId == id }
            rows[at] = edit(rows[at])
        }
    }

    private class Transaction(
        val window: OpenWindow,
        val date: LocalDate,
        val amount: String,
        val credit: Boolean,
    ) {
        var aggregateId: UUID? = null
    }

    /** Windows, parts and transactions that assign and sum as the database store does. */
    private class Windows(
        private val repo: AggregateRepo,
    ) : WindowRepository {
        val open = mutableListOf<OpenWindow>()
        val transactions = mutableListOf<Transaction>()
        val parts = mutableMapOf<Pair<OpenWindow, WindowPart>, UUID>()
        val transmitted = mutableSetOf<UUID>()
        private val creditParts = mutableMapOf<Pair<OpenWindow, WindowPart>, UUID>()

        override fun isClosedWith(aggregateId: UUID) = aggregateId in parts.values || aggregateId in creditParts.values

        /** Lists a window with closed parts as open again, as a run that raced another one would see it. */
        var listClosed = false

        override fun place(
            entityRef: String,
            businessUnitRef: String,
            aggregateType: AggregateType,
            date: LocalDate,
            cadence: Cadence,
        ) = error("not used")

        override fun openWindowsStartingOnOrBefore(date: LocalDate) =
            open.filter { w -> listClosed || parts.keys.none { it.first == w } }

        override fun isPartClosed(
            window: OpenWindow,
            part: WindowPart,
        ) = (window to part) in parts

        override fun closePart(
            window: OpenWindow,
            part: WindowPart,
            aggregateId: UUID,
        ) {
            parts[window to part] = aggregateId
            assign(window, part, false, aggregateId)
        }

        override fun recordLate(
            window: OpenWindow,
            part: WindowPart,
        ) = false

        override fun hasCreditNotes(
            window: OpenWindow,
            part: WindowPart,
        ) = unassigned(window, part, true).isNotEmpty()

        override fun closeCreditNotes(
            window: OpenWindow,
            part: WindowPart,
            aggregateId: UUID,
        ) {
            creditParts[window to part] = aggregateId
            assign(window, part, true, aggregateId)
        }

        override fun closedPartsWithLateTransactions() =
            parts.filter { it.value in transmitted }.keys.flatMap { (window, part) ->
                listOf(false, true)
                    .filter { unassigned(window, part, it).isNotEmpty() }
                    .map { LatePart(window, part, it, LateTarget.Supplementary) }
            }

        /** The filled late supplementaries of the unit, under the keys of this release and of the one before. */
        override fun lateSupplementaryCount(late: LatePart): Int {
            val prefixes = listOf(lateKeyPrefix(late), earlierLateKeyPrefix(late))
            return transactions
                .mapNotNull { it.aggregateId }
                .distinct()
                .map { repo.byId(it).aggregate }
                .count { a ->
                    a.businessUnitRef == late.window.businessUnitRef && prefixes.any { a.sourceKey.startsWith(it) }
                }
        }

        override fun assignLate(
            late: LatePart,
            aggregateId: UUID,
        ) = assign(late.window, late.part, late.isCreditNote, aggregateId)

        private fun unassigned(
            window: OpenWindow,
            part: WindowPart,
            credit: Boolean,
        ) = transactions.filter {
            it.window == window && it.date in part.start..part.end && it.credit == credit && it.aggregateId == null
        }

        private fun assign(
            window: OpenWindow,
            part: WindowPart,
            credit: Boolean,
            aggregateId: UUID,
        ) {
            unassigned(window, part, credit).forEach { it.aggregateId = aggregateId }
            val held = transactions.filter { it.aggregateId == aggregateId }
            if (held.isNotEmpty()) {
                val sum = held.sumOf { BigDecimal(it.amount) }
                repo.fill(aggregateId, listOf(AggregateLine("SR", sum.toPlainString())))
            }
        }
    }

    private inner class Fixture(
        spans: List<PeriodSpan> = listOf(march, april),
    ) {
        val repo = AggregateRepo()
        val windows = Windows(repo)
        private val intake = IntakeAggregate(Codes(), repo)
        private val run = CloseWindows(windows, { _, _, _ -> PeriodSpans.Known(spans) }, intake) { }

        fun run(at: LocalDate = tick) = run.execute(at)

        fun add(
            window: OpenWindow,
            amount: String,
            credit: Boolean = false,
            date: LocalDate = day,
        ) = Transaction(window, date, amount, credit).also { windows.transactions += it }

        /** What an earlier release left when it stopped after the intake: no lines, no business unit in the key. */
        fun storedEarlier(
            window: OpenWindow,
            key: String,
            credit: Boolean = false,
            supplementary: Boolean = false,
        ): UUID {
            val command =
                IntakeCommand(
                    window.entityRef,
                    window.businessUnitRef,
                    window.aggregateType,
                    day,
                    day,
                    key,
                    1,
                    isCreditNote = credit,
                    isSupplementary = supplementary,
                )
            return (intake.execute(command) as IntakeOutcome.Created).aggregate.aggregateId
        }

        /** Every transaction is in an aggregate of its own, of its own unit, whose line is its own amount. */
        fun holdsOnlyItsOwn(transactions: List<Transaction>) {
            transactions.map { it.aggregateId }.toSet().size shouldBe transactions.size
            transactions.forEach {
                unitOf(it.aggregateId) shouldBe it.window.businessUnitRef
                amounts(it.aggregateId) shouldBe listOf(it.amount)
            }
        }

        fun transmitAll() {
            windows.transmitted += repo.rows.map { it.aggregateId }
        }

        fun keys() = repo.rows.map { it.aggregate.sourceKey }

        fun amounts(id: UUID?) =
            repo
                .byId(checkNotNull(id))
                .aggregate.lines
                .map { it.amount }

        fun unitOf(id: UUID?) = repo.byId(checkNotNull(id)).aggregate.businessUnitRef
    }

    private fun keysOf(unit: String) =
        listOf(
            "window:$unit:POS:D:$day:$day",
            "window-credit:$unit:POS:D:$day:$day",
            "window-late:$unit:POS:D:$day:$day:1",
            "window-late-credit:$unit:POS:D:$day:$day:1",
        )

    @Test
    fun `INV-AC-29423 two business units with the same dates get sales, credit and late aggregates of their own`() {
        val f = Fixture()
        f.windows.open += one
        val s1 = f.add(one, "100.00")
        val c1 = f.add(one, "-10.00", credit = true)
        f.run()
        val first = f.repo.rows.map { it.aggregate }
        f.windows.open += two
        val s2 = f.add(two, "200.00")
        val c2 = f.add(two, "-20.00", credit = true)
        f.run()
        f.repo.rows
            .take(2)
            .map { it.aggregate } shouldBe first
        f.transmitAll()
        val late = listOf(f.add(one, "1.00"), f.add(one, "-0.10", true), f.add(two, "2.00"), f.add(two, "-0.20", true))

        f.run()

        f.holdsOnlyItsOwn(listOf(s1, c1, s2, c2) + late)
        f.repo.rows.size shouldBe 8
        f.repo.rows
            .map { it.aggregate.documentNumber }
            .toSet()
            .size shouldBe 8
        f.keys().toSet() shouldBe listOf("BU-01", "BU-02").flatMap(::keysOf).toSet()

        val before = f.repo.rows.toList()
        f.windows.listClosed = true
        f.run().closed.shouldBeEmpty()
        f.repo.rows shouldBe before
    }

    @Test
    fun `INV-AC-29423 a half-done part stored under the earlier key is reused by its own business unit only`() {
        val f = Fixture()
        // the other unit comes first, while the earlier aggregates are still unfilled
        f.windows.open += listOf(two, one)
        val sales = f.storedEarlier(one, "window:E-001:POS:$day:$day")
        val credit = f.storedEarlier(one, "window-credit:E-001:POS:$day:$day", credit = true)
        val s1 = f.add(one, "100.00")
        val c1 = f.add(one, "-10.00", credit = true)
        val s2 = f.add(two, "200.00")
        val c2 = f.add(two, "-20.00", credit = true)

        f.run()

        s1.aggregateId shouldBe sales
        c1.aggregateId shouldBe credit
        listOf(s2, c2).forEach {
            f.unitOf(it.aggregateId) shouldBe "BU-02"
            f.amounts(it.aggregateId) shouldBe listOf(it.amount)
        }
        f.repo.rows.size shouldBe 4
        f.keys().drop(2) shouldBe listOf("window:BU-02:POS:D:$day:$day", "window-credit:BU-02:POS:D:$day:$day")
    }

    @Test
    fun `INV-AC-29423 an unfilled late supplementary under the earlier key is reused by its own business unit only`() {
        val f = Fixture()
        f.windows.open += listOf(two, one)
        f.add(one, "100.00")
        f.add(two, "200.00")
        f.run()
        f.transmitAll()
        val sales = f.storedEarlier(one, "window-late:E-001:POS:$day:$day:1", supplementary = true)
        val credit =
            f.storedEarlier(one, "window-late-credit:E-001:POS:$day:$day:1", credit = true, supplementary = true)
        val l2 = f.add(two, "2.00")
        val r2 = f.add(two, "-0.20", credit = true)
        val l1 = f.add(one, "1.00")
        val r1 = f.add(one, "-0.10", credit = true)

        f.run()

        l1.aggregateId shouldBe sales
        r1.aggregateId shouldBe credit
        listOf(l2, r2).forEach {
            f.unitOf(it.aggregateId) shouldBe "BU-02"
            f.amounts(it.aggregateId) shouldBe listOf(it.amount)
        }
        f.repo.rows.size shouldBe 6
    }

    @Test
    fun `INV-AC-29423 a filled supplementary under the earlier key is never filled again`() {
        val f = Fixture()
        f.windows.open += two
        f.add(two, "200.00")
        f.run()
        f.transmitAll()
        // the earlier release numbered across units: this unit's only filled supplementary can carry key 2
        val earlier = f.storedEarlier(two, "window-late:E-001:POS:$day:$day:2", supplementary = true)
        val old = f.add(two, "2.00").also { it.aggregateId = earlier }
        f.repo.fill(earlier, listOf(AggregateLine("SR", "2.00")))
        val next = f.add(two, "3.00")

        f.run()

        next.aggregateId shouldNotBe old.aggregateId
        f.amounts(earlier) shouldBe listOf("2.00")
        f.amounts(next.aggregateId) shouldBe listOf("3.00")
        f.keys().last() shouldBe "window-late:BU-02:POS:D:$day:$day:2"
    }

    /** An empty aggregate of BU-01 under the earlier key that is issued in the way [issue] marks it is left alone. */
    private fun issuedEarlierAggregateIsNotReused(issue: (StoredAggregate) -> StoredAggregate) {
        val f = Fixture()
        f.windows.open += one
        val stored = f.storedEarlier(one, "window:E-001:POS:$day:$day")
        f.repo.change(stored, issue)
        val sales = f.add(one, "100.00")

        f.run()

        sales.aggregateId shouldNotBe stored
        f.amounts(sales.aggregateId) shouldBe listOf("100.00")
        f.amounts(stored).shouldBeEmpty()
        f.keys().last() shouldBe "window:BU-01:POS:D:$day:$day"
    }

    @Test
    fun `INV-AC-29423 an empty aggregate under the earlier key that is transmitted is not reused`() {
        issuedEarlierAggregateIsNotReused { it.copy(transmittedAt = Instant.parse("2027-03-30T00:00:00Z")) }
    }

    @Test
    fun `INV-AC-29423 an empty aggregate under the earlier key that is handed on is not reused`() {
        issuedEarlierAggregateIsNotReused { it.copy(handedOn = true) }
    }

    @Test
    fun `INV-AC-29423 the empty sales aggregate of a closed credit-only part is not reused by another part`() {
        val f = Fixture(listOf(PeriodSpan(march.start, day, "A"), PeriodSpan(day.plusDays(1), april.end, "B")))
        // the earlier release closed the daily part, which held only a credit note
        val sales = f.storedEarlier(one, "window:E-001:POS:$day:$day")
        val credit = f.storedEarlier(one, "window-credit:E-001:POS:$day:$day", credit = true)
        val refund = f.add(one, "-10.00", credit = true)
        val closed = WindowPart(day, day, "A")
        f.windows.closePart(one, closed, sales)
        f.windows.closeCreditNotes(one, closed, credit)
        val weekly = window("BU-01", Cadence.WEEKLY)
        f.windows.open += weekly
        val oneDay = f.add(weekly, "50.00")

        f.run()

        refund.aggregateId shouldBe credit
        oneDay.aggregateId shouldNotBe sales
        f.amounts(oneDay.aggregateId) shouldBe listOf("50.00")
        f.amounts(sales).shouldBeEmpty()
        f.keys() shouldContain "window:BU-01:POS:W:$day:$day"
    }

    @Test
    fun `INV-AC-29423 a one-day part of a weekly window and a daily window of the same date get two aggregates`() {
        val f = Fixture(listOf(PeriodSpan(march.start, day, "A"), PeriodSpan(day.plusDays(1), april.end, "B")))
        val weekly = window("BU-01", Cadence.WEEKLY)
        f.windows.open += listOf(one, weekly)
        val daily = f.add(one, "100.00")
        val oneDay = f.add(weekly, "50.00")

        f.run()

        daily.aggregateId shouldNotBe oneDay.aggregateId
        f.amounts(daily.aggregateId) shouldBe listOf("100.00")
        f.amounts(oneDay.aggregateId) shouldBe listOf("50.00")
        f.keys().filter { it.endsWith(":$day:$day") } shouldBe
            listOf("window:BU-01:POS:D:$day:$day", "window:BU-01:POS:W:$day:$day")
    }

    @Test
    fun `INV-AC-29423 the key names the window length and is at most 128 characters for a long business unit`() {
        val unit = "B".repeat(40)
        listOf(Cadence.DAILY to "D", Cadence.WEEKLY to "W", Cadence.MONTHLY to "M").forEach { (cadence, letter) ->
            val f = Fixture()
            val window = window(unit, cadence)
            val date = window.window.start
            f.windows.open += window
            f.add(window, "1.00", date = date)
            f.add(window, "-1.00", credit = true, date = date)
            f.run(LocalDate.of(2027, 5, 1))
            f.transmitAll()
            f.add(window, "2.00", date = date)
            f.add(window, "-2.00", credit = true, date = date)

            f.run()

            f.keys().map { it.substringBefore(":") }.toSet() shouldBe
                setOf("window", "window-credit", "window-late", "window-late-credit")
            f.keys().forEach {
                it.split(":").subList(1, 4) shouldBe listOf(unit, "POS", letter)
                it.length shouldBeLessThanOrEqual 128
            }
        }
    }

    @Test
    fun `INV-AC-29423 a part that is already closed makes no intake call`() {
        val f = Fixture()
        f.windows.open += one
        f.add(one, "100.00")
        f.run()
        f.windows.listClosed = true
        f.repo.lookups = 0
        f.add(one, "-1.00", credit = true)

        f.run()

        f.repo.lookups shouldBe 0
        f.repo.rows.size shouldBe 1
    }
}
