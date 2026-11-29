package com.dynokore.gst.aggregation.adapters

import com.dynokore.gst.aggregation.adapters.events.AggregateReadyOutbox
import com.dynokore.gst.aggregation.adapters.events.ShortCodeUsedOutbox
import com.dynokore.gst.aggregation.adapters.persistence.JooqAggregateStore
import com.dynokore.gst.aggregation.adapters.persistence.JooqTransactionStore
import com.dynokore.gst.aggregation.adapters.persistence.JooqUsedShortCodes
import com.dynokore.gst.aggregation.adapters.persistence.JooqWindowStore
import com.dynokore.gst.aggregation.application.CloseWindows
import com.dynokore.gst.aggregation.application.DatedTransaction
import com.dynokore.gst.aggregation.application.IntakeAggregate
import com.dynokore.gst.aggregation.application.IntakeCommand
import com.dynokore.gst.aggregation.application.IntakeOutcome
import com.dynokore.gst.aggregation.application.OpenWindow
import com.dynokore.gst.aggregation.application.PeriodSpans
import com.dynokore.gst.aggregation.application.PlacedTransaction
import com.dynokore.gst.aggregation.application.Placement
import com.dynokore.gst.aggregation.application.ShortCodes
import com.dynokore.gst.aggregation.domain.AggregateType
import com.dynokore.gst.aggregation.domain.AggregationWindow
import com.dynokore.gst.aggregation.domain.Cadence
import com.dynokore.gst.aggregation.domain.PeriodSpan
import com.dynokore.gst.aggregation.domain.WindowPart
import com.dynokore.gst.aggregation.domain.WindowState
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-29423 over the real database: two business units of one entity with the same window dates never share an
 * aggregate (INV-REQ-434), also when an earlier release left a part or a late supplementary under its own key.
 */
class BusinessUnitCloseDbTest {
    private val day = LocalDate.of(2027, 3, 10)
    private val tick = LocalDate.of(2027, 3, 15)
    private val spans =
        PeriodSpans.Known(listOf(PeriodSpan(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 31), "2027-03")))
    private val entity = "E-001"

    private class Codes : ShortCodes {
        override fun entityCode(entityRef: String) = "E1"

        override fun businessUnitCode(businessUnitRef: String) = "B1"
    }

    private fun entry(
        type: String,
        name: String,
    ) = CatalogueEntry(type, name, setOf("aggregation-svc"))

    /** One tenant's stores over a runtime connection, and the closing run built the way the job builds it. */
    private inner class World(
        private val tenant: UUID,
        connection: java.sql.Connection,
        spans: PeriodSpans,
    ) {
        private val runner =
            object : TransactionRunner {
                override fun <R> inTransaction(block: () -> R): R {
                    SignedBindings.bind(connection, tenant)
                    return try {
                        block().also { connection.commit() }
                    } catch (failure: Throwable) {
                        connection.rollback()
                        throw failure
                    }
                }
            }
        private val tenants =
            object : TenantContext {
                override fun current() = TenantId(tenant)

                override fun currentActor(): String = SignedBindings.ACTOR

                override fun <R> bind(
                    tenant: TenantId,
                    actor: String,
                    block: () -> R,
                ): R = block()
            }
        private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
        private val writer =
            JdbcOutboxWriter(
                dsl,
                "aggregation",
                "aggregation-svc",
                "aggregation-svc-0",
                EventCatalogue(
                    listOf(
                        entry(AggregateReadyOutbox.TYPE, "gst.aggregation.aggregate-ready.v1"),
                        entry(ShortCodeUsedOutbox.TYPE, "gst.aggregation.short-code-used.v1"),
                    ),
                ),
                Clock.systemUTC(),
            )
        val windows = JooqWindowStore(dsl, runner, tenants)
        private val used = JooqUsedShortCodes(dsl, tenants, ShortCodeUsedOutbox(writer, tenants))
        private val intake = IntakeAggregate(Codes(), JooqAggregateStore(dsl, runner, tenants, used))
        private val transactions = JooqTransactionStore(dsl, runner, tenants)
        private val close = CloseWindows(windows, { _, _, _ -> spans }, intake, { })

        fun close() = close.execute(tick)

        fun add(
            unit: String,
            ref: String,
            amount: String,
            state: WindowState = WindowState.OPEN,
            cadence: Cadence = Cadence.DAILY,
        ) {
            val placement = Placement(AggregationWindow.containing(cadence, day), state)
            windows.place(entity, unit, AggregateType.POS, day, cadence)
            val transaction = DatedTransaction(ref, day, "SR-STD", amount, isCreditNote = amount.startsWith("-"))
            transactions
                .scoped(unit, AggregateType.POS)
                .store(entity, "SK-$ref", 1, listOf(PlacedTransaction(transaction, placement)))
        }

        fun late(
            unit: String,
            ref: String,
            amount: String,
        ) = add(unit, ref, amount, WindowState.CLOSED)

        /** The intake of an earlier release, whose key names no business unit; it stores no line. */
        fun storedEarlier(
            unit: String,
            key: String,
            credit: Boolean = false,
            supplementary: Boolean = false,
        ): String {
            val command =
                IntakeCommand(
                    entity,
                    unit,
                    AggregateType.POS,
                    day,
                    day,
                    key,
                    1,
                    isCreditNote = credit,
                    isSupplementary = supplementary,
                )
            return (intake.execute(command) as IntakeOutcome.Created).aggregate.aggregateId.toString()
        }

        /** An earlier release closing the daily part of [unit], with the aggregates it made under its own keys. */
        fun closedEarlier(
            unit: String,
            sales: String,
            credit: String,
        ) {
            val window = OpenWindow(entity, unit, AggregateType.POS, AggregationWindow.containing(Cadence.DAILY, day))
            val part = WindowPart(day, day, "2027-03")
            windows.closePart(window, part, UUID.fromString(sales))
            windows.closeCreditNotes(window, part, UUID.fromString(credit))
        }

        /** A late supplementary the earlier release made and filled under [key]. */
        fun filledEarlier(
            unit: String,
            key: String,
        ): String {
            val id = storedEarlier(unit, key, supplementary = true)
            val late = windows.closedPartsWithLateTransactions().single { it.window.businessUnitRef == unit }
            windows.assignLate(late, UUID.fromString(id))
            return id
        }

        fun transmit() =
            AggregationDb.superuser().use { c ->
                c.autoCommit = true
                c.createStatement().use {
                    it.executeUpdate(
                        "update aggregation.aggregate set transmitted_at = now() where tenant_id = '$tenant'",
                    )
                }
            }

        private fun rows(sql: String): List<String> =
            AggregationDb.superuser().use { c ->
                c.createStatement().use { s ->
                    s
                        .executeQuery(sql)
                        .use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() }
                }
            }

        fun aggregateOf(ref: String) =
            rows(
                "select aggregate_id::text from aggregation.aggregate_transaction " +
                    "where tenant_id = '$tenant' and transaction_ref = '$ref'",
            ).single()

        /** `business unit|source key|line amounts` of the aggregate. */
        fun described(id: String) =
            rows(
                "select a.business_unit_ref || '|' || a.source_key || '|' || " +
                    "coalesce((select string_agg(l.amount, ',' order by l.position) " +
                    "from aggregation.aggregate_line l where l.aggregate_id = a.aggregate_id), '') " +
                    "from aggregation.aggregate a where a.aggregate_id = '$id'",
            ).single()

        fun aggregateCount() =
            rows("select count(*)::text from aggregation.aggregate where tenant_id = '$tenant'").single().toInt()

        fun documentCount() =
            rows("select count(distinct document_number)::text from aggregation.aggregate where tenant_id = '$tenant'")
                .single()
                .toInt()

        /** Transactions that hold the id of an aggregate of another business unit. */
        fun crossed() =
            rows(
                "select count(*)::text from aggregation.aggregate_transaction t join aggregation.aggregate a " +
                    "on a.aggregate_id = t.aggregate_id where t.tenant_id = '$tenant' " +
                    "and a.business_unit_ref <> t.business_unit_ref",
            ).single().toInt()

        fun assignments() =
            rows(
                "select transaction_ref || '=' || coalesce(aggregate_id::text, '') " +
                    "from aggregation.aggregate_transaction where tenant_id = '$tenant' order by 1",
            )
    }

    private fun world(
        spans: PeriodSpans = this.spans,
        block: (World) -> Unit,
    ) {
        val tenant = UUID.randomUUID()
        AggregationDb.connect(AggregationDb.RUNTIME, AggregationDb.RUNTIME_PASSWORD).use { connection ->
            connection.autoCommit = false
            block(World(tenant, connection, spans))
        }
    }

    private fun key(
        prefix: String,
        unit: String,
    ) = "$prefix:$unit:POS:D:$day:$day"

    private fun earlier(prefix: String) = "$prefix:$entity:POS:$day:$day"

    @Test
    fun `INV-AC-29423 two business units with the same dates get sales, credit and late aggregates of their own`() {
        world { w ->
            w.add("BU-01", "S1", "100.00")
            w.add("BU-01", "C1", "-10.00")
            w.close()
            val first = listOf("S1", "C1").map { w.described(w.aggregateOf(it)) }
            w.add("BU-02", "S2", "200.00")
            w.add("BU-02", "C2", "-20.00")
            w.close()
            listOf("S1", "C1").map { w.described(w.aggregateOf(it)) } shouldBe first
            w.transmit()
            w.late("BU-01", "L1", "1.00")
            w.late("BU-01", "R1", "-0.10")
            w.late("BU-02", "L2", "2.00")
            w.late("BU-02", "R2", "-0.20")

            w.close()

            listOf("S1", "C1", "S2", "C2", "L1", "R1", "L2", "R2").map { w.described(w.aggregateOf(it)) } shouldBe
                listOf(
                    "BU-01|${key("window", "BU-01")}|100.00",
                    "BU-01|${key("window-credit", "BU-01")}|-10.00",
                    "BU-02|${key("window", "BU-02")}|200.00",
                    "BU-02|${key("window-credit", "BU-02")}|-20.00",
                    "BU-01|${key("window-late", "BU-01")}:1|1.00",
                    "BU-01|${key("window-late-credit", "BU-01")}:1|-0.10",
                    "BU-02|${key("window-late", "BU-02")}:1|2.00",
                    "BU-02|${key("window-late-credit", "BU-02")}:1|-0.20",
                )
            w.aggregateCount() shouldBe 8
            w.documentCount() shouldBe 8
            w.crossed() shouldBe 0
            val before = w.assignments()

            w.close()

            w.aggregateCount() shouldBe 8
            w.assignments() shouldBe before
        }
    }

    @Test
    fun `INV-AC-29423 a half-done part under the earlier key is finished by its own business unit only`() {
        world { w ->
            w.add("BU-01", "S1", "100.00")
            w.add("BU-01", "C1", "-10.00")
            w.add("BU-02", "S2", "200.00")
            w.add("BU-02", "C2", "-20.00")
            val sales = w.storedEarlier("BU-01", earlier("window"))
            val credit = w.storedEarlier("BU-01", earlier("window-credit"), credit = true)

            w.close()

            w.aggregateOf("S1") shouldBe sales
            w.aggregateOf("C1") shouldBe credit
            w.described(w.aggregateOf("S2")) shouldBe "BU-02|${key("window", "BU-02")}|200.00"
            w.described(w.aggregateOf("C2")) shouldBe "BU-02|${key("window-credit", "BU-02")}|-20.00"
            w.aggregateCount() shouldBe 4
            w.crossed() shouldBe 0
        }
    }

    @Test
    fun `INV-AC-29423 an unfilled late supplementary under the earlier key is filled by its own business unit only`() {
        world { w ->
            w.add("BU-01", "S1", "100.00")
            w.add("BU-02", "S2", "200.00")
            w.close()
            w.transmit()
            val halfDone = w.storedEarlier("BU-01", "${earlier("window-late")}:1", supplementary = true)
            w.late("BU-01", "L1", "1.00")
            w.late("BU-02", "L2", "2.00")

            w.close()

            w.aggregateOf("L1") shouldBe halfDone
            w.described(w.aggregateOf("L2")) shouldBe "BU-02|${key("window-late", "BU-02")}:1|2.00"
            w.aggregateCount() shouldBe 4
            w.crossed() shouldBe 0
        }
    }

    @Test
    fun `INV-AC-29423 the late number counts a unit's own filled supplementaries under both prefixes`() {
        world { w ->
            w.add("BU-01", "S1", "100.00")
            w.add("BU-02", "S2", "200.00")
            w.close()
            w.transmit()
            // the earlier release numbered across units: BU-01 took key 1 and BU-02 key 2
            w.late("BU-01", "OLD1", "1.00")
            val one = w.filledEarlier("BU-01", "${earlier("window-late")}:1")
            w.late("BU-02", "OLD2", "2.00")
            val two = w.filledEarlier("BU-02", "${earlier("window-late")}:2")
            w.transmit()
            val filled = listOf(w.described(one), w.described(two))
            w.late("BU-01", "NEW1", "3.00")
            w.late("BU-02", "NEW2", "4.00")

            w.close()

            w.described(w.aggregateOf("NEW1")) shouldBe "BU-01|${key("window-late", "BU-01")}:2|3.00"
            w.described(w.aggregateOf("NEW2")) shouldBe "BU-02|${key("window-late", "BU-02")}:2|4.00"
            listOf(w.described(one), w.described(two)) shouldBe filled
            w.transmit()
            w.late("BU-01", "LAST1", "5.00")

            w.close()

            w.described(w.aggregateOf("LAST1")) shouldBe "BU-01|${key("window-late", "BU-01")}:3|5.00"
            w.aggregateCount() shouldBe 7
            w.crossed() shouldBe 0
        }
    }

    @Test
    fun `INV-AC-29423 the empty sales aggregate of a closed credit-only part is not reused by another part`() {
        // the day is a period of its own, so the week holding it has a part of exactly that day
        val oneDay =
            PeriodSpans.Known(
                listOf(
                    PeriodSpan(LocalDate.of(2027, 3, 1), day.minusDays(1), "A"),
                    PeriodSpan(day, day, "B"),
                    PeriodSpan(day.plusDays(1), LocalDate.of(2027, 3, 31), "C"),
                ),
            )
        world(oneDay) { w ->
            w.add("BU-01", "C1", "-10.00")
            val sales = w.storedEarlier("BU-01", earlier("window"))
            val credit = w.storedEarlier("BU-01", earlier("window-credit"), credit = true)
            w.closedEarlier("BU-01", sales, credit)
            w.add("BU-01", "S1", "50.00", cadence = Cadence.WEEKLY)

            w.close()

            w.aggregateOf("C1") shouldBe credit
            w.described(w.aggregateOf("S1")) shouldBe "BU-01|window:BU-01:POS:W:$day:$day|50.00"
            w.described(sales) shouldBe "BU-01|${earlier("window")}|"
            w.crossed() shouldBe 0
        }
    }

    @Test
    fun `INV-AC-29423 a closed part names its sales and its credit-note aggregate, within its tenant only`() {
        world { w ->
            w.add("BU-01", "C1", "-10.00")
            val sales = w.storedEarlier("BU-01", earlier("window"))
            val credit = w.storedEarlier("BU-01", earlier("window-credit"), credit = true)
            val unnamed = w.storedEarlier("BU-01", "unnamed")
            w.closedEarlier("BU-01", sales, credit)

            w.windows.isClosedWith(UUID.fromString(sales)) shouldBe true
            w.windows.isClosedWith(UUID.fromString(credit)) shouldBe true
            w.windows.isClosedWith(UUID.fromString(unnamed)) shouldBe false
            world { other -> other.windows.isClosedWith(UUID.fromString(sales)) shouldBe false }
        }
    }
}
