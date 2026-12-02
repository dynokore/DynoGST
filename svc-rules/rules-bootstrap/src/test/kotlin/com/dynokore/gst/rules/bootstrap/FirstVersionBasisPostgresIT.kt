package com.dynokore.gst.rules.bootstrap

import com.dynokore.gst.rules.adapters.persistence.PersistedRegulatoryPackStore
import com.dynokore.gst.rules.application.ApproveRegulatoryPack
import com.dynokore.gst.rules.application.ApproveRegulatoryPackResult
import com.dynokore.platform.tenancyjooq.TenancyProbe
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val ACTOR = "svc:rules-svc/op:test"
private const val ARM_SQL = "select rules.arm_platform_pack(?, ?, array[?::uuid], array[true], array[current_date])"

/**
 * INV-T-31383 (INV-REQ-489 behaviour 5, owner ruling r1201b): the first-version basis for approval and the arming
 * guard, over real PostgreSQL built from every migration, the service on its runtime login. Each case uses its own
 * pack type, so the registry state of one case never reaches another.
 */
@Suppress("LongMethod", "LongParameterList")
@SpringBootTest(classes = [RulesApplication::class])
class FirstVersionBasisPostgresIT(
    @Autowired private val tx: TransactionRunner,
    @Autowired private val platform: PlatformTenantBinding,
    @Autowired private val db: DSLContext,
) {
    private val pg = PostgresRules.pg
    private val runtime = TenancyProbe.connect(pg.jdbcUrl, "rules_runtime", "rules_runtime_pw")
    private val store get() = PersistedRegulatoryPackStore(db, platform, tx, Clock.systemUTC())
    private val today: LocalDate = LocalDate.now(ZoneOffset.UTC)
    private val tenant = TenantId(UUID.randomUUID())

    private fun type() = "T" + UUID.randomUUID().toString().take(8)

    private fun v() = "v" + UUID.randomUUID().toString().take(8)

    private fun seed(
        type: String,
        version: String,
        status: String,
        from: LocalDate,
        to: LocalDate? = null,
        tenantRow: Boolean = false,
    ) {
        if (tenantRow) {
            runtime.inTenant(tenant) {
                fetchValue(
                    "insert into rules.pack_registry (id, tenant_id, pack_id, pack_type, pack_version, layer, " +
                        "status, effective_from, min_engine_version, registered_by) " +
                        "values (?::uuid, ?::uuid, 'p', ?, ?, 'TENANT_MAPPING', ?, " +
                        "?::date, '1.0.0', 'tenancy-probe') " +
                        "returning 1",
                    UUID.randomUUID().toString(),
                    tenant.toString(),
                    type,
                    version,
                    status,
                    from.toString(),
                )
            }
            return
        }
        val registered = if (status in setOf("APPROVED", "ABORTED")) "STAGED" else status
        runtime.inTenant(TenantId.PLATFORM) {
            fetchValue(
                "select rules.register_platform_pack(?::uuid, 'pack', ?, ?, ?, ?::date, ?::date, '1.0.0', null)",
                UUID.randomUUID().toString(),
                type,
                version,
                registered,
                from.toString(),
                to?.toString(),
            )
        }
        if (registered != status) setStatus(type, version, status)
    }

    private fun setStatus(
        type: String,
        version: String,
        status: String,
    ) = superuser(
        "update rules.pack_registry set status = ?, approved_by = 'u-seed', approved_at = now() " +
            "where pack_type = ? and pack_version = ?",
        status,
        type,
        version,
    )

    private fun superuser(
        sql: String,
        vararg binds: String?,
    ): String? = DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c -> execute(c, sql, binds) }

    private fun execute(
        c: Connection,
        sql: String,
        binds: Array<out String?>,
    ): String? =
        c.prepareStatement(sql).use { ps ->
            binds.forEachIndexed { i, b -> ps.setString(i + 1, b) }
            if (!ps.execute()) return null
            ps.resultSet.use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    private fun run(
        type: String,
        version: String,
        firstVersion: Boolean?,
        changed: Int = 0,
        state: String = "COMPLETE",
    ) {
        val flag = if (firstVersion == null) "" else ", first_version"
        val flagValue = if (firstVersion == null) "" else ", $firstVersion"
        superuser(
            "insert into rules.dry_run_delta (id, tenant_id, pack_type, pack_version, state, started_by, " +
                "completed_at, changed_count$flag) values (?::uuid, ?::uuid, ?, ?, ?, 'u-dry', clock_timestamp(), " +
                "$changed$flagValue)",
            UUID.randomUUID().toString(),
            tenant.toString(),
            type,
            version,
            state,
        )
    }

    private fun status(
        type: String,
        version: String,
    ) = superuser("select status from rules.pack_registry where pack_type = ? and pack_version = ?", type, version)

    private fun reviews(
        type: String,
        version: String,
    ) = superuser(
        "select count(*)::text from rules.pack_activation_review where pack_type = ? and pack_version = ?",
        type,
        version,
    )

    private fun approve(
        type: String,
        version: String,
    ) = ApproveRegulatoryPack(store) { true }.execute(type, version, "u-approver")

    private fun arm(
        type: String,
        version: String,
    ) = runtime.inTenant(TenantId.PLATFORM, ACTOR) {
        fetchValue(
            ARM_SQL,
            type,
            version,
            tenant.toString(),
        )
    }

    private fun sqlState(e: Throwable): String? {
        var t: Throwable? = e
        while (t != null) {
            if (t is SQLException && t.sqlState != null) return t.sqlState
            t = t.cause
        }
        return null
    }

    private fun staged(
        type: String,
        firstVersion: Boolean? = true,
    ): String {
        val version = v()
        seed(type, version, "STAGED", today.plusDays(30))
        run(type, version, firstVersion)
        return version
    }

    private fun approveWithInForce(
        status: String,
        from: LocalDate,
        to: LocalDate? = null,
    ): Pair<ApproveRegulatoryPackResult, String?> {
        val type = type()
        seed(type, v(), status, from, to)
        val version = staged(type)
        val result = approve(type, version)
        return result to status(type, version)
    }

    @Test
    fun `INV-AC-31382 approval of a first-version run succeeds while the type was never in force`() {
        val type = type()
        val version = staged(type)
        approve(type, version) shouldBe ApproveRegulatoryPackResult.Approved
        status(type, version) shouldBe "APPROVED"
        // a row of another type and a tenant mapping row of the type name do not count either
        seed(type(), v(), "ARMED", today.minusDays(5))
        seed(type, v(), "ARMED", today.minusDays(5), tenantRow = true)
        approve(type, staged(type)) shouldBe ApproveRegulatoryPackResult.Approved
    }

    @Test
    fun `INV-AC-31382 approval counts a first-version run only while no armed row is dated today or earlier`() {
        val future = approveWithInForce("ARMED", today.plusDays(1))
        future.first shouldBe ApproveRegulatoryPackResult.Approved
        future.second shouldBe "APPROVED"
        val dated = approveWithInForce("ARMED", today)
        dated.first shouldBe ApproveRegulatoryPackResult.NoDryRun
        dated.second shouldBe "STAGED"
        val earlier = approveWithInForce("ARMED", today.minusDays(10))
        earlier.first shouldBe ApproveRegulatoryPackResult.NoDryRun
        earlier.second shouldBe "STAGED"
        val lapsed = approveWithInForce("SUPERSEDED", today.minusDays(10), today.minusDays(2))
        lapsed.first shouldBe ApproveRegulatoryPackResult.NoDryRun
        lapsed.second shouldBe "STAGED"
        val supersededFuture = approveWithInForce("SUPERSEDED", today.plusDays(3))
        supersededFuture.first shouldBe ApproveRegulatoryPackResult.Approved
    }

    @Test
    fun `INV-AC-31382 a staged approved or aborted row of the type does not count as in force`() {
        val type = type()
        seed(type, v(), "STAGED", today.minusDays(3))
        seed(type, v(), "APPROVED", today.minusDays(3))
        seed(type, v(), "ABORTED", today.minusDays(3))
        val version = staged(type)
        approve(type, version) shouldBe ApproveRegulatoryPackResult.Approved
        val c = type()
        seed(c, v(), "ARMED", today.minusDays(3), tenantRow = true)
        val d = staged(c)
        approve(c, d) shouldBe ApproveRegulatoryPackResult.Approved
    }

    @Test
    fun `INV-AC-31382 a further completed run that is not first version keeps approval in every state`() {
        val type = type()
        seed(type, v(), "ARMED", today.minusDays(10))
        val version = staged(type)
        run(type, version, false)
        approve(type, version) shouldBe ApproveRegulatoryPackResult.Approved
        val unmarked = type()
        seed(unmarked, v(), "SUPERSEDED", today.minusDays(10), today.minusDays(2))
        val u = staged(unmarked, firstVersion = null)
        approve(unmarked, u) shouldBe ApproveRegulatoryPackResult.Approved
    }

    @Test
    fun `INV-AC-31382 the arming function refuses a first-version reviewed version while another version is armed`() {
        for ((offset, label) in listOf(1L to "later", 0L to "equal", -1L to "earlier")) {
            val type = type()
            val v1 = v()
            seed(type, v1, "ARMED", today.plusDays(10 + offset))
            val v2 = v()
            seed(type, v2, "STAGED", today.plusDays(10))
            run(type, v2, true)
            approveRow(type, v2)
            val e = shouldThrow<Exception> { arm(type, v2) }
            "$label ${sqlState(e)}" shouldBe "$label RB001"
            status(type, v2) shouldBe "APPROVED"
            reviews(type, v2) shouldBe "0"
        }
        val type = type()
        seed(type, v(), "ARMED", today.minusDays(5))
        val v2 = approvedFirst(type)
        sqlState(shouldThrow<Exception> { arm(type, v2) }) shouldBe "RB001"
        val sup = type()
        seed(sup, v(), "SUPERSEDED", today.minusDays(5), today.minusDays(1))
        val s2 = approvedFirst(sup)
        sqlState(shouldThrow<Exception> { arm(sup, s2) }) shouldBe "RB001"
        status(sup, s2) shouldBe "APPROVED"
        reviews(sup, s2) shouldBe "0"
    }

    private fun approveRow(
        type: String,
        version: String,
    ) = setStatus(type, version, "APPROVED")

    private fun approvedFirst(
        type: String,
        firstVersion: Boolean? = true,
    ): String {
        val version = v()
        seed(type, version, "STAGED", today.plusDays(30))
        run(type, version, firstVersion)
        approveRow(type, version)
        return version
    }

    @Test
    fun `INV-AC-31382 the arming guard excludes the version's own row and counts only another version`() {
        fun refused(
            type: String,
            version: String,
        ) = runtime.inTenant(TenantId.PLATFORM) {
            fetchValue("select rules.first_version_arm_refused(?, ?)", type, version)
        }
        for (own in listOf("ARMED", "SUPERSEDED")) {
            val type = type()
            val version = approvedFirst(type)
            setStatus(type, version, own)
            refused(type, version) shouldBe false
            val other = v()
            seed(type, other, "STAGED", today.plusDays(40))
            run(type, other, true)
            setStatus(type, other, "APPROVED")
            refused(type, other) shouldBe true
        }
    }

    @Test
    fun `INV-AC-31382 the arming function arms when no other version is armed or when a run is not first version`() {
        val type = type()
        val version = approvedFirst(type)
        arm(type, version)
        status(type, version) shouldBe "ARMED"
        reviews(type, version) shouldBe "1"
    }

    @Test
    fun `INV-AC-31382 a version with a run that is not first version arms beside an armed version`() {
        val type = type()
        seed(type, v(), "ARMED", today.minusDays(5))
        val version = approvedFirst(type)
        run(type, version, false)
        arm(type, version)
        status(type, version) shouldBe "ARMED"
    }

    @Test
    fun `INV-AC-31382 rows of another type and tenant mapping rows and open rows change neither answer`() {
        val type = type()
        seed(type(), v(), "ARMED", today.minusDays(5))
        seed(type, v(), "ARMED", today.minusDays(5), tenantRow = true)
        seed(type, v(), "STAGED", today.minusDays(5))
        seed(type, v(), "ABORTED", today.minusDays(5))
        val version = approvedFirst(type)
        arm(type, version)
        status(type, version) shouldBe "ARMED"
        val refusedType = type()
        val approvedOnly = approvedFirst(refusedType)
        seed(refusedType, v(), "APPROVED", today.minusDays(5))
        arm(refusedType, approvedOnly)
        status(refusedType, approvedOnly) shouldBe "ARMED"
    }

    @Test
    fun `INV-AC-31382 two transactions arming first-version versions of one type are serialised`() {
        for (rollback in listOf(false, true)) {
            val type = type()
            val v1 = approvedFirst(type)
            val v2 = approvedFirst(type)
            val armed = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first =
                    pool.submit {
                        runtime.inTenant(TenantId.PLATFORM, ACTOR) {
                            fetchValue(
                                ARM_SQL,
                                type,
                                v1,
                                tenant.toString(),
                            )
                            armed.countDown()
                            release.await(30, TimeUnit.SECONDS)
                            if (rollback) error("rollback")
                        }
                    }
                armed.await(30, TimeUnit.SECONDS) shouldBe true
                val second = pool.submit { arm(type, v2) }
                shouldThrow<TimeoutException> { second.get(2, TimeUnit.SECONDS) }
                release.countDown()
                runCatching { first.get(30, TimeUnit.SECONDS) }
                if (rollback) {
                    second.get(30, TimeUnit.SECONDS)
                    status(type, v1) shouldBe "APPROVED"
                    status(type, v2) shouldBe "ARMED"
                } else {
                    val e = shouldThrow<Exception> { second.get(30, TimeUnit.SECONDS) }
                    sqlState(e) shouldBe "RB001"
                    status(type, v1) shouldBe "ARMED"
                    status(type, v2) shouldBe "APPROVED"
                }
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `INV-AC-31382 the database refuses a first-version row with a changed count other than 0, flag default off`() {
        val type = type()
        val version = v()
        seed(type, version, "STAGED", today.plusDays(30))
        val e = shouldThrow<Exception> { run(type, version, true, changed = 3) }
        sqlState(e) shouldBe "23514"
        run(type, version, true, changed = 0)
        run(type, version, null, changed = 5)
        superuser(
            "select count(*)::text from rules.dry_run_delta " +
                "where pack_type = ? and pack_version = ? and not first_version",
            type,
            version,
        ) shouldBe "1"
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = PostgresRules.register(registry)
    }
}
