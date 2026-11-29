package com.dynokore.gst.submission.adapters

import com.dynokore.gst.submission.adapters.persistence.JooqMissedWindowParts
import com.dynokore.gst.submission.adapters.persistence.JooqWindowPartStateStore
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.WindowPartState
import com.dynokore.gst.submission.application.completeness.FindingSpan
import com.dynokore.gst.submission.application.completeness.ReadWindowFindings
import com.dynokore.gst.submission.application.completeness.SPAN_UNKNOWN_PERIOD
import com.dynokore.gst.submission.application.completeness.StoredState
import com.dynokore.gst.submission.application.completeness.WINDOW_FINDING_CODE
import com.dynokore.gst.submission.application.completeness.WindowFinding
import com.dynokore.gst.submission.application.completeness.WindowIdentity
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The window finding of a period read from the window part rows of the test database (INV-AC-27724). The rows are read
 * twice: by the runtime role under the bound tenant (row-level security), and by the superuser, which bypasses
 * row-level security, so that the tenant condition of the adapter is proved on its own.
 */
class MissedWindowPartsDbTest {
    private val connection =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).also { it.autoCommit = false }
    private val unrestricted = SubmissionDb.superuser().also { it.autoCommit = false }
    private val t1 = UUID.randomUUID()
    private val t2 = UUID.randomUUID()
    private var bound = t1

    private fun runner(
        on: Connection,
        bind: Boolean,
    ) = object : TransactionRunner {
        override fun <T> inTransaction(block: () -> T): T {
            if (bind) SignedBindings.bind(on, bound)
            return block().also { on.commit() }
        }
    }

    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val writer = JooqWindowPartStateStore(dsl, runner(connection, bind = true))
    private val underRowSecurity = ReadWindowFindings(JooqMissedWindowParts(dsl, runner(connection, bind = true)))
    private val withoutRowSecurity =
        ReadWindowFindings(
            JooqMissedWindowParts(DSL.using(unrestricted, SQLDialect.POSTGRES), runner(unrestricted, bind = false)),
        )

    @AfterEach
    fun close() {
        connection.close()
        unrestricted.close()
    }

    @Suppress("LongParameterList")
    private fun write(
        period: String,
        from: String,
        to: String,
        state: StoredState = StoredState.MISSED,
        entity: String = "E1",
        tenant: UUID = t1,
        unit: String = "BU-01",
        type: String = "POS",
        version: Long = 1,
    ) {
        bound = tenant
        writer.record(
            TenantId(tenant),
            entity,
            period,
            LocalDate.parse(from),
            LocalDate.parse(to),
            WindowIdentity(unit, type),
            state,
            version,
        ) shouldBe true
    }

    /** The finding of tenant T1, which both readers must agree on. */
    private fun finding(
        period: String,
        entity: String = "E1",
    ): WindowFinding? {
        bound = t1
        val restricted = underRowSecurity.execute(TenantId(t1), entity, period)
        withClue("without row-level security") {
            withoutRowSecurity.execute(TenantId(t1), entity, period) shouldBe restricted
        }
        return restricted
    }

    private fun windows(
        period: String,
        entity: String = "E1",
    ): List<FindingSpan> = finding(period, entity)?.windows.orEmpty()

    private fun missedAt(
        period: String,
        from: String,
        unit: String = "BU-01",
    ): Instant {
        bound = t1
        val w = WindowPartState.WINDOW_PART_STATE
        return runner(connection, bind = true)
            .inTransaction {
                dsl
                    .select(w.MISSED_AT)
                    .from(w)
                    .where(w.TENANT_ID.eq(t1))
                    .and(w.ENTITY_REF.eq("E1"))
                    .and(w.PERIOD_REF.eq(period))
                    .and(w.PART_FROM.eq(LocalDate.parse(from)))
                    .and(w.BUSINESS_UNIT_REF.eq(unit))
                    .fetchSingle()
                    .value1()
            }.shouldNotBeNull()
            .toInstant()
    }

    private fun span(
        from: String,
        to: String,
        spanKnown: Boolean = true,
    ) = FindingSpan(LocalDate.parse(from), LocalDate.parse(to), spanKnown)

    private val a = span("2026-05-01", "2026-05-07")
    private val b = span("2026-05-08", "2026-05-14")
    private val u = span("2026-04-01", "2026-04-30", spanKnown = false)

    /** A and B of E1 P1 (B written first), C closed, D of E1 P2, F of E2 P1, and a part of tenant T2 in E1 P1. */
    private fun knownRows() {
        write("P1", "2026-05-08", "2026-05-14")
        write("P1", "2026-05-01", "2026-05-07")
        write("P1", "2026-05-15", "2026-05-21", StoredState.NOT_FAILING)
        write("P2", "2026-06-01", "2026-06-07")
        write("P1", "2026-05-22", "2026-05-28", entity = "E2")
        write("P1", "2026-05-29", "2026-05-31", tenant = t2)
    }

    /** U of E1, a row of E2, a CLOSED row of E1 and a row of tenant T2, all of unknown span. */
    private fun unknownRows() {
        write(SPAN_UNKNOWN_PERIOD, "2026-04-01", "2026-04-30")
        write(SPAN_UNKNOWN_PERIOD, "2026-03-01", "2026-03-31", entity = "E2")
        write(SPAN_UNKNOWN_PERIOD, "2026-02-01", "2026-02-28", StoredState.NOT_FAILING)
        write(SPAN_UNKNOWN_PERIOD, "2026-01-01", "2026-01-31", tenant = t2)
    }

    @Test
    fun `INV-AC-27724 case 1 one finding with A and B raised at the earlier missed instant`() {
        knownRows()
        val earlier = minOf(missedAt("P1", "2026-05-01"), missedAt("P1", "2026-05-08"))
        finding("P1") shouldBe WindowFinding(WINDOW_FINDING_CODE, earlier, listOf(a, b))
    }

    @Test
    fun `INV-AC-27724 case 2 a period without a part and without an unknown-span row gives none`() {
        knownRows()
        finding("P3").shouldBeNull()
    }

    @Test
    fun `INV-AC-27724 case 3 after D is closed its period gives none`() {
        knownRows()
        windows("P2") shouldBe listOf(span("2026-06-01", "2026-06-07"))
        write("P2", "2026-06-01", "2026-06-07", StoredState.NOT_FAILING, version = 2)
        finding("P2").shouldBeNull()
    }

    @Test
    fun `INV-AC-27724 case 4 another period, another entity and another tenant never appear`() {
        knownRows()
        windows("P1") shouldBe listOf(a, b)
        windows("P2") shouldBe listOf(span("2026-06-01", "2026-06-07"))
        windows("P1", "E2") shouldBe listOf(span("2026-05-22", "2026-05-28"))
    }

    @Test
    fun `INV-AC-27724 case 4 the bound tenant limits the rows when another tenant is asked for`() {
        knownRows()
        bound = t1
        underRowSecurity.execute(TenantId(t2), "E1", "P1").shouldBeNull()
    }

    @Test
    fun `INV-AC-27724 case 5 an unknown-span part is listed in every period of its entity`() {
        knownRows()
        unknownRows()
        windows("P1") shouldBe listOf(u, a, b)
        windows("P3") shouldBe listOf(u)
        finding("P3")?.raisedAt shouldBe missedAt(SPAN_UNKNOWN_PERIOD, "2026-04-01")
        // U was written after A and B, so the earliest instant is still theirs
        finding("P1")?.raisedAt shouldBe missedAt("P1", "2026-05-08")
    }

    @Test
    fun `INV-AC-27724 case 6 unknown-span rows of another entity or tenant and closed ones appear in no E1 result`() {
        knownRows()
        unknownRows()
        windows("P1") shouldBe listOf(u, a, b)
        windows("P2") shouldBe listOf(u, span("2026-06-01", "2026-06-07"))
        windows("P3") shouldBe listOf(u)
        windows("P1", "E2") shouldBe
            listOf(span("2026-03-01", "2026-03-31", spanKnown = false), span("2026-05-22", "2026-05-28"))
    }

    @Test
    fun `INV-AC-27724 case 7 a part of another period inside U in any state supersedes U everywhere`() {
        StoredState.entries.forEach { state ->
            // a business unit per state, so that each row G supersedes only its own U
            val unit = "BU-$state"
            write(SPAN_UNKNOWN_PERIOD, "2026-04-01", "2026-04-30", entity = "E-$state", unit = unit)
            windows("P3", "E-$state") shouldBe listOf(u)
            write("P0", "2026-04-10", "2026-04-12", state, entity = "E-$state", unit = unit)
            val own = if (state == StoredState.MISSED) listOf(span("2026-04-10", "2026-04-12")) else emptyList()
            withClue(state) {
                windows("P3", "E-$state").shouldBe(emptyList())
                windows("P0", "E-$state") shouldBe own
                windows(SPAN_UNKNOWN_PERIOD, "E-$state").shouldBe(emptyList())
            }
        }
    }

    @Test
    fun `INV-AC-27724 case 7 after G of period P0 is written U appears in no result`() {
        knownRows()
        unknownRows()
        windows("P1") shouldBe listOf(u, a, b)
        write("P0", "2026-04-10", "2026-04-12", StoredState.NOT_FAILING)
        windows("P1") shouldBe listOf(a, b)
        windows("P2") shouldBe listOf(span("2026-06-01", "2026-06-07"))
        finding("P3").shouldBeNull()
        finding("P0").shouldBeNull()
    }

    @Test
    fun `INV-AC-27724 case 7 a part with the same dates as U supersedes it`() {
        write(SPAN_UNKNOWN_PERIOD, "2026-04-01", "2026-04-30")
        write("P0", "2026-04-01", "2026-04-30", StoredState.NOT_FAILING)
        finding("P3").shouldBeNull()
    }

    @Test
    fun `INV-AC-27724 case 7 a part not inside U, or of another entity, tenant or unknown span, leaves U listed`() {
        write(SPAN_UNKNOWN_PERIOD, "2026-04-01", "2026-04-30")
        write("P0", "2026-03-31", "2026-04-02", StoredState.NOT_FAILING)
        write("P0", "2026-04-29", "2026-05-01", StoredState.NOT_FAILING)
        write("P0", "2026-04-10", "2026-04-12", StoredState.NOT_FAILING, entity = "E2")
        write("P0", "2026-04-10", "2026-04-12", StoredState.NOT_FAILING, tenant = t2)
        write(SPAN_UNKNOWN_PERIOD, "2026-04-10", "2026-04-12", StoredState.NOT_FAILING)
        windows("P3") shouldBe listOf(u)
    }

    @Test
    fun `INV-AC-27724 case 8 equal dates of two business units are one window raised at the earlier instant`() {
        write("P1", "2026-05-01", "2026-05-07", unit = "BU-02")
        write("P1", "2026-05-01", "2026-05-07")
        val earlier = missedAt("P1", "2026-05-01", "BU-02")
        (earlier < missedAt("P1", "2026-05-01")) shouldBe true
        finding("P1") shouldBe WindowFinding(WINDOW_FINDING_CODE, earlier, listOf(a))
    }

    @Test
    fun `INV-AC-27724 case 8 a part inside U of another business unit or category leaves U listed`() {
        write(SPAN_UNKNOWN_PERIOD, "2026-04-01", "2026-04-30")
        write("P0", "2026-04-10", "2026-04-12", StoredState.NOT_FAILING, unit = "BU-02")
        windows("P3") shouldBe listOf(u)
        write("P0", "2026-04-13", "2026-04-15", StoredState.NOT_FAILING, type = "STI")
        windows("P3") shouldBe listOf(u)
    }
}
