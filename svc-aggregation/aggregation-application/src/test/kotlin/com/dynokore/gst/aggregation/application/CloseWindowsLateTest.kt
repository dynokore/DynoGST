package com.dynokore.gst.aggregation.application

import com.dynokore.gst.aggregation.domain.AggregateType
import com.dynokore.gst.aggregation.domain.AggregationWindow
import com.dynokore.gst.aggregation.domain.Cadence
import com.dynokore.gst.aggregation.domain.WindowPart
import com.dynokore.gst.aggregation.domain.WindowState
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** INV-AC-24210 with fake ports: the late supplementary of a transmitted part (INV-REQ-439, INV-REQ-438). */
class CloseWindowsLateTest {
    private val day = LocalDate.of(2027, 3, 10)
    private val window = OpenWindow("ent-1", "bu-1", AggregateType.POS, AggregationWindow(day, day))
    private val part = WindowPart(day, day, "2027-03")
    private val tick = LocalDate.of(2027, 3, 12)

    private class Codes : ShortCodes {
        override fun entityCode(entityRef: String) = "E"

        override fun businessUnitCode(businessUnitRef: String) = "B"
    }

    private class AggregateRepo : AggregateRepository {
        val rows = mutableListOf<StoredAggregate>()
        private var sequence = 0L

        override fun findByIntakeKey(
            entityRef: String,
            sourceKey: String,
            sourceRevision: Long,
        ) = rows.firstOrNull { it.aggregate.sourceKey == sourceKey && it.aggregate.sourceRevision == sourceRevision }

        override fun highestRevision(
            entityRef: String,
            sourceKey: String,
        ) = rows.filter { it.aggregate.sourceKey == sourceKey }.maxOfOrNull { it.aggregate.sourceRevision }

        override fun nextSequence() = ++sequence

        override fun store(aggregate: NewAggregate) = StoredAggregate(aggregate, UUID.randomUUID()).also { rows += it }
    }

    /** A closed part with a sales aggregate [transmitted] or not and late transactions per kind. */
    private class Windows(
        private val window: OpenWindow,
        private val part: WindowPart,
    ) : WindowRepository {
        var transmitted = false
        val late = mutableMapOf(false to 0, true to 0)
        val assigned = mutableMapOf<UUID, Pair<Boolean, Int>>()

        override fun place(
            entityRef: String,
            businessUnitRef: String,
            aggregateType: AggregateType,
            date: LocalDate,
            cadence: Cadence,
        ) = Placement(AggregationWindow.containing(cadence, date), WindowState.CLOSED)

        override fun openWindowsStartingOnOrBefore(date: LocalDate) = emptyList<OpenWindow>()

        override fun isClosedWith(aggregateId: UUID) = false

        override fun isPartClosed(
            window: OpenWindow,
            part: WindowPart,
        ) = true

        override fun closePart(
            window: OpenWindow,
            part: WindowPart,
            aggregateId: UUID,
        ) = Unit

        override fun recordLate(
            window: OpenWindow,
            part: com.dynokore.gst.aggregation.domain.WindowPart,
        ) = false

        override fun closedPartsWithLateTransactions() =
            if (!transmitted) {
                emptyList()
            } else {
                listOf(false, true)
                    .filter {
                        late.getValue(it) > 0
                    }.map { LatePart(window, part, it, LateTarget.Supplementary) }
            }

        override fun lateSupplementaryCount(late: LatePart) =
            assigned.values.count {
                it.first == late.isCreditNote &&
                    it.second > 0
            }

        override fun assignLate(
            late: LatePart,
            aggregateId: UUID,
        ) {
            assigned[aggregateId] = late.isCreditNote to this.late.getValue(late.isCreditNote)
            this.late[late.isCreditNote] = 0
        }
    }

    private class Fixture(
        window: OpenWindow,
        part: WindowPart,
    ) {
        val repo = AggregateRepo()
        val windows = Windows(window, part)
        val run = CloseWindows(windows, { _, _, _ -> PeriodSpans.Unknown }, IntakeAggregate(Codes(), repo)) { }
    }

    private fun fixture() = Fixture(window, part)

    private fun Fixture.original() = repo.store(newOriginal())

    private fun newOriginal() =
        NewAggregate(
            "ent-1",
            "bu-1",
            AggregateType.POS,
            day,
            day,
            "window:bu-1:POS:D:$day:$day",
            1,
            1,
            "E",
            "B",
            "ORIGINAL",
            day,
            day,
        )

    @Test
    fun `INV-AC-24210 a transmitted part makes one supplementary for sales and one for credit notes, never netted`() {
        val f = fixture()
        val a = f.original()
        f.windows.transmitted = true
        f.windows.late[false] = 1
        f.windows.late[true] = 1

        f.run.execute(tick)

        val made = f.repo.rows.filter { it.aggregate.isSupplementary }
        made.size shouldBe 2
        made.map { it.aggregate.isCreditNote }.toSet() shouldBe setOf(false, true)
        made.none { it.aggregateId == a.aggregateId } shouldBe true
        made.map { it.aggregate.documentNumber }.toSet().size shouldBe 2
        made.map { it.aggregate.sequence } shouldBe listOf(1L, 2L)
        made.map { it.aggregate.sourceKey } shouldBe
            listOf("window-late:bu-1:POS:D:$day:$day:1", "window-late-credit:bu-1:POS:D:$day:$day:1")
        made.all { it.aggregate.sourceRevision == 1L } shouldBe true
        f.windows.assigned.keys shouldBe made.map { it.aggregateId }.toSet()
    }

    @Test
    fun `INV-AC-24210 a part whose aggregate is not transmitted makes nothing until the mark is set`() {
        val f = fixture()
        f.original()
        f.windows.late[false] = 1

        f.run.execute(tick)
        f.repo.rows.size shouldBe 1

        f.windows.transmitted = true
        f.run.execute(tick)
        f.repo.rows.size shouldBe 2
        f.repo.rows[1]
            .aggregate.isSupplementary shouldBe true
    }

    @Test
    fun `INV-AC-24210 a second firing replays and creates nothing`() {
        val f = fixture()
        f.original()
        f.windows.transmitted = true
        f.windows.late[false] = 1

        f.run.execute(tick)
        f.run.execute(tick)

        f.repo.rows.size shouldBe 2
        f.windows.assigned.size shouldBe 1
    }

    @Test
    fun `INV-AC-24210 a new late transaction after a filled supplementary gets key 2`() {
        val f = fixture()
        f.original()
        f.windows.transmitted = true
        f.windows.late[false] = 1
        f.run.execute(tick)
        f.windows.late[false] = 2
        f.run.execute(tick)

        f.repo.rows
            .map { it.aggregate.sourceKey }
            .last() shouldBe "window-late:bu-1:POS:D:$day:$day:2"
        f.repo.rows.size shouldBe 3
    }

    @Test
    fun `INV-AC-24210 a part left half done is finished by the next run under the same key`() {
        val f = fixture()
        f.original()
        f.windows.transmitted = true
        f.windows.late[false] = 1
        // a failed run stored the aggregate and died before the assignment
        f.repo.store(
            newOriginal().copy(sourceKey = "window-late:bu-1:POS:D:$day:$day:1", isSupplementary = true, sequence = 9),
        )

        f.run.execute(tick)

        f.repo.rows.size shouldBe 2
        f.windows.assigned.keys shouldBe setOf(f.repo.rows[1].aggregateId)
    }

    @Test
    fun `INV-AC-24210 the transmitted aggregate is not touched`() {
        val f = fixture()
        val a = f.original().copy(transmittedAt = Instant.parse("2027-03-11T00:00:00Z"))
        f.windows.transmitted = true
        f.windows.late[false] = 1
        f.run.execute(tick)
        f.repo.rows[0].aggregate shouldBe a.aggregate
    }

    /** The fake with the listing given by the test, to run the targets of a part whose sales aggregate has no line. */
    private class Listed(
        inner: Windows,
        vararg listed: LatePart,
    ) : WindowRepository by inner {
        private val pending = listed.toMutableList()
        val assigned = mutableListOf<Pair<LatePart, UUID>>()
        val creditNotes = mutableListOf<UUID>()

        override fun closedPartsWithLateTransactions() = pending.toList()

        override fun hasCreditNotes(
            window: OpenWindow,
            part: WindowPart,
        ) = pending.any { it.isCreditNote }

        override fun closeCreditNotes(
            window: OpenWindow,
            part: WindowPart,
            aggregateId: UUID,
        ) {
            creditNotes += aggregateId
            pending.removeAll { it.isCreditNote }
        }

        override fun assignLate(
            late: LatePart,
            aggregateId: UUID,
        ) {
            assigned += late to aggregateId
            pending -= late
        }
    }

    private class SwitchableCodes : ShortCodes {
        var usable = true

        override fun entityCode(entityRef: String) = "E".takeIf { usable }

        override fun businessUnitCode(businessUnitRef: String) = "B"
    }

    private fun run(
        repo: AggregateRepo,
        listed: Listed,
        codes: ShortCodes = Codes(),
    ) = CloseWindows(listed, { _, _, _ -> PeriodSpans.Unknown }, IntakeAggregate(codes, repo)) { }.execute(tick)

    private val creditKey = "window-credit:bu-1:POS:D:$day:$day"

    private fun firstCreditNote() = LatePart(window, part, true, LateTarget.FirstCreditNote)

    @Test
    fun `INV-AC-29881 late sales fill the empty sales aggregate with no new aggregate and no number drawn`() {
        val f = fixture()
        val sales = f.original()
        val late = LatePart(window, part, false, LateTarget.EmptySales(sales.aggregateId))
        val listed = Listed(f.windows, late)

        run(f.repo, listed)
        run(f.repo, listed)

        listed.assigned shouldBe listOf(late to sales.aggregateId)
        listed.creditNotes shouldBe emptyList()
        f.repo.rows shouldBe listOf(sales)
        f.repo.nextSequence() shouldBe 1L
    }

    @Test
    fun `INV-AC-29881 late refunds of a part with no credit note make its first one, not supplementary`() {
        val f = fixture()
        f.original()
        val listed = Listed(f.windows, firstCreditNote())

        run(f.repo, listed)
        run(f.repo, listed)

        f.repo.rows.size shouldBe 2
        val made = f.repo.rows[1]
        made.aggregate.sourceKey shouldBe creditKey
        made.aggregate.sourceRevision shouldBe 1L
        made.aggregate.isSupplementary shouldBe false
        made.aggregate.isCreditNote shouldBe true
        listed.creditNotes shouldBe listOf(made.aggregateId)
        listed.assigned shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29881 a first credit note left unfinished under the earlier key is reused`() {
        val f = fixture()
        f.original()
        val earlier =
            f.repo.store(
                newOriginal().copy(sourceKey = "window-credit:ent-1:POS:$day:$day", isCreditNote = true, sequence = 9),
            )
        val listed = Listed(f.windows, firstCreditNote())

        run(f.repo, listed)

        f.repo.rows.size shouldBe 2
        listed.creditNotes shouldBe listOf(earlier.aggregateId)
    }

    @Test
    fun `INV-AC-29881 a first credit note that cannot be made changes nothing and a later run makes it`() {
        val f = fixture()
        val sales = f.original()
        val codes = SwitchableCodes().apply { usable = false }
        val listed = Listed(f.windows, firstCreditNote())

        run(f.repo, listed, codes)

        f.repo.rows shouldBe listOf(sales)
        listed.creditNotes shouldBe emptyList()
        listed.assigned shouldBe emptyList()

        codes.usable = true
        run(f.repo, listed, codes)

        f.repo.rows.size shouldBe 2
        listed.creditNotes shouldBe listOf(f.repo.rows[1].aggregateId)
    }
}
