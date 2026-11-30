package com.dynokore.gst.submission.application.amendment

import com.dynokore.gst.submission.application.arrival.CodeRaising
import com.dynokore.gst.submission.application.arrival.CodeSignals
import com.dynokore.gst.submission.application.arrival.RaisedCode
import com.dynokore.gst.submission.application.arrival.RaisedCodes
import com.dynokore.gst.submission.application.arrival.RegisteredDocument
import com.dynokore.gst.submission.application.arrival.RegisteredDocuments
import com.dynokore.gst.submission.application.queue.CatalogueEntry
import com.dynokore.gst.submission.application.queue.ErrorCatalogue
import com.dynokore.gst.submission.domain.amendment.BaselineCase
import com.dynokore.gst.submission.domain.amendment.EarlierVersion
import com.dynokore.gst.submission.domain.metrics.RowKind
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class DecideBaselineTest {
    private val now = Instant.parse("2026-11-30T03:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val tenant = TenantId(UUID.randomUUID())
    private val holdId = UUID.randomUUID()

    private var earlier = emptyList<EarlierVersion>()
    private var entry: RegisteredDocument? = RegisteredDocument("E-001", "2026-Q1", RowKind.entries.first())
    private val historyReads = mutableListOf<Triple<TenantId, String, Int>>()
    private val inserted = mutableListOf<List<Any>>()
    private val appended = mutableListOf<Pair<TenantId, RaisedCode>>()
    private val staged = mutableListOf<RaisedCode>()

    private val history =
        object : DespatchHistory {
            override fun versionsBelow(
                tenant: TenantId,
                docUuid: String,
                version: Int,
            ): List<EarlierVersion> {
                historyReads += Triple(tenant, docUuid, version)
                return earlier
            }
        }
    private val holds =
        object : AmendmentHolds {
            override fun insert(
                tenant: TenantId,
                docUuid: String,
                version: Int,
                holdId: UUID,
                entityRef: String,
                code: String,
                raisedAt: Instant,
            ) {
                inserted += listOf(tenant, docUuid, version, holdId, entityRef, code, raisedAt)
            }
        }
    private val register =
        object : RegisteredDocuments {
            override fun find(
                tenant: TenantId,
                docUuid: String,
            ): RegisteredDocument? = entry.takeIf { tenant == this@DecideBaselineTest.tenant && docUuid == "D1" }
        }
    private val raisedCodes =
        object : RaisedCodes {
            override fun append(
                tenant: TenantId,
                raised: RaisedCode,
                raisedAt: Instant,
            ): Boolean {
                appended += tenant to raised
                return true
            }
        }
    private val signals =
        object : CodeSignals {
            override fun stage(raised: RaisedCode) {
                staged += raised
            }
        }
    private val sut =
        DecideBaseline(
            history,
            holds,
            register,
            CodeRaising(ErrorCatalogue { CatalogueEntry(it, "Tax operations", null) }, raisedCodes, signals, clock),
            clock,
        ) { holdId }

    private fun version(state: LifecycleState) = EarlierVersion(1, state, 1, now.minusSeconds(60))

    private fun assertNothingRecorded() {
        inserted.shouldBeEmpty()
        appended.shouldBeEmpty()
        staged.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30714 unsafe stores one hold and raises SUB-015 once`() {
        earlier = listOf(version(LifecycleState.DEAD_LETTERED))

        sut.decide(tenant, "D1", 2) shouldBe BaselineCase.Unsafe

        historyReads shouldBe listOf(Triple(tenant, "D1", 2))
        inserted shouldBe listOf(listOf(tenant, "D1", 2, holdId, "E-001", "SUB-015", now))
        appended.map { it.first } shouldBe listOf(tenant)
        val raised = staged.single()
        appended.single().second shouldBe raised
        listOf(raised.docUuid, raised.version, raised.entityRef, raised.periodRef, raised.code) shouldBe
            listOf("D1", 2, "E-001", "2026-Q1", "SUB-015")
    }

    @Test
    fun `INV-AC-30714 compare stores no hold and raises no code`() {
        earlier = listOf(version(LifecycleState.ACKNOWLEDGED))

        sut.decide(tenant, "D1", 2) shouldBe BaselineCase.Compare(1)

        assertNothingRecorded()
    }

    @Test
    fun `INV-AC-30714 first submission stores no hold and raises no code`() {
        earlier = listOf(version(LifecycleState.REJECTED))

        sut.decide(tenant, "D1", 2) shouldBe BaselineCase.FirstSubmission

        assertNothingRecorded()
    }

    @Test
    fun `INV-AC-30714 unsafe without a register entry throws and stores no hold`() {
        earlier = listOf(version(LifecycleState.DEAD_LETTERED))
        entry = null

        shouldThrow<IllegalStateException> { sut.decide(tenant, "D1", 2) }

        assertNothingRecorded()
    }
}
