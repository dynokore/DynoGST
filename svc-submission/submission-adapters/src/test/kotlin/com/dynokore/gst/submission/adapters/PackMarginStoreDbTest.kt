package com.dynokore.gst.submission.adapters

import com.dynokore.gst.submission.adapters.persistence.JooqPackMarginStore
import com.dynokore.gst.submission.application.pack.MarginUnit
import com.dynokore.gst.submission.application.pack.PackMargin
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/**
 * The pack margin store against the test database as `submission_runtime` (INV-AC-20786). The pack rows are platform
 * rows (tenancy class REFERENCE): every write runs under the platform binding, every read under a customer tenant.
 * Each test instance names its packs with its own prefix, because the platform rows of one test stay in the database.
 */
class PackMarginStoreDbTest {
    private val connection =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).also { it.autoCommit = false }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val bound = ThreadLocal<UUID>()

    private val runner =
        object : TransactionRunner {
            override fun <T> inTransaction(block: () -> T): T {
                SignedBindings.bind(connection, checkNotNull(bound.get()))
                return block().also { connection.commit() }
            }
        }

    private val store = JooqPackMarginStore(dsl, runner)
    private val days5 = PackMargin.of(5, "DAYS")
    private val days3 = PackMargin.of(3, "DAYS")
    private val platform = TenantId.PLATFORM.value
    private val run = UUID.randomUUID().toString().take(8)

    private fun pack(name: String) = "$run-$name"

    @AfterEach
    fun close() = connection.close()

    private fun <T> asTenant(
        tenant: UUID,
        block: () -> T,
    ): T {
        bound.set(tenant)
        try {
            return block()
        } finally {
            bound.remove()
        }
    }

    private fun stage(
        tenant: UUID,
        id: String,
        version: String,
        margin: PackMargin?,
    ) = asTenant(tenant) { store.stageCalendar(TenantId(tenant), pack(id), version, margin) }

    private fun activate(
        tenant: UUID,
        id: String,
        version: String,
        date: String,
    ) = asTenant(tenant) { store.recordActivation(TenantId(tenant), pack(id), version, LocalDate.parse(date)) }

    private fun activations(
        tenant: UUID,
        date: String,
    ) = asTenant(tenant) {
        store.calendarActivations(TenantId(tenant), LocalDate.parse(date)).filter { it.packIdentifier.startsWith(run) }
    }

    @Test
    fun `INV-AC-20786 a staged version and its activation are joined with the margin`() {
        val reader = UUID.randomUUID()
        stage(platform, "P-CAL", "1", days5) shouldBe true
        activate(platform, "P-CAL", "1", "2026-01-01") shouldBe true
        val rows = activations(reader, "2026-06-30")
        rows.map { Triple(it.packIdentifier, it.version, it.effectiveFrom) } shouldBe
            listOf(Triple(pack("P-CAL"), "1", LocalDate.of(2026, 1, 1)))
        rows.single().margin shouldBe days5
        activations(reader, "2025-12-31") shouldBe emptyList()
    }

    @Test
    fun `INV-AC-20786 an activation without a staged version is not returned and a version without margin has none`() {
        val reader = UUID.randomUUID()
        activate(platform, "P-CAL", "9", "2026-01-01")
        activations(reader, "2026-06-30") shouldBe emptyList()
        stage(platform, "P-CAL", "3", null)
        activate(platform, "P-CAL", "3", "2027-01-01")
        activations(reader, "2027-01-01").single().margin shouldBe null
    }

    @Test
    fun `INV-AC-20786 the join matches the identifier as well as the version`() {
        val reader = UUID.randomUUID()
        stage(platform, "P-A", "1", days5)
        stage(platform, "P-B", "1", days3)
        activate(platform, "P-A", "1", "2026-01-01")
        activate(platform, "P-B", "1", "2026-02-01")
        activations(reader, "2026-12-31").associate { it.packIdentifier to it.margin } shouldBe
            mapOf(pack("P-A") to days5, pack("P-B") to days3)
    }

    @Test
    fun `INV-AC-20786 a second write of the same identifier and version changes nothing`() {
        val reader = UUID.randomUUID()
        stage(platform, "P-CAL", "1", days5) shouldBe true
        stage(platform, "P-CAL", "1", days3) shouldBe false
        stage(platform, "P-CAL", "1", null) shouldBe false
        activate(platform, "P-CAL", "1", "2026-01-01") shouldBe true
        activate(platform, "P-CAL", "1", "2026-09-01") shouldBe false
        val row = activations(reader, "2026-12-31").single()
        row.margin shouldBe days5
        row.effectiveFrom shouldBe LocalDate.of(2026, 1, 1)
    }

    @Test
    fun `INV-AC-20786 hours margins are stored and read back`() {
        stage(platform, "P-CAL", "1", PackMargin.of(36, "HOURS"))
        activate(platform, "P-CAL", "1", "2026-01-01")
        activations(UUID.randomUUID(), "2026-01-01").single().margin?.unit shouldBe MarginUnit.HOURS
    }

    // replaces "rows of another tenant are never read nor changed": a pack row can no longer belong to a customer
    // tenant (INV-AC-30677 covers the refusals); every customer tenant reads the same platform pack
    @Test
    fun `INV-AC-20786 every customer tenant reads the platform pack and a read names the platform tenant`() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        stage(platform, "P-CAL", "1", days5)
        activate(platform, "P-CAL", "1", "2026-01-01")
        activations(a, "2026-12-31").single().margin shouldBe days5
        activations(b, "2026-12-31").single().margin shouldBe days5
        asTenant(b) {
            SignedBindings.bind(connection, b)
            dsl.fetchCount(
                DSL.table(DSL.name("submission", "calendar_pack_version")),
                DSL.condition("pack_identifier like ?", "$run%"),
            ) shouldBe
                1
            dsl.fetchCount(
                DSL.table(DSL.name("submission", "calendar_pack_activation")),
                DSL.condition("pack_identifier like ?", "$run%"),
            ) shouldBe
                1
            connection.commit()
        }
    }

    @Test
    fun `INV-AC-20786 a statement without a bound tenant returns no row and cannot insert`() {
        stage(platform, "P-CAL", "1", days5)
        activate(platform, "P-CAL", "1", "2026-01-01")
        for (table in listOf("calendar_pack_version", "calendar_pack_activation")) {
            dsl.fetchCount(DSL.table(DSL.name("submission", table))) shouldBe 0
            connection.rollback()
        }
        failsWith(
            "insert into submission.calendar_pack_version (tenant_id, pack_identifier, pack_version) " +
                "values ('$platform', 'X', '1')",
        )
    }

    @Test
    fun `INV-AC-20786 the runtime role cannot update or delete either table`() {
        val reader = UUID.randomUUID()
        stage(platform, "P-CAL", "1", days5)
        activate(platform, "P-CAL", "1", "2026-01-01")
        for (
        sql in
        listOf(
            "update submission.calendar_pack_version set margin_value = 1",
            "delete from submission.calendar_pack_version",
            "update submission.calendar_pack_activation set effective_from = date '2030-01-01'",
            "delete from submission.calendar_pack_activation",
        )
        ) {
            failsWith(sql, platform)
        }
        activations(reader, "2026-12-31").single().margin shouldBe days5
    }

    @Test
    fun `INV-AC-20786 the database refuses a margin out of range or with one column only`() {
        // a superuser insert, so that the margin checks are the refusing rule (the runtime login holds no insert)
        SubmissionDb.superuser().use { su ->
            for ((value, unit) in listOf(
                "8785" to "'DAYS'",
                "-1" to "'DAYS'",
                "5" to "'WEEKS'",
                "5" to "null",
                "null" to "'DAYS'",
            )) {
                val refused =
                    runCatching {
                        su.createStatement().use {
                            it.executeUpdate(
                                "insert into submission.calendar_pack_version " +
                                    "values ('$platform', '$run', '1', $value, $unit)",
                            )
                        }
                    }.exceptionOrNull() as? java.sql.SQLException
                refused?.sqlState shouldBe "23514"
            }
        }
    }

    /** The statement is refused by the database (permission, row level security or a check), never merely a no-op. */
    private fun failsWith(
        sql: String,
        tenant: UUID? = null,
    ) {
        if (tenant != null) SignedBindings.bind(connection, tenant)
        val refused = runCatching { connection.createStatement().use { it.executeUpdate(sql) } }.isFailure
        connection.rollback()
        refused shouldBe true
    }
}
