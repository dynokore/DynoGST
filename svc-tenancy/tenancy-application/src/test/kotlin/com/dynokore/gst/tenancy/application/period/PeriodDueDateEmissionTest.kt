package com.dynokore.gst.tenancy.application.period

import com.dynokore.gst.tenancy.application.election.ActionAuthority
import com.dynokore.gst.tenancy.application.election.CallerSource
import com.dynokore.gst.tenancy.application.status.EntityStatusEntry
import com.dynokore.gst.tenancy.application.status.EntityStatusStore
import com.dynokore.gst.tenancy.application.structure.BusinessUnitRecord
import com.dynokore.gst.tenancy.application.structure.CodeUse
import com.dynokore.gst.tenancy.application.structure.EntityRecord
import com.dynokore.gst.tenancy.application.structure.GroupRecord
import com.dynokore.gst.tenancy.application.structure.StructureStore
import com.dynokore.gst.tenancy.domain.StatusKind
import com.dynokore.platform.calendarandperiods.BusinessCalendar
import com.dynokore.platform.calendarandperiods.CalendarPack
import com.dynokore.platform.calendarandperiods.CalendarPackCoverageException
import com.dynokore.platform.calendarandperiods.DueRule
import com.dynokore.platform.calendarandperiods.FilingFrequency
import com.dynokore.platform.calendarandperiods.NonBusinessDayRule
import com.dynokore.platform.calendarandperiods.StandardWindow
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

private val EM_EFFECTIVE: LocalDate = LocalDate.of(2026, 1, 1)

private fun emPack(margin: Duration? = Duration.ofSeconds(21600)): CalendarPack {
    val quarters =
        (0 until 4).map {
            StandardWindow(LocalDate.of(2026, it * 3 + 1, 1), YearMonth.of(2026, it * 3 + 3).atEndOfMonth(), "F5")
        }
    return CalendarPack(
        "fixture-dv",
        mapOf(FilingFrequency("QUARTERLY") to quarters),
        "F8",
        mapOf("F5" to DueRule(1, true, 0), "F8" to DueRule(3, true, 0)),
        BusinessCalendar(setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), emptySet()),
        null,
        safetyMargin = margin,
    )
}

private class EmStructure(
    private val entities: List<EntityRecord>,
) : StructureStore {
    override fun entity(ref: String): EntityRecord? = entities.firstOrNull { it.ref == ref }

    override fun entityForUpdate(ref: String): EntityRecord? = entity(ref)

    override fun nextStructureVersion(): Long = 1L

    override fun group(ref: String): GroupRecord? = null

    override fun groupByName(name: String): GroupRecord? = null

    override fun insertGroup(group: GroupRecord) = Unit

    override fun draftEntity(
        groupRef: String,
        legalName: String,
    ): EntityRecord? = null

    override fun insertEntity(entity: EntityRecord) = Unit

    override fun updateEntityCode(
        ref: String,
        code: String,
        structureVersion: Long,
    ) = Unit

    override fun touchEntity(
        ref: String,
        structureVersion: Long,
    ) = Unit

    override fun businessUnit(ref: String): BusinessUnitRecord? = null

    override fun businessUnitByCode(
        entityRef: String,
        code: String,
    ): BusinessUnitRecord? = null

    override fun insertBusinessUnit(unit: BusinessUnitRecord) = Unit

    override fun moveBusinessUnit(
        ref: String,
        toEntityRef: String,
        structureVersion: Long,
    ) = Unit

    override fun updateBusinessUnit(
        ref: String,
        name: String,
        code: String,
        structureVersion: Long,
    ) = Unit

    override fun codes(): List<CodeUse> = emptyList()
}

private class EmHistory : FrequencyHistoryStore {
    override fun entries(entityId: UUID): List<FrequencyEntry> =
        listOf(FrequencyEntry(UUID.randomUUID(), EM_EFFECTIVE, "QUARTERLY", "IRAS-1", HistoryState.ACTIVE))

    override fun insert(
        entityId: UUID,
        entry: FrequencyEntry,
    ) = Unit

    override fun setState(
        entityId: UUID,
        id: UUID,
        state: HistoryState,
    ) = Unit
}

private class EmExtensions : PeriodExtensionStore {
    val records = mutableListOf<Pair<UUID, ExtensionRecord>>()

    override fun forPeriod(
        entityId: UUID,
        periodRef: String,
    ): List<ExtensionRecord> =
        records.filter { it.first == entityId && it.second.periodRef == periodRef }.map { it.second }

    override fun extendedPeriods(entityId: UUID): Set<String> =
        records.filter { it.first == entityId }.map { it.second.periodRef }.toSet()

    override fun insert(
        entityId: UUID,
        record: ExtensionRecord,
    ) {
        records += entityId to record
    }
}

private class EmFacts : FilingFactStore {
    /** The (entityRef, periodRef) pairs returned as filed; empty by default. */
    val filed = mutableSetOf<Pair<String, String>>()

    override fun keep(fact: FilingFact): Boolean = true

    override fun forEntity(entityRef: String): Map<String, FilingFact> =
        filed
            .filter { it.first == entityRef }
            .associate {
                it.second to
                    FilingFact(
                        entityRef,
                        it.second,
                        false,
                        Instant.parse("2026-07-20T00:00:00Z"),
                        false,
                        Instant.parse("2026-07-20T00:00:00Z"),
                    )
            }
}

/** Records every call in order so a test can show the margin is read before anything is stored. */
private class EmLog {
    val calls = mutableListOf<String>()
}

private class EmRecordingPeriods(
    private val log: EmLog,
) : PeriodRecordStore {
    val rows = mutableMapOf<UUID, MutableList<StoredPeriod>>()
    private var version = 0L

    override fun inForce(entityId: UUID): List<StoredPeriod> = rows[entityId].orEmpty().sortedBy { it.start }

    override fun insert(
        entityId: UUID,
        period: StoredPeriod,
    ) {
        rows.getOrPut(entityId) { mutableListOf() } += period
    }

    override fun supersedeFrom(
        entityId: UUID,
        start: LocalDate,
    ) = Unit

    override fun confirm(
        entityId: UUID,
        periodRef: String,
    ) = Unit

    override fun setDueDate(
        entityId: UUID,
        periodRef: String,
        dueDate: LocalDate,
    ): Long {
        log.calls += "setDueDate"
        rows.getValue(entityId).replaceAll { if (it.periodRef == periodRef) it.copy(dueDate = dueDate) else it }
        return ++version
    }

    override fun entityRefsWithRecords(): List<String> = emptyList()

    fun snapshot() = rows.mapValues { it.value.toList() }

    fun restore(saved: Map<UUID, List<StoredPeriod>>) {
        rows.clear()
        saved.forEach { (k, v) -> rows[k] = v.toMutableList() }
    }
}

private class EmEvent(
    val change: PeriodDueDateChange,
    val version: Long,
    val margin: Long,
)

private class EmRecordingPublisher(
    private val log: EmLog,
) : PeriodEventPublisher {
    val events = mutableListOf<EmEvent>()
    var failAfterAppend = false

    override fun extended(event: PeriodExtension) = Unit

    override fun dueDateChanged(
        change: PeriodDueDateChange,
        dueDateVersion: Long,
        safetyMarginSeconds: Long,
    ) {
        log.calls += "event"
        events += EmEvent(change, dueDateVersion, safetyMarginSeconds)
        check(!failAfterAppend) { "the outbox append fails" }
    }
}

private class EmWorld(
    margin: Duration? = Duration.ofSeconds(21600),
    var hasPack: Boolean = true,
) {
    val log = EmLog()
    val entity =
        EntityRecord(UUID.randomUUID(), "ENT-A", "GRP-1", "Acme A", "COMPANY", null, null, "EN", "ACTIVE", false, 1)
    val periods = EmRecordingPeriods(log)
    val extensions = EmExtensions()
    val publisher = EmRecordingPublisher(log)
    private val pack = emPack(margin)
    private val statuses =
        object : EntityStatusStore {
            override fun history(entityId: UUID): List<EntityStatusEntry> =
                listOf(
                    EntityStatusEntry(StatusKind.OBLIGATION_START, EM_EFFECTIVE, registrationStartDate = EM_EFFECTIVE),
                )

            override fun insert(
                entityId: UUID,
                entry: EntityStatusEntry,
            ) = Unit
        }
    private val planner =
        PeriodPlanner(
            statuses,
            {
                log.calls += "pack"
                pack.takeIf { hasPack }
            },
            { _, _, _ -> NonBusinessDayRule.NO_MOVE },
        )
    private val structure = EmStructure(listOf(entity))
    val recomputation =
        DueDateRecomputation(structure, planner, EmHistory(), periods, extensions, EmFacts(), publisher)
    val record =
        RecordExtension(
            object : TransactionRunner {
                override fun <T> inTransaction(block: () -> T): T {
                    val saved = periods.snapshot()
                    val savedEvents = publisher.events.toList()
                    val savedExt = extensions.records.toList()
                    return try {
                        block()
                    } catch (e: Exception) {
                        periods.restore(saved)
                        publisher.events.clear()
                        publisher.events += savedEvents
                        extensions.records.clear()
                        extensions.records += savedExt
                        throw e
                    }
                }
            },
            structure,
            PeriodAccess(ActionAuthority { _, _, _ -> true }, CallerSource { "USR-1" }),
            CallerSource { "USR-1" },
            periods,
            extensions,
            publisher,
            recomputation,
            { Instant.parse("2026-01-05T00:00:00Z") },
        )

    /** The first planned period stored with a stale due date, so a recomputation moves it. */
    fun storeStale(): StoredPeriod {
        val first =
            (
                planner.plan(entity, EmHistory().entries(entity.id), EM_EFFECTIVE, null, EM_EFFECTIVE, emPack(null))
                    as Plan.Periods
            ).periods.minBy { it.start }
        val stale = first.copy(dueDate = first.dueDate.minusDays(9))
        periods.insert(entity.id, stale)
        log.calls.clear()
        return stale
    }

    fun recompute() = recomputation.apply(entity, EM_EFFECTIVE, DueDateCause.Pack("iras-calendar", "2", EM_EFFECTIVE))

    fun extend(
        period: StoredPeriod,
        newDate: LocalDate,
    ) = record.record(
        entity.ref,
        period.periodRef,
        ExtensionRequest(
            ExtensionTarget.FILING_DUE_DATE,
            newDate,
            null,
            ExtensionScope(ExtensionScopeKind.PERIOD),
            "IRAS-1",
            "EV-1",
        ),
    )
}

class PeriodDueDateEmissionTest {
    @Test
    fun `INV-AC-31585 a pack recomputation emits the event with the margin of the bound pack in whole seconds`() {
        val w = EmWorld()
        val stale = w.storeStale()
        val changes = w.recompute()
        assertEquals(1, changes.size)
        val event = w.publisher.events.single()
        assertEquals(21600L, event.margin)
        assertEquals(changes.single(), event.change)
        assertEquals(stale.dueDate.plusDays(9), event.change.newFilingDueDate)
    }

    @Test
    fun `INV-AC-31585 an extension record emits the event with the margin and the granted date`() {
        val w = EmWorld()
        val stale = w.storeStale()
        w.extend(stale, LocalDate.of(2026, 11, 30))
        val event = w.publisher.events.single()
        assertEquals(LocalDate.of(2026, 11, 30), event.change.newFilingDueDate)
        assertEquals(21600L, event.margin)
    }

    @Test
    fun `INV-AC-31585 the margin is read before the due date is stored, in both flows`() {
        val a = EmWorld()
        a.storeStale()
        a.recompute()
        assertTrue(a.log.calls.indexOf("setDueDate") > a.log.calls.lastIndexOf("pack"), a.log.calls.toString())
        val b = EmWorld()
        val stale = b.storeStale()
        b.extend(stale, LocalDate.of(2026, 11, 30))
        assertTrue(b.log.calls.indexOf("setDueDate") > b.log.calls.lastIndexOf("pack"), b.log.calls.toString())
    }

    @Test
    fun `INV-AC-31585 no pack bound to the entity fails the extension naming the entity and stores nothing`() {
        val w = EmWorld()
        val stale = w.storeStale()
        w.hasPack = false
        val e = assertThrows(CalendarPackCoverageException::class.java) { w.extend(stale, LocalDate.of(2026, 11, 30)) }
        assertTrue(e.message!!.contains("ENT-A"), e.message)
        assertEquals(
            stale.dueDate,
            w.periods
                .inForce(w.entity.id)
                .single()
                .dueDate,
        )
        assertTrue(w.publisher.events.isEmpty())
        assertTrue(w.extensions.records.isEmpty())
        assertTrue("setDueDate" !in w.log.calls)
        // the recomputation of an entity the planner cannot plan changes nothing and stores nothing
        assertTrue(w.recompute().isEmpty())
        assertTrue(w.publisher.events.isEmpty())
    }

    @Test
    fun `INV-AC-31585 a pack without a margin fails with the coverage exception and stores no date and no event`() {
        val w = EmWorld(margin = null)
        val stale = w.storeStale()
        assertThrows(CalendarPackCoverageException::class.java) { w.recompute() }
        assertEquals(
            stale.dueDate,
            w.periods
                .inForce(w.entity.id)
                .single()
                .dueDate,
        )
        assertTrue(w.publisher.events.isEmpty())
        assertTrue("setDueDate" !in w.log.calls)
        assertThrows(CalendarPackCoverageException::class.java) { w.extend(stale, LocalDate.of(2026, 11, 30)) }
        assertEquals(
            stale.dueDate,
            w.periods
                .inForce(w.entity.id)
                .single()
                .dueDate,
        )
        assertTrue(w.publisher.events.isEmpty())
        assertTrue(w.extensions.records.isEmpty())
        assertTrue("setDueDate" !in w.log.calls)
    }

    @Test
    fun `INV-AC-31585 a failure after the margin read rolls the whole extension back`() {
        val w = EmWorld()
        val stale = w.storeStale()
        w.publisher.failAfterAppend = true
        assertThrows(IllegalStateException::class.java) { w.extend(stale, LocalDate.of(2026, 11, 30)) }
        assertEquals(
            stale.dueDate,
            w.periods
                .inForce(w.entity.id)
                .single()
                .dueDate,
        )
        assertTrue(w.publisher.events.isEmpty())
        assertTrue(w.extensions.records.isEmpty())
    }

    @Test
    fun `INV-AC-31585 the dry run changes reads no margin and no pack-bound seconds`() {
        val w = EmWorld(margin = null)
        val stale = w.storeStale()
        val changes = w.recomputation.changes(w.entity, EM_EFFECTIVE, null, DueDateCause.Pack("p", "2", EM_EFFECTIVE))
        assertEquals(1, changes.size)
        assertEquals(stale.dueDate.plusDays(9), changes.single().newFilingDueDate)
        assertTrue(w.publisher.events.isEmpty())
    }
}
