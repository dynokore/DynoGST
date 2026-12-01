package com.dynokore.gst.submission.adapters

import com.dynokore.gst.submission.adapters.persistence.ExceptionAgeingBands
import com.dynokore.gst.submission.adapters.persistence.JooqExceptionAgeing
import com.dynokore.gst.submission.adapters.persistence.UnreadableCursor
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingCriteria
import com.dynokore.gst.submission.application.compliance.OpenExceptionGroup
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The exception ageing read over PostgreSQL as `submission_runtime` (INV-REQ-980, INV-AC-29878). Every document gets
 * its own period, so the set of periods of a code names the documents that are open for it.
 */
@Suppress("TooManyFunctions", "LargeClass")
class JooqExceptionAgeingDbTest {
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val raised = Instant.parse("2026-11-20T10:00:00Z")
    private val bands = ExceptionAgeingBands(7, 30)
    private val suffix = UUID.randomUUID().toString().take(8)
    private val tenant = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val connections = mutableListOf<Connection>()

    private val connection =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).also {
            it.autoCommit = false
            connections += it
        }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private var bound: UUID = tenant
    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                SignedBindings.bind(connection, bound)
                return try {
                    block().also { connection.commit() }
                } catch (e: Throwable) {
                    connection.rollback()
                    throw e
                }
            }
        }
    private val source = JooqExceptionAgeing(dsl, runner, Clock.fixed(now, ZoneOffset.UTC), bands)

    @AfterEach
    fun cleanUp() {
        connections.forEach { it.close() }
        SubmissionDb.superuser().use { c ->
            c.createStatement().use { st ->
                listOf(tenant, other).forEach { t ->
                    listOf(
                        "raised_code",
                        "version_failure",
                        "prior_solution_hold_resolution",
                        "prior_solution_hold",
                        "provisional_register_entry",
                        "obligation_register_entry",
                        "submission_attempt",
                        "submission",
                    ).forEach { st.execute("delete from submission.$it where tenant_id = '$t'") }
                }
            }
        }
    }

    private fun doc(name: String) = "$name-$suffix"

    private fun sql(
        t: UUID,
        statement: String,
        vararg values: Any?,
    ) {
        bound = t
        runner.inTransaction { dsl.execute(statement, *values) }
        bound = tenant
    }

    private fun at(instant: Instant): OffsetDateTime = instant.atOffset(ZoneOffset.UTC)

    private fun version(
        doc: String,
        version: Int,
        state: String,
        acknowledged: Boolean = false,
        t: UUID = tenant,
    ) = sql(
        t,
        "insert into submission.submission (tenant_id, doc_uuid, version, state, entity_ref, submission_type, " +
            "acknowledgement_id) values (?, ?, ?, ?, 'E1', 'TYPE_1A', ?)",
        t,
        doc(doc),
        version,
        state,
        if (acknowledged) "ack-$doc-$version" else null,
    )

    private fun raisedCode(
        doc: String,
        version: Int,
        code: String,
        instant: Instant = raised,
        t: UUID = tenant,
    ) = sql(
        t,
        "insert into submission.raised_code (tenant_id, doc_uuid, version, entity_ref, period_ref, code, raised_at) " +
            "values (?, ?, ?, 'E1', ?, ?, ?::timestamptz)",
        t,
        doc(doc),
        version,
        "P-$doc",
        code,
        at(instant),
    )

    @Suppress("LongParameterList")
    private fun failure(
        doc: String,
        version: Int,
        state: String,
        code: String,
        instant: Instant = raised,
        period: String? = "P-$doc",
    ) = sql(
        tenant,
        "insert into submission.version_failure (tenant_id, doc_uuid, version, state, code, entity_ref, period_ref, " +
            "raised_at) values (?, ?, ?, ?, ?, 'E1', ?, ?::timestamptz)",
        tenant,
        doc(doc),
        version,
        state,
        code,
        period,
        at(instant),
    )

    private fun registerEntry(
        doc: String,
        period: String,
    ) = sql(
        tenant,
        "insert into submission.obligation_register_entry (tenant_id, doc_uuid, entity_ref, period_ref, due_date, " +
            "in_scope, kind) values (?, ?, 'E1', ?, date '2026-12-31', true, 'INVOICE')",
        tenant,
        doc(doc),
        period,
    )

    private fun provisional(
        doc: String,
        reason: String?,
        period: String = "P-$doc",
    ) = sql(
        tenant,
        "insert into submission.provisional_register_entry (tenant_id, doc_uuid, entity_ref, period_ref, direction, " +
            "document_date, transaction_date, reason_code, docsequence, held_at) " +
            "values (?, ?, 'E1', ?, 'SALE', date '2026-11-01', date '2026-11-01', ?, 1, ?::timestamptz)",
        tenant,
        doc(doc),
        period,
        reason,
        at(raised),
    )

    private fun hold(
        doc: String,
        resolved: Boolean,
        period: String? = "P-$doc",
    ) {
        sql(
            tenant,
            "insert into submission.prior_solution_hold (tenant_id, doc_uuid, version, entity_ref, reason, code, " +
                "raised_at, period_ref) values (?, ?, 1, 'E1', 'NO_PREDECESSOR_ESTABLISHED', 'SUB-017', " +
                "?::timestamptz, ?)",
            tenant,
            doc(doc),
            at(raised),
            period,
        )
        if (resolved) {
            sql(
                tenant,
                "insert into submission.prior_solution_hold_resolution (tenant_id, doc_uuid, version, reason, " +
                    "evidence_ref, resolved_by, resolved_at) values (?, ?, 1, 'r', 'e', 'u', ?::timestamptz)",
                tenant,
                doc(doc),
                at(raised),
            )
        }
    }

    private fun read(
        entityRef: String? = null,
        periodRef: String? = null,
        cursor: String? = null,
        limit: Int = 500,
        t: UUID = tenant,
    ): List<OpenExceptionGroup> {
        bound = t
        return try {
            source.page(TenantId(t), ExceptionAgeingCriteria(entityRef, periodRef, cursor, limit)).groups
        } finally {
            bound = tenant
        }
    }

    /** The documents (by their period) that are open for [code]. */
    private fun open(code: String): Set<String> =
        read().filter { it.code == code }.map { it.periodRef.removePrefix("P-") }.toSet()

    @Test
    fun `INV-AC-29878 SUB-010 is open until that version or a later version holds an acknowledgement`() {
        version("open", 1, "SENT")
        raisedCode("open", 1, "SUB-010")
        version("later", 1, "SENT")
        version("later", 2, "ACKNOWLEDGED", acknowledged = true)
        raisedCode("later", 1, "SUB-010")
        version("own", 1, "ACKNOWLEDGED", acknowledged = true)
        raisedCode("own", 1, "SUB-010")
        version("earlier", 1, "ACKNOWLEDGED", acknowledged = true)
        version("earlier", 2, "SENT")
        raisedCode("earlier", 2, "SUB-010")
        version("otherdoc", 1, "SENT")
        version("otherdoc-ack", 1, "ACKNOWLEDGED", acknowledged = true)
        raisedCode("otherdoc", 1, "SUB-010")
        open("SUB-010") shouldBe setOf("open", "earlier", "otherdoc")
    }

    @Test
    fun `INV-AC-29878 SUB-011 is open exactly while that version is AWAITING_PRECEDING`() {
        version("held", 1, "AWAITING_PRECEDING")
        raisedCode("held", 1, "SUB-011")
        version("released", 1, "READY")
        raisedCode("released", 1, "SUB-011")
        raisedCode("norow", 1, "SUB-011")
        open("SUB-011") shouldBe setOf("held", "norow")
    }

    @Test
    fun `INV-AC-29878 SUB-012 and SUB-013 close on an acknowledgement or an ended state and not on look-alikes`() {
        listOf("SUB-012", "SUB-013").forEach { code ->
            val tag = code.takeLast(2)
            version("open$tag", 1, "BLOCKED")
            raisedCode("open$tag", 1, code)
            version("later$tag", 1, "BLOCKED")
            version("later$tag", 2, "ACKNOWLEDGED", acknowledged = true)
            raisedCode("later$tag", 1, code)
            version("own$tag", 1, "ACKNOWLEDGED", acknowledged = true)
            raisedCode("own$tag", 1, code)
            listOf("SUPERSEDED", "CANCELLED", "WITHDRAWN").forEach {
                version("$it$tag", 1, it)
                raisedCode("$it$tag", 1, code)
            }
            version("earlier$tag", 1, "ACKNOWLEDGED", acknowledged = true)
            version("earlier$tag", 2, "BLOCKED")
            raisedCode("earlier$tag", 2, code)
            version("otherdoc$tag", 1, "BLOCKED")
            version("otherdoc$tag-ack", 1, "ACKNOWLEDGED", acknowledged = true)
            raisedCode("otherdoc$tag", 1, code)
            open(code) shouldBe setOf("open$tag", "earlier$tag", "otherdoc$tag")
        }
    }

    @Test
    fun `INV-AC-29878 a raised code with no closing rule and a raised code whose version row is missing stay open`() {
        version("rule", 1, "ACKNOWLEDGED", acknowledged = true)
        raisedCode("rule", 1, "SUB-099")
        raisedCode("missing", 1, "SUB-012")
        open("SUB-099") shouldBe setOf("rule")
        open("SUB-012") shouldBe setOf("missing")
    }

    @Test
    fun `INV-AC-29878 SUB-017 is open exactly while it has no resolution row`() {
        hold("unresolved", resolved = false)
        hold("resolved", resolved = true)
        open("SUB-017") shouldBe setOf("unresolved")
    }

    @Test
    fun `INV-AC-29878 a REJECTED version is open while REJECTED and no later version holds an acknowledgement`() {
        version("open", 1, "REJECTED")
        failure("open", 1, "REJECTED", "SUB-020")
        version("later", 1, "REJECTED")
        version("later", 2, "ACKNOWLEDGED", acknowledged = true)
        failure("later", 1, "REJECTED", "SUB-020")
        version("earlier", 1, "ACKNOWLEDGED", acknowledged = true)
        version("earlier", 2, "REJECTED")
        failure("earlier", 2, "REJECTED", "SUB-020")
        version("otherdoc", 1, "REJECTED")
        version("otherdoc-ack", 1, "ACKNOWLEDGED", acknowledged = true)
        failure("otherdoc", 1, "REJECTED", "SUB-020")
        version("left", 1, "SUPERSEDED")
        failure("left", 1, "REJECTED", "SUB-020")
        open("SUB-020") shouldBe setOf("open", "earlier", "otherdoc")
    }

    @Test
    fun `INV-AC-29878 a DEAD_LETTERED version is open with the code and instant of its latest dead letter`() {
        val first = Instant.parse("2026-11-10T10:00:00Z")
        val last = Instant.parse("2026-11-12T10:00:00Z")
        version("open", 1, "DEAD_LETTERED")
        failure("open", 1, "DEAD_LETTERED", "SUB-030", first)
        failure("open", 1, "DEAD_LETTERED", "SUB-031", last)
        failure("open", 1, "REJECTED", "SUB-032", Instant.parse("2026-11-14T10:00:00Z"))
        version("replayed", 1, "QUEUED")
        failure("replayed", 1, "DEAD_LETTERED", "SUB-031", last)
        version("later", 1, "DEAD_LETTERED")
        version("later", 2, "ACKNOWLEDGED", acknowledged = true)
        failure("later", 1, "DEAD_LETTERED", "SUB-031", last)
        version("earlier", 1, "ACKNOWLEDGED", acknowledged = true)
        version("earlier", 2, "DEAD_LETTERED")
        failure("earlier", 2, "DEAD_LETTERED", "SUB-031", last)
        version("otherdoc", 1, "DEAD_LETTERED")
        version("otherdoc-ack", 1, "ACKNOWLEDGED", acknowledged = true)
        failure("otherdoc", 1, "DEAD_LETTERED", "SUB-031", last)
        open("SUB-031") shouldBe setOf("open", "earlier", "otherdoc")
        open("SUB-030") shouldBe emptySet()
        open("SUB-032") shouldBe emptySet()
        read(periodRef = "P-open").single().oldestRaisedAt shouldBe last
    }

    @Test
    fun `INV-AC-29878 a provisional entry is open exactly while its reason code is stored`() {
        provisional("with", "SUB-040")
        provisional("without", null)
        open("SUB-040") shouldBe setOf("with")
        read().map { it.periodRef } shouldContainExactly listOf("P-with")
    }

    @Test
    fun `INV-AC-29878 each open item is counted once and the group carries the oldest raise time`() {
        val older = Instant.parse("2026-11-10T10:00:00Z")
        listOf("a" to older, "b" to raised).forEach { (name, instant) ->
            version(name, 1, "BLOCKED")
            sql(
                tenant,
                "insert into submission.raised_code (tenant_id, doc_uuid, version, entity_ref, period_ref, code, " +
                    "raised_at) values (?, ?, 1, 'E1', 'P', 'SUB-013', ?::timestamptz)",
                tenant,
                doc(name),
                at(instant),
            )
        }
        val group = read().single()
        group.openCount shouldBe 2
        group.oldestRaisedAt shouldBe older
        group.ageBuckets.sumOf { it.count } shouldBe 2
    }

    @Test
    fun `INV-AC-29878 the bands hold ages 0 7 8 30 and 31 and a Singapore date differs from a UTC date`() {
        val sgToday = Instant.parse("2026-12-01T02:00:00Z") // 10:00 in Singapore
        listOf(0L to "d0", 7L to "d7", 8L to "d8", 30L to "d30", 31L to "d31").forEach { (age, name) ->
            raisedCode(name, 1, "SUB-099", sgToday.minusSeconds(age * 86_400))
        }
        // Same UTC date 2026-11-23: 15:00Z is 23:00 in Singapore on 11-23 (age 8), 16:00Z is 00:00 on 11-24 (age 7).
        raisedCode("sg8", 1, "SUB-098", Instant.parse("2026-11-23T15:00:00Z"))
        raisedCode("sg7", 1, "SUB-098", Instant.parse("2026-11-23T16:00:00Z"))

        fun counts(period: String) = read(periodRef = period).single().ageBuckets.map { it.label to it.count }
        counts("P-d0") shouldBe listOf("0-7d" to 1, "8-30d" to 0, "31d+" to 0)
        counts("P-d7") shouldBe listOf("0-7d" to 1, "8-30d" to 0, "31d+" to 0)
        counts("P-d8") shouldBe listOf("0-7d" to 0, "8-30d" to 1, "31d+" to 0)
        counts("P-d30") shouldBe listOf("0-7d" to 0, "8-30d" to 1, "31d+" to 0)
        counts("P-d31") shouldBe listOf("0-7d" to 0, "8-30d" to 0, "31d+" to 1)
        counts("P-sg8") shouldBe listOf("0-7d" to 0, "8-30d" to 1, "31d+" to 0)
        counts("P-sg7") shouldBe listOf("0-7d" to 1, "8-30d" to 0, "31d+" to 0)
    }

    @Test
    fun `INV-AC-29878 a raise time after the read counts as age 0`() {
        raisedCode("future", 1, "SUB-099", now.plusSeconds(3 * 86_400))
        read().single().ageBuckets.map { it.count } shouldBe listOf(1, 0, 0)
    }

    @Test
    fun `INV-AC-29878 a null stored period is read from the register entry, else the provisional entry`() {
        version("reg", 1, "REJECTED")
        failure("reg", 1, "REJECTED", "SUB-020", period = null)
        registerEntry("reg", "P-reg-entry")
        version("prov", 1, "REJECTED")
        failure("prov", 1, "REJECTED", "SUB-020", period = null)
        provisional("prov", null, period = "P-prov-entry")
        hold("hold", resolved = false, period = null)
        registerEntry("hold", "P-hold-entry")
        read().map { it.code to it.periodRef } shouldContainExactly
            listOf("SUB-017" to "P-hold-entry", "SUB-020" to "P-prov-entry", "SUB-020" to "P-reg-entry")
    }

    @Test
    fun `INV-AC-29878 an open item whose fact is missing makes the read fail and is never left out`() {
        version("ok", 1, "BLOCKED")
        raisedCode("ok", 1, "SUB-013")
        version("nofailure", 1, "REJECTED")
        assertThrows<IllegalStateException> { read() }
    }

    @Test
    fun `INV-AC-29878 an open item with no period by any route makes the read fail`() {
        hold("noperiod", resolved = false, period = null)
        assertThrows<IllegalStateException> { read() }
    }

    @Test
    fun `INV-AC-29878 a closed item with a missing fact does not fail the read`() {
        version("done", 1, "REJECTED")
        version("done", 2, "ACKNOWLEDGED", acknowledged = true)
        read() shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29878 no other tenant row is read`() {
        raisedCode("mine", 1, "SUB-099")
        version("theirs", 1, "BLOCKED", t = other)
        raisedCode("theirs", 1, "SUB-099", t = other)
        read().map { it.periodRef } shouldContainExactly listOf("P-mine")
        read(t = other).map { it.periodRef } shouldContainExactly listOf("P-theirs")
    }

    @Test
    fun `INV-AC-29878 the tenant clause alone keeps the tenants apart for a role that bypasses row level security`() {
        raisedCode("mine", 1, "SUB-099")
        raisedCode("theirs", 1, "SUB-099", t = other)
        SubmissionDb.superuser().use { bypassing ->
            val direct =
                object : TransactionRunner {
                    override fun <T> inTransaction(block: () -> T): T = block()
                }
            val unguarded =
                JooqExceptionAgeing(
                    DSL.using(bypassing, SQLDialect.POSTGRES),
                    direct,
                    Clock.fixed(now, ZoneOffset.UTC),
                    bands,
                )
            val criteria = ExceptionAgeingCriteria(null, null, null, 500)
            unguarded.page(TenantId(tenant), criteria).groups.map { it.periodRef } shouldContainExactly
                listOf("P-mine")
        }
    }

    @Test
    fun `INV-AC-29878 the filters and the keyset cursor page the groups in byte order`() {
        listOf("a", "b", "c").forEach { raisedCode(it, 1, "SUB-099") }
        val first = source.page(TenantId(tenant), ExceptionAgeingCriteria(null, null, null, 2))
        first.groups.map { it.periodRef } shouldContainExactly listOf("P-a", "P-b")
        val second = source.page(TenantId(tenant), ExceptionAgeingCriteria(null, null, first.nextCursor, 2))
        second.groups.map { it.periodRef } shouldContainExactly listOf("P-c")
        second.nextCursor shouldBe null
        read(entityRef = "E2") shouldBe emptyList()
        read(periodRef = "P-b").map { it.periodRef } shouldContainExactly listOf("P-b")
        assertThrows<UnreadableCursor> {
            source.page(TenantId(tenant), ExceptionAgeingCriteria("E1", null, first.nextCursor, 2))
        }
        assertThrows<UnreadableCursor> {
            source.page(TenantId(tenant), ExceptionAgeingCriteria(null, null, "not-a-cursor", 2))
        }
    }

    @Test
    fun `INV-AC-29878 the bands are refused when the second end is not above the first`() {
        assertThrows<IllegalArgumentException> { ExceptionAgeingBands(7, 7) }
        assertThrows<IllegalArgumentException> { ExceptionAgeingBands(0, 30) }
        ExceptionAgeingBands(7, 30).labels shouldBe listOf("0-7d", "8-30d", "31d+")
    }
}
