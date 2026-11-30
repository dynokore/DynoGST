package com.dynokore.gst.canonical.application.document

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/** The branches of the period move of a document row (INV-AC-30955, INV-REQ-582 behaviour 2). */
class DocumentPeriodReassignmentTest {
    private val doc = UUID.randomUUID()
    private val idA = UUID.randomUUID()
    private val idB = UUID.randomUUID()
    private val day = LocalDate.of(2026, 4, 2)

    private class Rows(
        private val stored: DocumentRowPeriod?,
    ) : DocumentPeriodRows {
        val locked = mutableListOf<UUID>()
        val moves = mutableListOf<Triple<UUID, String, UUID?>>()

        override fun lockPeriod(docUuid: UUID): DocumentRowPeriod? {
            locked += docUuid
            return stored
        }

        override fun movePeriod(
            docUuid: UUID,
            prescribedPeriodRef: String,
            prescribedPeriodId: UUID?,
        ) {
            moves += Triple(docUuid, prescribedPeriodRef, prescribedPeriodId)
        }
    }

    private val staged = mutableListOf<PeriodReassignedEvent>()

    private fun record(
        rows: Rows,
        ref: String,
        id: UUID?,
    ) = DocumentPeriodReassignment(
        rows,
        object : PeriodReassignedPublisher {
            override fun stage(event: PeriodReassignedEvent) {
                staged += event
            }
        },
    ).record(DocumentPeriodAssignment(doc, "E-001", ref, id, day))

    private fun reassigned() = PeriodReassignedEvent(doc, "E-001", "2026-Q1", "2026-Q2", "DOCUMENT_VERSION", day)

    @Test
    fun `INV-AC-30955 a different reference moves the row to the given id and stages one event`() {
        val rows = Rows(DocumentRowPeriod("2026-Q1", idA))
        record(rows, "2026-Q2", idB)
        rows.locked shouldBe listOf(doc)
        rows.moves shouldBe listOf(Triple(doc, "2026-Q2", idB))
        staged shouldBe listOf(reassigned())
    }

    @Test
    fun `INV-AC-30955 a different reference with no id clears the earlier id`() {
        val rows = Rows(DocumentRowPeriod("2026-Q1", idA))
        record(rows, "2026-Q2", null)
        rows.moves shouldBe listOf(Triple(doc, "2026-Q2", null))
        staged shouldBe listOf(reassigned())
    }

    @Test
    fun `INV-AC-30955 a stored reference with no stored id is compared by the reference`() {
        val rows = Rows(DocumentRowPeriod("2026-Q1", null))
        record(rows, "2026-Q2", null)
        rows.moves shouldBe listOf(Triple(doc, "2026-Q2", null))
        staged shouldBe listOf(reassigned())
    }

    @Test
    fun `INV-AC-30955 the same reference with the same id or no id writes and stages nothing`() {
        listOf(idA, null).forEach { given ->
            val rows = Rows(DocumentRowPeriod("2026-Q1", idA))
            record(rows, "2026-Q1", given)
            rows.moves.shouldBeEmpty()
        }
        staged.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 the same reference with a different id takes the id and stages nothing`() {
        listOf(idA, null).forEach { storedId ->
            val rows = Rows(DocumentRowPeriod("2026-Q1", storedId))
            record(rows, "2026-Q1", idB)
            rows.moves shouldBe listOf(Triple(doc, "2026-Q1", idB))
        }
        staged.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a row with neither reference nor id takes the new values and stages nothing`() {
        listOf(idB, null).forEach { given ->
            val rows = Rows(DocumentRowPeriod(null, null))
            record(rows, "2026-Q2", given)
            rows.moves shouldBe listOf(Triple(doc, "2026-Q2", given))
        }
        staged.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a stored id with no stored reference throws and nothing is written or staged`() {
        listOf(idA, idB, null).forEach { given ->
            val rows = Rows(DocumentRowPeriod(null, idA))
            shouldThrow<IllegalStateException> { record(rows, "2026-Q2", given) }
            rows.moves.shouldBeEmpty()
        }
        staged.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a document that is not visible throws and nothing is written or staged`() {
        val rows = Rows(null)
        shouldThrow<IllegalStateException> { record(rows, "2026-Q2", idB) }
        rows.moves.shouldBeEmpty()
        staged.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a blank new reference is refused before the row is read`() {
        listOf("", " ", "\t\n").forEach { blank ->
            val rows = Rows(DocumentRowPeriod("2026-Q1", idA))
            shouldThrow<IllegalArgumentException> { record(rows, blank, idB) }
            rows.locked.shouldBeEmpty()
            rows.moves.shouldBeEmpty()
        }
        staged.shouldBeEmpty()
    }
}
