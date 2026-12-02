package com.dynokore.gst.canonical.application.document

import com.dynokore.gst.canonical.domain.document.Direction
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

class ReleaseApportionmentHoldTest {
    private val tenant = UUID.fromString("00000000-0000-4000-8000-0000000000aa")

    private fun id(n: Int) = UUID.fromString("00000000-0000-4000-8000-00000000000$n")

    private fun doc(
        n: Int,
        state: String,
        reasons: List<String>,
        entity: String = "E1",
        dates: Pair<String, String> = "2026-07-15" to "2026-07-15",
    ) = HoldableDocument(
        id(n),
        entity,
        Direction.PURCHASE,
        LocalDate.parse(dates.first),
        LocalDate.parse(dates.second),
        "2026-Q3",
        state,
        reasons,
    )

    private val docs = mutableMapOf<UUID, HoldableDocument>()
    private val staged = mutableListOf<ReleasedEvent>()
    private val asked = mutableListOf<Triple<String, String, LocalDate>>()
    private var electionFrom: LocalDate? = LocalDate.parse("2026-07-01")

    private val store =
        object : DocumentReleaseStore {
            override fun lockForRelease(docUuid: UUID): HoldableDocument? = docs[docUuid]

            override fun markReleased(docUuid: UUID) {
                docs[docUuid] = docs.getValue(docUuid).copy(state = DocumentStates.INGESTED, holdReasons = emptyList())
            }

            override fun heldWithReasons(
                entityRef: String,
                reasons: List<String>,
            ): List<UUID> =
                docs.values
                    .filter {
                        it.entityRef == entityRef && it.state == DocumentStates.HELD && it.holdReasons == reasons
                    }.map { it.docUuid }
        }

    private val presence =
        ProfileElectionPresence { t, e, attribute, on ->
            t shouldBe tenant
            asked += Triple(e, attribute, on)
            attribute == "apportionmentMode" && electionFrom?.let { !on.isBefore(it) } == true
        }

    private val useCase =
        ReleaseApportionmentHold(
            store,
            presence,
            { staged += it },
            object : TransactionRunner {
                override fun <T> inTransaction(block: () -> T): T = block()
            },
        )

    private fun seed() {
        listOf(
            doc(1, "HELD", listOf("PER-012")),
            doc(2, "HELD", listOf("PER-011", "PER-012")),
            doc(3, "HELD", listOf("ING-017")),
            doc(4, "HELD", listOf("PER-012"), entity = "E2"),
            doc(5, "INGESTED", emptyList()),
        ).forEach { docs[it.docUuid] = it }
    }

    @Test
    fun `INV-AC-26478 releases H1 only, stages one event, leaves H2 to H5 unchanged and a second run stages nothing`() {
        seed()
        val before = docs.toMap()
        useCase.release(tenant, "E1") shouldBe mapOf(id(1) to ReleaseResult.RELEASED)
        docs[id(1)] shouldBe before.getValue(id(1)).copy(state = DocumentStates.INGESTED, holdReasons = emptyList())
        staged shouldBe listOf(ReleasedEvent(id(1), listOf("PER-012"), "E1"))
        (2..5).forEach { docs[id(it)] shouldBe before[id(it)] }
        asked shouldBe listOf(Triple("E1", "apportionmentMode", LocalDate.parse("2026-07-15")))
        useCase.release(tenant, "E1") shouldBe emptyMap()
        staged.size shouldBe 1
    }

    @Test
    fun `INV-AC-26478 an election taking effect on 2026-08-01 leaves H1 HELD with no event`() {
        seed()
        electionFrom = LocalDate.parse("2026-08-01")
        useCase.release(tenant, "E1") shouldBe mapOf(id(1) to ReleaseResult.NOT_HELD)
        docs.getValue(id(1)).state shouldBe DocumentStates.HELD
        docs.getValue(id(1)).holdReasons shouldBe listOf("PER-012")
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-26478 no election at all leaves the document HELD`() {
        seed()
        electionFrom = null
        useCase.release(tenant, "E1")
        docs.getValue(id(1)).state shouldBe DocumentStates.HELD
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-26478 a stored reason PER-0121 is not PER-012 and its document stays held`() {
        docs[id(1)] = doc(1, "HELD", listOf("PER-0121"))
        docs[id(2)] = doc(2, "HELD", listOf("per-012"))
        useCase.release(tenant, "E1") shouldBe emptyMap()
        docs.getValue(id(1)).state shouldBe DocumentStates.HELD
        docs.getValue(id(2)).state shouldBe DocumentStates.HELD
        staged shouldBe emptyList()
    }

    @Test
    fun `INV-AC-26478 differing dates elect on the transaction date, not the document date`() {
        docs[id(6)] = doc(6, "HELD", listOf("PER-012"), dates = "2026-09-01" to "2026-07-15")
        docs[id(7)] = doc(7, "HELD", listOf("PER-012"), dates = "2026-09-01" to "2026-07-01")
        electionFrom = LocalDate.parse("2026-07-10")
        useCase.release(tenant, "E1") shouldBe
            mapOf(id(6) to ReleaseResult.RELEASED, id(7) to ReleaseResult.NOT_HELD)
        staged shouldBe listOf(ReleasedEvent(id(6), listOf("PER-012"), "E1"))
        docs.getValue(id(7)).state shouldBe DocumentStates.HELD
    }
}
