package com.dynokore.gst.payload.application.apcheck

import com.dynokore.gst.payload.domain.ApCheckRecord
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate

/** INV-AC-31575: the AP's check only for one connection with a record and the exact selection; else the System's. */
class ApCheckSelectorTest {
    private val rely = "RELY_ON_AP_CHECK"
    private val system = "SYSTEM_EVERY_PATH"
    private val day = LocalDate.of(2026, 3, 15)

    private class Records(
        private val held: Set<Pair<String, String>>,
        private val fail: Boolean = false,
    ) : ApCheckRecordStore {
        val finds = mutableListOf<Pair<String, String>>()

        override fun insertIfAbsent(
            entityRef: String,
            record: ApCheckRecord,
        ): Boolean = error("not used")

        override fun find(
            entityRef: String,
            connectionRef: String,
        ): ApCheckRecord? {
            finds += entityRef to connectionRef
            if (fail) error("record read failed")
            return if (entityRef to connectionRef in held) ApCheckRecord(connectionRef, "U-1", Instant.EPOCH) else null
        }

        override fun existsForEntity(entityRef: String): Boolean = error("not used")
    }

    private class Source(
        private val answer: () -> ApCheckSelection,
    ) : ApCheckSelectionSource {
        val calls = mutableListOf<Triple<String, String, LocalDate>>()

        override fun selectionOf(
            entityRef: String,
            connectionRef: String,
            on: LocalDate,
        ): ApCheckSelection {
            calls += Triple(entityRef, connectionRef, on)
            return answer()
        }
    }

    private val logged = mutableListOf<Pair<String, String>>()

    private fun selector(
        connections: EntityConnections,
        source: ApCheckSelectionSource,
        records: ApCheckRecordStore,
    ) = ApCheckSelector(connections, source, records) { e, r -> logged += e to r }

    private fun one(connection: String = "C-1") = EntityConnections { setOf(connection) }

    private fun set(key: String) = Source { ApCheckSelection.Set(key) }

    @Test
    fun `INV-AC-31575 one connection, exactly RELY_ON_AP_CHECK and a record give the AP's check read for e c and d`() {
        val source = set(rely)
        selector(one(), source, Records(setOf("E-1" to "C-1"))).optionOf("E-1", day) shouldBe rely
        source.calls shouldContainExactly listOf(Triple("E-1", "C-1", day))
    }

    @Test
    fun `INV-AC-31575 no connection names the entity gives the System's check`() {
        selector({ emptySet() }, set(rely), Records(setOf("E-1" to "C-1"))).optionOf("E-1", day) shouldBe system
    }

    @Test
    fun `INV-AC-31575 two connections give the System's check and the first is not taken`() {
        val source = set(rely)
        val records = Records(setOf("E-1" to "C-1", "E-1" to "C-2"))
        selector({ linkedSetOf("C-1", "C-2") }, source, records).optionOf("E-1", day) shouldBe system
        source.calls.size shouldBe 0
    }

    @Test
    fun `INV-AC-31575 a selection of SYSTEM_EVERY_PATH gives the System's check`() {
        selector(one(), set(system), Records(setOf("E-1" to "C-1"))).optionOf("E-1", day) shouldBe system
    }

    @Test
    fun `INV-AC-31575 an unusable selection gives the System's check`() {
        val source = Source { ApCheckSelection.Unusable }
        selector(one(), source, Records(setOf("E-1" to "C-1"))).optionOf("E-1", day) shouldBe system
    }

    @Test
    fun `INV-AC-31575 an unknown key gives the System's check`() {
        selector(one(), set("OTHER"), Records(setOf("E-1" to "C-1"))).optionOf("E-1", day) shouldBe system
    }

    @Test
    fun `INV-AC-31575 a record for another connection of the entity does not count`() {
        val records = Records(setOf("E-1" to "C-2"))
        selector(one("C-1"), set(rely), records).optionOf("E-1", day) shouldBe system
        records.finds shouldContainExactly listOf("E-1" to "C-1")
    }

    @Test
    fun `INV-AC-31575 a failing connection lookup gives the System's check and is logged with the entity`() {
        selector({ error("replica down") }, set(rely), Records(emptySet())).optionOf("E-7", day) shouldBe system
        logged.single().first shouldBe "E-7"
        logged.single().second shouldContain "replica down"
    }

    @Test
    fun `INV-AC-31575 a failing selection read gives the System's check and is logged with the entity`() {
        val source = Source { error("policy down") }
        selector(one(), source, Records(setOf("E-1" to "C-1"))).optionOf("E-7", day) shouldBe system
        logged.single().first shouldBe "E-7"
        logged.single().second shouldContain "policy down"
    }

    @Test
    fun `INV-AC-31575 a failing record read gives the System's check and is logged with the entity`() {
        selector(one(), set(rely), Records(emptySet(), fail = true)).optionOf("E-7", day) shouldBe system
        logged.single().first shouldBe "E-7"
        logged.single().second shouldContain "record read failed"
    }

    @Test
    fun `INV-AC-31575 the date passed is the draft's date and not the clock`() {
        val old = LocalDate.of(2001, 1, 2)
        val source = set(rely)
        selector(one(), source, Records(setOf("E-1" to "C-1"))).optionOf("E-1", old)
        source.calls.single().third shouldBe old
    }
}
