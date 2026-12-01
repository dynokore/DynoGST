package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SignedBindings
import com.dynokore.gst.submission.adapters.SubmissionDb
import com.dynokore.gst.submission.adapters.policy.PolicyGateModes
import com.dynokore.gst.submission.domain.gate.GateMode
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-30295 (INV-T-30296): the service-runtime tables of the submission schema are tenant data under forced
 * row level security, read through the runtime login bound to a tenant as the other database tests bind it; the
 * installation setting table is platform-scoped and the runtime login cannot write it. The gate-mode read runs over the
 * JdbcPolicyReader that service-runtime's ConfigResolverWiring builds in the real context (the production
 * collaborators at the composition root), with the catalogue of product-runtime: VP-14 is stored at entity scope.
 */
class ServiceRuntimeTablesDbTest {
    private val entity = "E"
    private val day = LocalDate.of(2026, 6, 30)

    /** Calls `PolicyGateModes.modeAt(E, D)` as [tenant] on the reader of the real context. */
    private fun modeAs(
        dir: Path,
        tenant: UUID,
    ): GateMode {
        var mode: GateMode? = null
        SubmissionContext.online(dir).run { context ->
            val reader = context.getBean(PolicyReader::class.java)
            reader.javaClass.simpleName shouldBe "JdbcPolicyReader"
            val tenants = context.getBean(TenantContext::class.java)
            val runner = context.getBean(TransactionRunner::class.java)
            mode =
                tenants.bind(TenantId(tenant), "svc:submission-svc") {
                    runner.inTransaction { PolicyGateModes(reader, tenants).modeAt(entity, day) }
                }
        }
        return checkNotNull(mode)
    }

    private fun <T> runtime(
        tenant: UUID,
        block: (Connection) -> T,
    ): T =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).use { connection ->
            connection.autoCommit = false
            SignedBindings.bind(connection, tenant)
            try {
                block(connection)
            } finally {
                connection.rollback()
            }
        }

    private fun Connection.count(table: String): Int =
        createStatement().use { s ->
            s.executeQuery("select count(*) from submission.$table").use {
                it.next()
                it.getInt(1)
            }
        }

    private fun Connection.insertSetting(tenant: UUID) =
        prepareStatement(
            "insert into submission.config_setting (id, tenant_id, entity_id, vp_key, scope_level, scope_id, " +
                "option_keys, source, effective_from, set_by, reason, recorded_at) values " +
                "(?, ?, 'E', 'VP-14', 'ENTITY', 'E', array['BLOCKING'], 'OVERRIDE', date '2026-01-01', 'user-1', " +
                "'a reason', now())",
        ).use {
            it.setObject(1, UUID.randomUUID())
            it.setObject(2, tenant)
            it.executeUpdate()
        }

    private fun Connection.insertKey(tenant: UUID) =
        prepareStatement(
            "insert into submission.idempotency_key (tenant_id, principal, idempotency_key, fingerprint, status, " +
                "body, created_at) values (?, 'p1', ?, 'f', 201, '{}', now())",
        ).use {
            it.setObject(1, tenant)
            it.setObject(2, UUID.randomUUID())
            it.executeUpdate()
        }

    /** Writes one row of each table as [tenant] and commits, so another session can look for it. */
    private fun write(tenant: UUID) =
        SubmissionDb.connect(SubmissionDb.RUNTIME, SubmissionDb.RUNTIME_PASSWORD).use { connection ->
            connection.autoCommit = false
            SignedBindings.bind(connection, tenant)
            connection.insertSetting(tenant)
            connection.insertKey(tenant)
            connection.commit()
        }

    @Test
    fun `INV-AC-30295 a tenant reads one row of each written table and another tenant reads none`() {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        write(t1)
        runtime(t1) {
            it.count("config_setting") shouldBe 1
            it.count("idempotency_key") shouldBe 1
        }
        runtime(t2) {
            it.count("config_setting") shouldBe 0
            it.count("idempotency_key") shouldBe 0
        }
    }

    @Test
    fun `INV-AC-30295 a write with the tenant id of another tenant is refused with SQLSTATE 42501`() {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        runtime(t1) { shouldThrow<SQLException> { it.insertSetting(t2) }.sqlState shouldBe "42501" }
        runtime(t1) { shouldThrow<SQLException> { it.insertKey(t2) }.sqlState shouldBe "42501" }
    }

    @Test
    fun `INV-AC-30295 the installation setting table has no tenant column and the runtime cannot insert`() {
        SubmissionDb.superuser().use { connection ->
            connection.createStatement().use { s ->
                s
                    .executeQuery(
                        "select count(*) from information_schema.columns where table_schema = 'submission' " +
                            "and table_name = 'config_installation_setting' and column_name = 'tenant_id'",
                    ).use {
                        it.next()
                        it.getInt(1) shouldBe 0
                    }
                s
                    .executeQuery(
                        "select obj_description('submission.config_installation_setting'::regclass, 'pg_class')",
                    ).use {
                        it.next()
                        it.getString(1) shouldBe "platform-scoped: no tenant data"
                    }
            }
        }
        runtime(UUID.randomUUID()) { connection ->
            shouldThrow<SQLException> {
                connection
                    .prepareStatement(
                        "insert into submission.config_installation_setting (id, vp_key, option_keys, " +
                            "effective_from, set_by, reason, recorded_at) values " +
                            "(?, 'VP-14', array['BLOCKING'], current_date, 'user-1', 'a reason', now())",
                    ).use {
                        it.setObject(1, UUID.randomUUID())
                        it.executeUpdate()
                    }
            }.sqlState shouldBe "42501"
        }
    }

    @Test
    fun `INV-AC-30295 with no stored row the gate mode is ADVISORY without a database error`(
        @TempDir dir: Path,
    ) {
        modeAs(dir, UUID.randomUUID()) shouldBe GateMode.ADVISORY
    }

    @Test
    fun `INV-AC-30295 the stored VP-14 entity row gives BLOCKING to its tenant and ADVISORY to another`(
        @TempDir dir: Path,
    ) {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        write(t1)
        modeAs(dir, t1) shouldBe GateMode.BLOCKING
        modeAs(dir, t2) shouldBe GateMode.ADVISORY
    }
}
