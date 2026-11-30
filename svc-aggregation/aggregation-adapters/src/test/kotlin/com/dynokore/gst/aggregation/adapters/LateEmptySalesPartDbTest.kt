package com.dynokore.gst.aggregation.adapters

import com.dynokore.gst.aggregation.adapters.events.AggregateReadyOutbox
import com.dynokore.gst.aggregation.adapters.events.ShortCodeUsedOutbox
import com.dynokore.gst.aggregation.adapters.persistence.JooqAggregateStore
import com.dynokore.gst.aggregation.adapters.persistence.JooqHandOffStore
import com.dynokore.gst.aggregation.adapters.persistence.JooqTransactionStore
import com.dynokore.gst.aggregation.adapters.persistence.JooqUsedShortCodes
import com.dynokore.gst.aggregation.adapters.persistence.JooqWindowStore
import com.dynokore.gst.aggregation.application.CloseWindows
import com.dynokore.gst.aggregation.application.DatedTransaction
import com.dynokore.gst.aggregation.application.HandOnAggregates
import com.dynokore.gst.aggregation.application.IntakeAggregate
import com.dynokore.gst.aggregation.application.LatePart
import com.dynokore.gst.aggregation.application.LateTarget
import com.dynokore.gst.aggregation.application.PeriodSpans
import com.dynokore.gst.aggregation.application.PlacedTransaction
import com.dynokore.gst.aggregation.application.Placement
import com.dynokore.gst.aggregation.application.ShortCodes
import com.dynokore.gst.aggregation.domain.AggregateType
import com.dynokore.gst.aggregation.domain.AggregationWindow
import com.dynokore.gst.aggregation.domain.Cadence
import com.dynokore.gst.aggregation.domain.PeriodSpan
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
import java.sql.Connection
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private val day = LocalDate.of(2027, 3, 10)
private val tick = LocalDate.of(2027, 3, 15)
private val spans =
    PeriodSpans.Known(listOf(PeriodSpan(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 31), "2027-03")))
private val salesKey = "window:BU-L:POS:D:$day:$day"
private val creditKey = "window-credit:BU-L:POS:D:$day:$day"
private val lateSalesKey = "window-late:BU-L:POS:D:$day:$day:1"
private val lateCreditKey = "window-late-credit:BU-L:POS:D:$day:$day:1"
private const val EMPTY_ENTITY = "E-EMPTY"
private const val WAIT_SECONDS = 30L

/** While [usable] is false the business unit has no short code, so no aggregate can be made. */
private class Codes : ShortCodes {
    var usable = true

    override fun entityCode(entityRef: String) = "E1"

    override fun businessUnitCode(businessUnitRef: String) = "B1".takeIf { usable }
}

private fun entry(
    type: String,
    name: String,
) = CatalogueEntry(type, name, setOf("aggregation-svc"))

/** One tenant's stores over a runtime connection, and the closing run built the way the job builds it. */
private class World(
    val tenant: UUID,
    val connection: Connection,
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
    private val aggregates = JooqAggregateStore(dsl, runner, tenants, used)
    private val handOffs = JooqHandOffStore(dsl, runner, tenants, aggregates)
    private val transactions = JooqTransactionStore(dsl, runner, tenants).scoped("BU-L", AggregateType.POS)
    val codes = Codes()
    private val close =
        CloseWindows(windows, { _, _, _ -> spans }, IntakeAggregate(codes, aggregates), { })

    fun run() = close.execute(tick)

    /** The ids of the aggregates one hand-off run publishes. */
    fun handOn(): List<String> {
        val published = mutableListOf<String>()
        HandOnAggregates(handOffs) { published += it.aggregateId.toString() }.execute(EMPTY_ENTITY)
        return published
    }

    fun due() = handOffs.due(EMPTY_ENTITY).map { it.aggregateId.toString() }

    fun listed(): List<LatePart> = windows.closedPartsWithLateTransactions()

    /** Opens the window of [day] with no transaction in it. */
    fun open(date: LocalDate = day) {
        windows.place(EMPTY_ENTITY, "BU-L", AggregateType.POS, date, Cadence.DAILY)
    }

    fun store(
        ref: String,
        amount: String,
        credit: Boolean,
        state: WindowState = WindowState.CLOSED,
        date: LocalDate = day,
    ) {
        open(date)
        val placement = Placement(AggregationWindow.containing(Cadence.DAILY, date), state)
        val transaction = DatedTransaction(ref, date, "SR-STD", amount, isCreditNote = credit)
        transactions.store(EMPTY_ENTITY, "SK-$ref", 1, listOf(PlacedTransaction(transaction, placement)))
    }

    /** Closes a part that holds no transaction; returns its sales aggregate. */
    fun closeEmptyPart(): String {
        open()
        run()
        return idOfKey(tenant, salesKey)
    }

    /** Closes a part that holds only a credit note; returns its sales and its credit-note aggregate. */
    fun closeCreditOnlyPart(): Pair<String, String> {
        store("C0", "-10.00", true, WindowState.OPEN)
        run()
        return idOfKey(tenant, salesKey) to idOfKey(tenant, creditKey)
    }
}

private fun <T> world(
    tenant: UUID = UUID.randomUUID(),
    block: (World) -> T,
): T =
    AggregationDb.connect(AggregationDb.RUNTIME, AggregationDb.RUNTIME_PASSWORD).use { connection ->
        connection.autoCommit = false
        block(World(tenant, connection))
    }

private fun rows(sql: String): List<String> =
    AggregationDb.superuser().use { c ->
        c.createStatement().use { s ->
            s.executeQuery(sql).use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() }
        }
    }

private fun exec(sql: String) =
    AggregationDb.superuser().use { c ->
        c.autoCommit = true
        c.createStatement().use { it.executeUpdate(sql) }
    }

private fun mark(
    id: String,
    assignment: String,
) = exec("update aggregation.aggregate set $assignment where aggregate_id = '$id'") shouldBe 1

private fun transmit(id: String) = mark(id, "transmitted_at = now()")

private fun idOfKey(
    tenant: UUID,
    key: String,
) = rows("select aggregate_id::text from aggregation.aggregate where tenant_id = '$tenant' and source_key = '$key'")
    .single()

/** The aggregate holding the transaction; "none" when no aggregate holds it. */
private fun holder(
    tenant: UUID,
    ref: String,
) = rows(
    "select coalesce(aggregate_id::text, 'none') from aggregation.aggregate_transaction " +
        "where tenant_id = '$tenant' and transaction_ref = '$ref'",
).single()

private fun aggregateCount(tenant: UUID) =
    rows("select count(*)::text from aggregation.aggregate where tenant_id = '$tenant'").single().toInt()

/** What names the document of an aggregate: its id, number, sequence, source key and kind. */
private fun identity(id: String) =
    rows(
        "select concat_ws(',', aggregate_id, document_number, sequence, source_key, source_revision) " +
            "from aggregation.aggregate where aggregate_id = '$id'",
    ).single()

private fun flags(id: String) =
    rows(
        "select supplementary::text || ',' || credit_note::text from aggregation.aggregate " +
            "where aggregate_id = '$id'",
    ).single()

private fun lineAmounts(id: String) =
    rows("select amount from aggregation.aggregate_line where aggregate_id = '$id' order by position")

private fun partNames(tenant: UUID) =
    rows(
        "select aggregate_id::text || ',' || coalesce(credit_note_aggregate_id::text, 'none') " +
            "from aggregation.aggregate_window_part where tenant_id = '$tenant'",
    ).single()

/** The stored mark of the one part row of the tenant. */
private fun filledLate(tenant: UUID) =
    rows(
        "select sales_filled_late::text from aggregation.aggregate_window_part where tenant_id = '$tenant'",
    ).single()

/** The stored mark of the part row of one sales aggregate, for a tenant with more than one part row. */
private fun filledLateOf(salesId: String) =
    rows(
        "select sales_filled_late::text from aggregation.aggregate_window_part where aggregate_id = '$salesId'",
    ).single()

private fun sequenceNumbers(tenant: UUID) =
    rows("select sequence::text from aggregation.aggregate where tenant_id = '$tenant' order by 1")

/** The lines and transaction rows of one aggregate, to show that it gains, loses and changes none. */
private fun content(id: String) =
    rows(
        "select coalesce((select json_agg(l order by position)::text from aggregation.aggregate_line l " +
            "where l.aggregate_id = '$id'), '') || " +
            "coalesce((select json_agg(t order by transaction_ref)::text " +
            "from aggregation.aggregate_transaction t where t.aggregate_id = '$id'), '')",
    ).single()

/** Every aggregate, line, transaction and part row of the tenant, as text. */
private fun dump(tenant: UUID) =
    listOf("aggregate", "aggregate_line", "aggregate_transaction", "aggregate_window_part").flatMap { table ->
        rows(
            "select row_to_json(r)::text from aggregation.$table r where r.tenant_id = '$tenant' order by 1",
        )
    }

/** An empty sales aggregate in the state [assignment] gains no line and its late sales stay unassigned. */
private fun neverFilled(assignment: String) {
    world { w ->
        val sales = w.closeEmptyPart()
        mark(sales, assignment)
        w.store("L-S", "7.50", false)
        val before = dump(w.tenant)

        w.listed() shouldBe emptyList()
        w.run()

        dump(w.tenant) shouldBe before
        filledLate(w.tenant) shouldBe "false"
    }
}

/** Two closed parts of one tenant: the empty one is filled; the one with sales lines at its close is untouched. */
private fun fillBesideAPartWithSalesLines() {
    world { w ->
        val otherDay = day.plusDays(1)
        w.store("S0", "100.00", false, WindowState.OPEN, otherDay)
        w.open()
        w.run()
        val empty = idOfKey(w.tenant, salesKey)
        val withLines = idOfKey(w.tenant, "window:BU-L:POS:D:$otherDay:$otherDay")
        w.store("L-S", "7.50", false)

        w.run()

        holder(w.tenant, "L-S") shouldBe empty
        filledLateOf(empty) shouldBe "true"
        filledLateOf(withLines) shouldBe "false"
        val before = content(withLines)
        val count = aggregateCount(w.tenant)
        w.store("L-C", "-2.25", true, date = otherDay)

        w.listed() shouldBe emptyList()
        w.run()

        holder(w.tenant, "L-C") shouldBe "none"
        aggregateCount(w.tenant) shouldBe count
        content(withLines) shouldBe before
    }
}

private fun backendOf(connection: Connection): Int =
    connection
        .createStatement()
        .use { s ->
            s.executeQuery("select pg_backend_pid()").use { r ->
                r.next()
                r.getInt(1)
            }
        }.also { connection.commit() }

/** Returns once [backend] waits for a lock or [running] has ended; fails after [WAIT_SECONDS]. */
private fun awaitLockWaitOrEnd(
    backend: Int,
    running: CompletableFuture<*>,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
    val waiting = "select count(*)::text from pg_stat_activity where pid = $backend and wait_event_type = 'Lock'"
    while (!running.isDone && rows(waiting).single() == "0") {
        check(System.nanoTime() < deadline) { "the fill neither ended nor waited for a lock" }
        Thread.onSpinWait()
    }
}

/** Case (a): a part closed with no transaction and filled; refunds that arrive later make its first credit note. */
private fun refundsAfterFillOfAnEmptyPart(transmitSales: Boolean) {
    world { w ->
        val sales = w.closeEmptyPart()
        w.store("L-S", "7.50", false)
        w.run()
        filledLate(w.tenant) shouldBe "true"
        w.handOn() shouldBe listOf(sales)
        if (transmitSales) transmit(sales)
        val before = content(sales)
        w.store("L-C", "-2.25", true)
        w.listed().map { it.isCreditNote to it.target } shouldBe listOf(true to LateTarget.FirstCreditNote)

        w.run()

        val credit = idOfKey(w.tenant, creditKey)
        holder(w.tenant, "L-C") shouldBe credit
        flags(credit) shouldBe "false,true"
        partNames(w.tenant) shouldBe "$sales,$credit"
        content(sales) shouldBe before
        val after = dump(w.tenant)
        w.run()
        dump(w.tenant) shouldBe after
    }
}

/**
 * INV-AC-29881 over the real database under the tenant-bound runtime role: the late transactions of a closed part whose
 * sales aggregate holds no line go into the first document of their kind of that part (INV-REQ-439).
 */
class LateEmptySalesPartDbTest {
    @Test
    fun `INV-AC-29881 a part closed with no transaction gets late sales and late refunds in first documents`() {
        world { w ->
            val sales = w.closeEmptyPart()
            val named = identity(sales)
            val count = aggregateCount(w.tenant)
            w.due() shouldBe emptyList()
            w.store("L-S1", "7.50", false)
            w.store("L-S2", "2.50", false)
            w.store("L-C", "-2.25", true)
            w.listed().map { it.isCreditNote to it.target } shouldBe
                listOf(false to LateTarget.EmptySales(UUID.fromString(sales)), true to LateTarget.FirstCreditNote)

            w.run()

            aggregateCount(w.tenant) shouldBe count + 1
            val credit = idOfKey(w.tenant, creditKey)
            holder(w.tenant, "L-S1") shouldBe sales
            holder(w.tenant, "L-S2") shouldBe sales
            holder(w.tenant, "L-C") shouldBe credit
            identity(sales) shouldBe named
            flags(sales) shouldBe "false,false"
            flags(credit) shouldBe "false,true"
            lineAmounts(sales) shouldBe listOf("10.00")
            lineAmounts(credit) shouldBe listOf("-2.25")
            partNames(w.tenant) shouldBe "$sales,$credit"

            val after = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe after

            w.handOn().sorted() shouldBe listOf(sales, credit).sorted()
            w.handOn() shouldBe emptyList()
            val handedOn = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe handedOn
        }
    }

    @Test
    fun `INV-AC-29881 a credit-only part with a transmitted credit note gets a supplementary credit note`() {
        world { w ->
            val (sales, credit) = w.closeCreditOnlyPart()
            val named = identity(sales)
            w.handOn() shouldBe listOf(credit)
            transmit(credit)
            val before = content(credit)
            val count = aggregateCount(w.tenant)
            w.store("L-S", "7.50", false)
            w.store("L-C", "-2.25", true)

            w.run()

            aggregateCount(w.tenant) shouldBe count + 1
            holder(w.tenant, "L-S") shouldBe sales
            identity(sales) shouldBe named
            flags(sales) shouldBe "false,false"
            val supplementary = idOfKey(w.tenant, lateCreditKey)
            holder(w.tenant, "L-C") shouldBe supplementary
            flags(supplementary) shouldBe "true,true"
            content(credit) shouldBe before
            partNames(w.tenant) shouldBe "$sales,$credit"
            w.handOn().count { it == sales } shouldBe 1
            w.handOn() shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-29881 late refunds wait until the credit note of the part is transmitted`() {
        world { w ->
            val (sales, credit) = w.closeCreditOnlyPart()
            w.store("L-S", "7.50", false)
            w.store("L-C", "-2.25", true)

            w.listed().map { it.isCreditNote } shouldBe listOf(false)
            w.run()

            holder(w.tenant, "L-S") shouldBe sales
            holder(w.tenant, "L-C") shouldBe "none"
            w.handOn().sorted() shouldBe listOf(sales, credit).sorted()
            val before = content(credit)
            val waiting = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe waiting

            transmit(credit)
            transmit(sales)
            w.run()

            holder(w.tenant, "L-C") shouldBe idOfKey(w.tenant, lateCreditKey)
            content(credit) shouldBe before
        }
    }

    @Test
    fun `INV-AC-29881 late refunds of a filled part with an untransmitted credit note stay unassigned`() {
        world { w ->
            val (_, credit) = w.closeCreditOnlyPart()
            val before = content(credit)
            val count = aggregateCount(w.tenant)
            w.store("L-C", "-2.25", true)

            w.listed() shouldBe emptyList()
            w.run()

            holder(w.tenant, "L-C") shouldBe "none"
            aggregateCount(w.tenant) shouldBe count
            content(credit) shouldBe before

            transmit(credit)
            w.listed().map { it.target } shouldBe listOf(LateTarget.Supplementary)
            w.run()

            holder(w.tenant, "L-C") shouldBe idOfKey(w.tenant, lateCreditKey)
            content(credit) shouldBe before
        }
    }

    @Test
    fun `INV-AC-29881 a second batch before transmission waits and becomes a supplementary after it`() {
        world { w ->
            val sales = w.closeEmptyPart()
            w.store("L-1", "1.00", false)
            w.run()
            val filled = content(sales)
            w.store("L-2", "2.00", false)
            val count = aggregateCount(w.tenant)

            w.run()

            holder(w.tenant, "L-2") shouldBe "none"
            w.handOn() shouldBe listOf(sales)
            w.run()
            holder(w.tenant, "L-2") shouldBe "none"
            aggregateCount(w.tenant) shouldBe count
            content(sales) shouldBe filled

            transmit(sales)
            w.run()

            val supplementary = idOfKey(w.tenant, lateSalesKey)
            holder(w.tenant, "L-1") shouldBe sales
            holder(w.tenant, "L-2") shouldBe supplementary
            flags(supplementary) shouldBe "true,false"
            content(sales) shouldBe filled
            val after = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe after
        }
    }

    @Test
    fun `INV-AC-29881 a handed-on empty sales aggregate is never filled`() = neverFilled("handed_on_at = now()")

    @Test
    fun `INV-AC-29881 a transmitted empty sales aggregate is never filled`() = neverFilled("transmitted_at = now()")

    @Test
    fun `INV-AC-29881 a superseded empty sales aggregate is never filled`() =
        neverFilled("superseded_by = '${UUID.randomUUID()}'")

    @Test
    fun `INV-AC-29881 late refunds make the first credit note while a handed-on empty sales aggregate stays`() {
        world { w ->
            val sales = w.closeEmptyPart()
            mark(sales, "handed_on_at = now()")
            w.store("L-C", "-2.25", true)

            w.run()

            val credit = idOfKey(w.tenant, creditKey)
            holder(w.tenant, "L-C") shouldBe credit
            flags(credit) shouldBe "false,true"
            content(sales) shouldBe ""
            partNames(w.tenant) shouldBe "$sales,$credit"
        }
    }

    @Test
    fun `INV-AC-29881 an aggregate handed on or issued between listing and filling gains no line`() {
        listOf("handed_on_at = now()", "transmitted_at = now()", "superseded_by = '${UUID.randomUUID()}'")
            .forEach { assignment ->
                world { w ->
                    val sales = w.closeEmptyPart()
                    w.store("L-S", "7.50", false)
                    val listed = w.listed().single()
                    mark(sales, assignment)
                    val before = dump(w.tenant)

                    w.windows.assignLate(listed, UUID.fromString(sales))

                    dump(w.tenant) shouldBe before
                    filledLate(w.tenant) shouldBe "false"
                }
            }
    }

    @Test
    fun `INV-AC-29881 a stale listing adds nothing to a sales aggregate that was filled since`() {
        world { w ->
            val sales = w.closeEmptyPart()
            w.store("L-1", "1.00", false)
            val stale = w.listed().single()
            w.windows.assignLate(stale, UUID.fromString(sales))
            w.store("L-2", "2.00", false)
            val before = dump(w.tenant)

            w.windows.assignLate(stale, UUID.fromString(sales))

            dump(w.tenant) shouldBe before
            holder(w.tenant, "L-2") shouldBe "none"
        }
    }

    @Test
    fun `INV-AC-29881 the fill waits for a hand-off that holds the row and then writes nothing`() {
        world { w ->
            val sales = w.closeEmptyPart()
            w.store("L-S", "7.50", false)
            val listed = w.listed().single()
            val backend = backendOf(w.connection)
            val fill =
                AggregationDb.superuser().use { other ->
                    other.autoCommit = false
                    other.createStatement().use {
                        it.executeUpdate(
                            "update aggregation.aggregate set handed_on_at = now() where aggregate_id = '$sales'",
                        )
                    }
                    val running =
                        CompletableFuture.runAsync { w.windows.assignLate(listed, UUID.fromString(sales)) }
                    awaitLockWaitOrEnd(backend, running)
                    other.commit()
                    running
                }

            fill.get(WAIT_SECONDS, TimeUnit.SECONDS)

            holder(w.tenant, "L-S") shouldBe "none"
            content(sales) shouldBe ""
            filledLate(w.tenant) shouldBe "false"
        }
    }

    @Test
    fun `INV-AC-29881 no row of another tenant is read or written`() {
        val other = UUID.randomUUID()
        var theirs = emptyList<LatePart>()
        var theirSales = ""
        world(other) { w ->
            theirSales = w.closeEmptyPart()
            w.store("L-S", "999.00", false)
            w.store("L-C", "-999.00", true)
            theirs = w.listed()
        }
        val before = dump(other)
        world { w ->
            val sales = w.closeEmptyPart()
            w.store("L-S", "1.00", false)
            w.store("L-C", "-1.00", true)
            w.listed().map { it.target } shouldBe
                listOf(LateTarget.EmptySales(UUID.fromString(sales)), LateTarget.FirstCreditNote)
            w.windows.assignLate(theirs.first(), UUID.fromString(theirSales))
            dump(other) shouldBe before

            w.run()

            holder(w.tenant, "L-S") shouldBe sales
            lineAmounts(sales) shouldBe listOf("1.00")
            lineAmounts(holder(w.tenant, "L-C")) shouldBe listOf("-1.00")
        }
        theirs.size shouldBe 2
        dump(other) shouldBe before
        filledLate(other) shouldBe "false"
    }

    @Test
    fun `INV-AC-29881 a fill that finds no transaction left to assign records nothing`() {
        world { w ->
            val sales = w.closeEmptyPart()
            w.store("L-S", "7.50", false)
            val listed = w.listed().single()
            exec("delete from aggregation.aggregate_transaction where tenant_id = '${w.tenant}'") shouldBe 1
            val before = dump(w.tenant)

            w.windows.assignLate(listed, UUID.fromString(sales))

            dump(w.tenant) shouldBe before
            filledLate(w.tenant) shouldBe "false"
        }
    }

    @Test
    fun `INV-AC-29881 the fill records itself on the part row in its own transaction and a close does not`() {
        world { w ->
            val (sales, _) = w.closeCreditOnlyPart()
            filledLate(w.tenant) shouldBe "false"
            w.store("L-S", "7.50", false)

            w.run()

            filledLate(w.tenant) shouldBe "true"
            rows(
                "select (p.xmin::text = l.xmin::text)::text from aggregation.aggregate_window_part p " +
                    "join aggregation.aggregate_line l on l.aggregate_id = p.aggregate_id " +
                    "where p.aggregate_id = '$sales'",
            ) shouldBe listOf("true")
        }
    }

    @Test
    fun `INV-AC-29881 refunds after the fill make the first credit note before the sales are transmitted`() =
        refundsAfterFillOfAnEmptyPart(transmitSales = false)

    @Test
    fun `INV-AC-29881 refunds after the fill make the first credit note after the sales are transmitted`() =
        refundsAfterFillOfAnEmptyPart(transmitSales = true)

    @Test
    fun `INV-AC-29881 refunds after the fill wait for the credit note even when the sales are transmitted`() {
        world { w ->
            val (sales, credit) = w.closeCreditOnlyPart()
            w.store("L-S", "7.50", false)
            w.run()
            filledLate(w.tenant) shouldBe "true"
            w.handOn().sorted() shouldBe listOf(sales, credit).sorted()
            transmit(sales)
            val salesContent = content(sales)
            val creditContent = content(credit)
            val count = aggregateCount(w.tenant)
            w.store("L-C", "-2.25", true)

            w.listed() shouldBe emptyList()
            w.run()

            holder(w.tenant, "L-C") shouldBe "none"
            aggregateCount(w.tenant) shouldBe count

            transmit(credit)
            w.run()

            val supplementary = idOfKey(w.tenant, lateCreditKey)
            holder(w.tenant, "L-C") shouldBe supplementary
            flags(supplementary) shouldBe "true,true"
            partNames(w.tenant) shouldBe "$sales,$credit"
            content(sales) shouldBe salesContent
            content(credit) shouldBe creditContent
            val after = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe after
        }
    }

    @Test
    fun `INV-AC-29881 refunds after the fill follow a transmitted credit note before the sales are transmitted`() {
        world { w ->
            val (sales, credit) = w.closeCreditOnlyPart()
            w.handOn() shouldBe listOf(credit)
            transmit(credit)
            w.store("L-S", "7.50", false)
            w.run()
            filledLate(w.tenant) shouldBe "true"
            val salesContent = content(sales)
            val creditContent = content(credit)
            w.store("L-C", "-2.25", true)

            w.run()

            val supplementary = idOfKey(w.tenant, lateCreditKey)
            holder(w.tenant, "L-C") shouldBe supplementary
            flags(supplementary) shouldBe "true,true"
            partNames(w.tenant) shouldBe "$sales,$credit"
            content(sales) shouldBe salesContent
            content(credit) shouldBe creditContent
            val after = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe after
        }
    }

    @Test
    fun `INV-AC-29881 a first credit note that cannot be made in the filling run is made by a later run`() {
        world { w ->
            val sales = w.closeEmptyPart()
            val numbers = sequenceNumbers(w.tenant)
            w.codes.usable = false
            w.store("L-S", "7.50", false)
            w.store("L-C", "-2.25", true)

            w.run()

            holder(w.tenant, "L-S") shouldBe sales
            holder(w.tenant, "L-C") shouldBe "none"
            sequenceNumbers(w.tenant) shouldBe numbers
            partNames(w.tenant) shouldBe "$sales,none"
            filledLate(w.tenant) shouldBe "true"
            val filled = content(sales)
            w.run()
            holder(w.tenant, "L-C") shouldBe "none"

            w.codes.usable = true
            w.run()

            val credit = idOfKey(w.tenant, creditKey)
            holder(w.tenant, "L-C") shouldBe credit
            flags(credit) shouldBe "false,true"
            partNames(w.tenant) shouldBe "$sales,$credit"
            content(sales) shouldBe filled
            val after = dump(w.tenant)
            w.run()
            dump(w.tenant) shouldBe after
        }
    }

    @Test
    fun `INV-AC-29881 a part with sales lines at its close keeps its refunds until the sales are transmitted`() {
        world { w ->
            w.store("S0", "100.00", false, WindowState.OPEN)
            w.run()
            val sales = idOfKey(w.tenant, salesKey)
            filledLate(w.tenant) shouldBe "false"
            val before = content(sales)
            val count = aggregateCount(w.tenant)
            w.store("L-C", "-2.25", true)

            w.listed() shouldBe emptyList()
            w.run()

            holder(w.tenant, "L-C") shouldBe "none"
            aggregateCount(w.tenant) shouldBe count

            transmit(sales)
            w.run()

            val supplementary = idOfKey(w.tenant, lateCreditKey)
            holder(w.tenant, "L-C") shouldBe supplementary
            flags(supplementary) shouldBe "true,true"
            partNames(w.tenant) shouldBe "$sales,none"
            filledLate(w.tenant) shouldBe "false"
            content(sales) shouldBe before
        }
    }

    @Test
    fun `INV-AC-29881 a fill records itself on the filled part only and another part of the tenant keeps its rules`() =
        fillBesideAPartWithSalesLines()

    @Test
    fun `INV-AC-29881 the runtime role may update only the credit note and the fill record of a part row`() {
        rows(
            "select column_name::text from information_schema.column_privileges " +
                "where grantee = 'aggregation_runtime' and table_schema = 'aggregation' " +
                "and table_name = 'aggregate_window_part' and privilege_type = 'UPDATE' order by 1",
        ) shouldBe listOf("credit_note_aggregate_id", "sales_filled_late")
        rows(
            "select privilege_type::text from information_schema.role_table_grants " +
                "where grantee = 'aggregation_runtime' and table_schema = 'aggregation' " +
                "and table_name = 'aggregate_window_part' order by 1",
        ) shouldBe listOf("INSERT", "SELECT")
        rows(
            "select (version::bigint > 202611251500)::text from aggregation.flyway_schema_history " +
                "where success and description = 'window part sales filled late'",
        ) shouldBe listOf("true")
    }
}
