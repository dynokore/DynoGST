package com.dynokore.gst.reconciliation.adapters

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

/**
 * INV-AC-30313 (INV-T-30314): the service-runtime tables of the reconciliation schema are tenant data under forced
 * row level security, read through the runtime login bound to a tenant as the other database tests bind it; the
 * installation setting table is platform-scoped and the runtime login cannot write it. The VP-40 reader cases wait
 * for a ruling on the catalogue binding (see the merge request).
 */
class ServiceRuntimeTablesDbTest {
    private fun <T> runtime(
        tenant: UUID,
        block: (Connection) -> T,
    ): T =
        ReconciliationDb.connect(ReconciliationDb.RUNTIME, ReconciliationDb.RUNTIME_PASSWORD).use { connection ->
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
            s.executeQuery("select count(*) from reconciliation.$table").use {
                it.next()
                it.getInt(1)
            }
        }

    private fun Connection.insertSetting(tenant: UUID) =
        prepareStatement(
            "insert into reconciliation.config_setting (id, tenant_id, vp_key, scope_level, scope_id, entity_id, " +
                "option_keys, source, effective_from, set_by, reason, recorded_at) values " +
                "(?, ?, 'VP-40', 'ENTITY', ?, 'E1', array['SINGLE_ATTESTATION_SOLE_OPERATOR'], 'OVERRIDE', " +
                "current_date, 'user-1', 'a reason', now())",
        ).use {
            it.setObject(1, UUID.randomUUID())
            it.setObject(2, tenant)
            it.setString(3, "E1")
            it.executeUpdate()
        }

    private fun Connection.insertKey(tenant: UUID) =
        prepareStatement(
            "insert into reconciliation.idempotency_key (tenant_id, principal, idempotency_key, fingerprint, status, " +
                "body, created_at) values (?, 'p1', ?, 'f', 201, '{}', now())",
        ).use {
            it.setObject(1, tenant)
            it.setObject(2, UUID.randomUUID())
            it.executeUpdate()
        }

    /** Writes one row of each table as [tenant] and commits, so another session can look for it. */
    private fun write(tenant: UUID) =
        ReconciliationDb.connect(ReconciliationDb.RUNTIME, ReconciliationDb.RUNTIME_PASSWORD).use { connection ->
            connection.autoCommit = false
            SignedBindings.bind(connection, tenant)
            connection.insertSetting(tenant)
            connection.insertKey(tenant)
            connection.commit()
        }

    @Test
    fun `INV-AC-30313 a tenant reads one row of each written table and another tenant reads none`() {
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
    fun `INV-AC-30313 a write with the tenant id of another tenant is refused with SQLSTATE 42501`() {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        runtime(t1) { shouldThrow<SQLException> { it.insertSetting(t2) }.sqlState shouldBe "42501" }
        runtime(t1) { shouldThrow<SQLException> { it.insertKey(t2) }.sqlState shouldBe "42501" }
    }

    @Test
    fun `INV-AC-30313 the installation setting table has no tenant column and the runtime login cannot write it`() {
        ReconciliationDb.superuser().use { connection ->
            connection.createStatement().use { s ->
                s
                    .executeQuery(
                        "select count(*) from information_schema.columns where table_schema = 'reconciliation' " +
                            "and table_name = 'config_installation_setting' and column_name = 'tenant_id'",
                    ).use {
                        it.next()
                        it.getInt(1) shouldBe 0
                    }
                s
                    .executeQuery(
                        "select obj_description('reconciliation.config_installation_setting'::regclass, 'pg_class')",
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
                        "insert into reconciliation.config_installation_setting (id, vp_key, option_keys, " +
                            "effective_from, set_by, reason, recorded_at) values " +
                            "(?, 'VP-40', array['SINGLE_ATTESTATION_SOLE_OPERATOR'], current_date, 'user-1', " +
                            "'a reason', now())",
                    ).use {
                        it.setObject(1, UUID.randomUUID())
                        it.executeUpdate()
                    }
            }.sqlState shouldBe "42501"
        }
    }
}
