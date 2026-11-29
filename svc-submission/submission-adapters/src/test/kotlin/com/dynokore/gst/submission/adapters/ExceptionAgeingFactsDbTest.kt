package com.dynokore.gst.submission.adapters

import com.dynokore.gst.submission.adapters.persistence.JooqPriorSolutionHoldStore
import com.dynokore.gst.submission.adapters.persistence.JooqSubmissionStore
import com.dynokore.gst.submission.adapters.persistence.RecordingFailureSignals
import com.dynokore.gst.submission.application.migration.RaisePriorSolutionHold
import com.dynokore.gst.submission.application.queue.NewReadySubmission
import com.dynokore.gst.submission.application.queue.SubmissionFailure
import com.dynokore.gst.submission.domain.listing.SubmissionKind
import com.dynokore.gst.submission.domain.migration.HoldReason
import com.dynokore.gst.submission.domain.migration.PriorSolutionDecision
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import gst.build.konsist.MigrationLint
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import java.io.File
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The stored facts of the exception ageing report over PostgreSQL as `submission_runtime` (INV-AC-29876): the failure
 * row of a REJECTED or DEAD_LETTERED version and the period of a SUB-017 hold.
 */
class ExceptionAgeingFactsDbTest {
    private val created = mutableListOf<UUID>()
    private val connections = mutableListOf<Connection>()
    private val raisedAt = Instant.parse("2026-11-29T15:59:59.123456Z")
    private val clock = Clock.fixed(raisedAt, ZoneOffset.UTC)

    @AfterEach
    fun cleanUp() {
        connections.forEach { it.close() }
        SubmissionDb.superuser().use { c ->
            c.createStatement().use { st ->
                created.forEach { t ->
                    TABLES.forEach { st.execute("delete from submission.$it where tenant_id = '$t'") }
                }
            }
        }
    }

    private fun session() = Session(UUID.randomUUID().also { created += it })

    private inner class Session(
        val tenant: UUID,
    ) {
        val id = TenantId(tenant)
        val connection: Connection =
            SubmissionDb
                .connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD)
                .also {
                    it.autoCommit = false
                    connections += it
                }
        val dsl = DSL.using(connection, SQLDialect.POSTGRES)
        val store = JooqSubmissionStore(dsl)
        val holds = RaisePriorSolutionHold(JooqPriorSolutionHoldStore(dsl), clock)

        // for each signal the delegate receives: the signal and the failure rows visible at that moment
        val published = mutableListOf<Pair<SubmissionFailure, Int>>()
        private val tenants =
            object : TenantContext {
                override fun current(): TenantId = id

                override fun currentActor(): String? = null

                override fun <T> bind(
                    tenant: TenantId,
                    actor: String,
                    block: () -> T,
                ): T = block()
            }
        val signals =
            RecordingFailureSignals(dsl, tenants, clock) { published += it to dsl.fetchCount(DSL.table(FAILURES)) }

        fun <T> tx(block: () -> T): T =
            try {
                SignedBindings.bind(connection, tenant)
                block().also { connection.commit() }
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            }

        fun sql(
            statement: String,
            vararg values: Any,
        ) = tx { dsl.execute(statement, *values) }

        fun version(
            doc: String,
            entity: String = "E1",
            version: Int = 1,
        ) = tx {
            store.insertReady(
                id,
                NewReadySubmission(doc, version, entity, null, byteArrayOf(1), "sha-$doc", SubmissionKind.TYPE_1A),
            )
        }

        fun registerEntry(
            doc: String,
            period: String,
        ) = sql(
            "insert into submission.obligation_register_entry (tenant_id, doc_uuid, entity_ref, period_ref, " +
                "due_date, in_scope, kind) values (?, ?, 'E9', ?, date '2026-11-30', true, 'INVOICE')",
            tenant,
            doc,
            period,
        )

        fun provisionalEntry(
            doc: String,
            period: String,
        ) = sql(
            "insert into submission.provisional_register_entry (tenant_id, doc_uuid, entity_ref, period_ref, " +
                "direction, document_date, transaction_date, docsequence, held_at) " +
                "values (?, ?, 'E9', ?, 'SALE', date '2026-11-01', date '2026-11-01', 1, now())",
            tenant,
            doc,
            period,
        )

        /** The state write and the signal in one transaction, as both writers of a failed version do. */
        fun fail(
            doc: String,
            state: LifecycleState,
            code: String,
            version: Int = 1,
        ) = tx {
            store.setState(id, doc, version, state)
            signals.stage(failure(doc, state, code, version))
        }

        fun rows(): List<Map<String, Any?>> =
            tx {
                dsl
                    .fetch(
                        "select seq, tenant_id, doc_uuid, version, state, code, entity_ref, period_ref, raised_at " +
                            "from $FAILURES order by seq",
                    ).map { r -> r.intoMap() }
            }

        /** The facts of each row without the generated key. */
        fun facts() =
            rows().map { row ->
                (row - "seq") + ("raised_at" to (row.getValue("raised_at") as OffsetDateTime).toInstant())
            }

        /** The facts expected of version 1 of a document of entity E1. */
        fun expected(
            doc: String,
            state: LifecycleState,
            code: String,
            period: String?,
        ): Map<String, Any?> =
            mapOf(
                "tenant_id" to tenant,
                "doc_uuid" to doc,
                "version" to 1,
                "state" to state.name,
                "code" to code,
                "entity_ref" to "E1",
                "period_ref" to period,
                "raised_at" to raisedAt,
            )

        fun holdPeriods(): List<Pair<String, String?>> =
            tx {
                dsl
                    .fetch("select doc_uuid, period_ref from submission.prior_solution_hold order by doc_uuid")
                    .map { it.get(0, String::class.java) to it.get(1, String::class.java) }
            }

        fun raiseHold(
            doc: String,
            entity: String = "E1",
        ) = holds.execute(
            id,
            doc,
            1,
            entity,
            PriorSolutionDecision.HoldForCorrection("SUB-017", HoldReason.CORRECTION_OF_PRE_CUTOVER_DOCUMENT),
        )
    }

    private fun failure(
        doc: String,
        state: LifecycleState,
        code: String,
        version: Int = 1,
    ) = SubmissionFailure.of(doc, version, state, code, null)

    private fun doc() = UUID.randomUUID().toString()

    private fun sqlState(e: Throwable) =
        generateSequence(e) { it.cause }.filterIsInstance<PSQLException>().first().sqlState

    @Test
    fun `INV-AC-29876 each failed state stores one row with the facts of the version and the signal`() {
        listOf(LifecycleState.REJECTED, LifecycleState.DEAD_LETTERED).forEach { state ->
            val s = session()
            val d = doc()
            s.version(d, entity = "E-7", version = 2)

            s.fail(d, state, "X-998", version = 2)

            s.facts() shouldBe
                listOf(s.expected(d, state, "X-998", null) + mapOf("entity_ref" to "E-7", "version" to 2))
            // the delegate gets the unchanged signal once, after the row is appended
            s.published shouldBe listOf(failure(d, state, "X-998", 2) to 1)
        }
    }

    @Test
    fun `INV-AC-29876 the stored code is the failure class and not the catalogue code of the signal`() {
        val s = session()
        val d = doc()
        s.version(d)

        s.tx {
            s.store.setState(s.id, d, 1, LifecycleState.REJECTED)
            s.signals.stage(SubmissionFailure(d, 1, "CLASS-1", "MANUAL", "OTHER-2", "Platform", "MANUAL"))
        }

        s.facts().map { it["code"] } shouldBe listOf("CLASS-1")
    }

    @Test
    fun `INV-AC-29876 the period is that of the register entry, before a provisional entry`() {
        val s = session()
        val registered = doc()
        val both = doc()
        listOf(registered, both).forEach { s.version(it) }
        s.registerEntry(registered, "2026-Q3")
        s.registerEntry(both, "2026-Q4")
        s.provisionalEntry(both, "2026-Q2")

        s.fail(registered, LifecycleState.REJECTED, "A")
        s.fail(both, LifecycleState.DEAD_LETTERED, "B")

        s.facts().map { it["period_ref"] } shouldBe listOf("2026-Q3", "2026-Q4")
    }

    @Test
    fun `INV-AC-29876 the period of a document with only a provisional entry is that of the entry`() {
        val s = session()
        val d = doc()
        s.version(d)
        s.provisionalEntry(d, "2026-Q2")

        s.fail(d, LifecycleState.REJECTED, "A")

        s.facts() shouldBe listOf(s.expected(d, LifecycleState.REJECTED, "A", "2026-Q2"))
    }

    @Test
    fun `INV-AC-29876 the period is null when only other documents and other tenants have an entry`() {
        val s = session()
        val other = session()
        val d = doc()
        val neighbour = doc()
        s.version(d)
        s.registerEntry(neighbour, "2026-Q3")
        s.provisionalEntry(doc(), "2026-Q2")
        other.provisionalEntry(d, "2026-Q1")

        s.fail(d, LifecycleState.REJECTED, "A")

        s.facts() shouldBe listOf(s.expected(d, LifecycleState.REJECTED, "A", null))
    }

    @Test
    fun `INV-AC-29876 a rolled back outcome leaves no row and no state change`() {
        val s = session()
        val d = doc()
        s.version(d)

        shouldThrow<IllegalStateException> {
            s.tx {
                s.store.setState(s.id, d, 1, LifecycleState.REJECTED)
                s.signals.stage(failure(d, LifecycleState.REJECTED, "A"))
                s.dsl.fetchCount(DSL.table(FAILURES)) shouldBe 1
                error("outcome refused")
            }
        }

        s.rows().shouldBeEmpty()
        s.tx { s.store.lockForUpdate(s.id, d, 1)?.state } shouldBe LifecycleState.READY
    }

    @Test
    fun `INV-AC-29876 a second dead letter after a replay adds a second row and changes none`() {
        val s = session()
        val d = doc()
        s.version(d)
        s.fail(d, LifecycleState.DEAD_LETTERED, "FIRST")
        val first = s.rows().single()
        s.tx { s.store.setState(s.id, d, 1, LifecycleState.QUEUED) }
        s.registerEntry(d, "2026-Q4")

        s.fail(d, LifecycleState.DEAD_LETTERED, "SECOND")

        val rows = s.rows()
        rows.size shouldBe 2
        rows[0] shouldBe first
        s.facts()[1] shouldBe s.expected(d, LifecycleState.DEAD_LETTERED, "SECOND", "2026-Q4")
    }

    @Test
    fun `INV-AC-29876 any other state, a missing version and another tenant's version throw and write nothing`() {
        val s = session()
        val other = session()
        val d = doc()
        val foreign = doc()
        s.version(d)
        other.version(foreign)
        other.tx { other.store.setState(other.id, foreign, 1, LifecycleState.REJECTED) }
        val claimed = failure(d, LifecycleState.REJECTED, "A")

        (LifecycleState.entries - LifecycleState.REJECTED - LifecycleState.DEAD_LETTERED).forEach { state ->
            shouldThrow<IllegalStateException> {
                s.tx {
                    s.store.setState(s.id, d, 1, state)
                    s.signals.stage(claimed)
                }
            }
        }
        listOf(
            failure(doc(), LifecycleState.REJECTED, "A"),
            failure(d, LifecycleState.REJECTED, "A", version = 2),
            failure(foreign, LifecycleState.REJECTED, "A"),
        ).forEach { missing -> shouldThrow<IllegalStateException> { s.tx { s.signals.stage(missing) } } }

        s.rows().shouldBeEmpty()
        other.rows().shouldBeEmpty()
        s.published.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-29876 a SUB-017 hold stores the period of the register entry, the provisional entry or null`() {
        val s = session()
        val other = session()
        val registered = doc()
        val provisional = doc()
        val neither = doc()
        s.registerEntry(registered, "2026-Q3")
        s.provisionalEntry(registered, "2026-Q2")
        s.provisionalEntry(provisional, "2026-Q2")
        other.provisionalEntry(neither, "2026-Q1")

        s.tx { listOf(registered, provisional, neither).forEach { s.raiseHold(it) } }

        s.holdPeriods().toMap() shouldBe mapOf(registered to "2026-Q3", provisional to "2026-Q2", neither to null)
        // a hold is not a failed version
        s.rows().shouldBeEmpty()
    }

    @Test
    fun `INV-AC-29876 a repeat of a SUB-017 hold changes nothing and a rolled back one leaves no row`() {
        val s = session()
        val d = doc()
        val later = doc()
        val first = s.tx { s.raiseHold(d) }
        s.tx { s.raiseHold(later) }
        s.registerEntry(d, "2026-Q3")

        s.tx { s.raiseHold(d, entity = "E2") } shouldBe first
        shouldThrow<IllegalStateException> {
            s.tx {
                s.raiseHold(doc())
                error("arrival refused")
            }
        }

        s.holdPeriods().toMap() shouldBe mapOf(d to null, later to null)
    }

    @Test
    fun `INV-AC-29876 the runtime role can only select and insert failure rows`() {
        val s = session()
        val d = doc()
        s.version(d)
        s.fail(d, LifecycleState.REJECTED, "A")
        val before = s.rows()

        listOf(
            "update $FAILURES set code = 'B'",
            "update $FAILURES set period_ref = 'B'",
            "delete from $FAILURES",
            "truncate $FAILURES",
        ).forEach { statement -> sqlState(assertThrows<Exception> { s.sql(statement) }) shouldBe "42501" }

        s.rows() shouldBe before
        query(
            "select p from unnest(array['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) p " +
                "where has_table_privilege('submission_runtime', '$FAILURES', p) order by p",
        ) shouldBe listOf("INSERT", "SELECT")
        // no column grant widens the table grants
        query(
            "select distinct privilege_type from information_schema.column_privileges where table_schema = " +
                "'submission' and table_name = 'version_failure' and grantee in ('submission_runtime', 'PUBLIC') " +
                "order by 1",
        ) shouldBe listOf("INSERT", "SELECT")
    }

    @Test
    fun `INV-AC-29876 another tenant reads no failure row and cannot insert one for the tenant`() {
        val s = session()
        val other = session()
        val d = doc()
        s.version(d)
        s.fail(d, LifecycleState.REJECTED, "A")

        other.rows().shouldBeEmpty()
        s.rows().size shouldBe 1
        val forged =
            assertThrows<Exception> {
                other.sql(
                    "insert into $FAILURES (tenant_id, doc_uuid, version, state, code, entity_ref, raised_at) " +
                        "values (?, ?, 1, 'REJECTED', 'A', 'E1', now())",
                    s.tenant,
                    d,
                )
            }
        sqlState(forged) shouldBe "42501"
    }

    @Test
    fun `INV-AC-29876 the table refuses another state and every column but the period is required`() {
        val s = session()

        val bad =
            assertThrows<Exception> {
                s.sql(
                    "insert into $FAILURES (tenant_id, doc_uuid, version, state, code, entity_ref, raised_at) " +
                        "values (?, 'D', 1, 'CANCELLED', 'A', 'E1', now())",
                    s.tenant,
                )
            }

        sqlState(bad) shouldBe "23514"
        query(
            "select column_name from information_schema.columns where table_schema = 'submission' " +
                "and table_name = 'version_failure' and is_nullable = 'YES'",
        ) shouldBe listOf("period_ref")
        query(
            "select a.attname from pg_attribute a where a.attrelid in ('$FAILURES'::regclass, " +
                "'submission.prior_solution_hold'::regclass) and a.attnum > 0 and not a.attisdropped " +
                "and col_description(a.attrelid, a.attnum) is distinct from 'class: operational'",
        ).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-29876 the migration passes the lint and starts with the lock timeout`() {
        val name = "V202611301000__exception_ageing_facts.sql"
        val sql = File("src/main/resources/db/migration/$name").readText()
        MigrationLint.lint(name, listOf(1 to sql)) shouldBe emptyList()
        sql.startsWith("SET lock_timeout = '5s';") shouldBe true
    }

    private fun query(sql: String): List<String> =
        SubmissionDb.superuser().use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                }
            }
        }

    private companion object {
        const val FAILURES = "submission.version_failure"

        val TABLES =
            listOf(
                "version_failure",
                "prior_solution_hold",
                "provisional_register_entry",
                "obligation_register_entry",
                "submission",
            )
    }
}
