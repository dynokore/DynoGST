package com.dynokore.gst.access.bootstrap

import com.dynokore.gst.access.adapters.events.AccessAlertOutbox
import com.dynokore.gst.access.adapters.events.AccessAlertStateOutbox
import com.dynokore.gst.access.adapters.events.AlertEntity
import com.dynokore.gst.access.application.alert.AccessAlerts
import com.dynokore.gst.access.application.alert.ActiveApprovers
import com.dynokore.gst.access.application.alert.AlertState
import com.dynokore.gst.access.application.alert.HeldApprover
import com.dynokore.gst.access.application.alert.OrphanAlertState
import com.dynokore.gst.access.application.alert.OrphanedApprovers
import com.dynokore.gst.access.application.grant.EntityDirectory
import com.dynokore.gst.access.domain.grant.EntityRef
import com.dynokore.gst.access.domain.grant.Scope
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.SQLException
import java.time.Clock
import java.util.UUID

/**
 * INV-T-29241: the ACC-001 version counter, OrphanAlertState and the real ACC-001 check over the real database,
 * migrations and outbox.
 */
class OrphanAlertVersionDbTest {
    private val json = JsonMapper.builder().build()

    private fun publisher(context: AssertableWebApplicationContext) =
        AccessAlertStateOutbox(
            context.getBean(DSLContext::class.java),
            context.getBean(OutboxWriter::class.java),
            context.getBean(TenantContext::class.java),
            json,
            context.getBean(AlertEntity::class.java),
            context.getBean(Clock::class.java),
        )

    private fun <T> command(
        context: AssertableWebApplicationContext,
        tenant: TenantId,
        block: () -> T,
    ): T =
        context.getBean(TenantContext::class.java).bind(tenant, "t") {
            context.getBean(TransactionRunner::class.java).inTransaction(block)
        }

    /** The first column of [sql], read as superuser; its one parameter is the tenant. */
    private fun column(
        sql: String,
        tenant: TenantId,
    ): List<String> =
        BoundaryFixture.asSuperuser { c ->
            c.prepareStatement(sql).use {
                it.setObject(1, tenant.value)
                it.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                }
            }
        }

    private fun versions(tenant: TenantId) = column(VERSIONS_SQL, tenant)

    private fun eventTypes(tenant: TenantId) =
        column(TYPES_SQL, tenant).filter {
            it == AccessAlertOutbox.EVENT_TYPE || it == AccessAlertStateOutbox.EVENT_TYPE
        }

    private fun settledEvents(tenant: TenantId): List<String> =
        BoundaryFixture.asSuperuser { c ->
            c.prepareStatement(SETTLED_SQL).use {
                it.setObject(1, tenant.value)
                it.setString(2, AccessAlertStateOutbox.EVENT_TYPE)
                it.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) summary(json.readTree(rows.getString(1))) else null }.toList()
                }
            }
        }

    private fun summary(event: JsonNode) =
        listOf(
            event.get("entityRef").stringValue(),
            event.get("state").stringValue(),
            event.get("stateVersion").longValue(),
        ).joinToString(":")

    @Test
    fun `INV-AC-29240 versions count per entity and tenant and a rollback leaves no event and no version`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val (a, b) = TenantId(UUID.randomUUID()) to TenantId(UUID.randomUUID())
            val states = publisher(context)
            val e1 = EntityRef("E1")
            command(context, a) { states.settled(e1, AlertState.RAISED) }
            command(context, a) { states.settled(e1, AlertState.CLEARED) }
            command(context, a) { states.settled(EntityRef("E2"), AlertState.RAISED) }
            command(context, a) { states.settled(e1, AlertState.RAISED) }
            command(context, b) { states.settled(e1, AlertState.RAISED) }
            val stored = listOf("E1:RAISED:1", "E1:CLEARED:2", "E2:RAISED:1", "E1:RAISED:3")
            assertThat(settledEvents(a)).isEqualTo(stored)
            assertThat(settledEvents(b)).isEqualTo(listOf("E1:RAISED:1"))
            val marker = IllegalStateException("roll back")
            assertThatThrownBy {
                command(context, a) {
                    states.settled(e1, AlertState.CLEARED)
                    throw marker
                }
            }.isSameAs(marker)
            assertThat(settledEvents(a)).isEqualTo(stored)
            assertThat(versions(a)).isEqualTo(listOf("E1:ACC-001:3", "E2:ACC-001:1"))
            assertThat(versions(b)).isEqualTo(listOf("E1:ACC-001:1"))
            BoundaryFixture.asRuntime { c ->
                c.createStatement().use { s ->
                    s.executeQuery("select count(*) from access.orphan_alert_version").use {
                        it.next()
                        assertThat(it.getInt(1)).isEqualTo(0)
                    }
                }
            }
        }
    }

    @Test
    fun `INV-AC-29240 close answers true only for the call that deleted the open row`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val tenant = TenantId(UUID.randomUUID())
            val state = context.getBean(OrphanAlertState::class.java)
            val e1 = EntityRef("E1")
            assertThat(command(context, tenant) { state.close(e1) }).isFalse()
            command(context, tenant) { state.tryOpen(e1) }
            assertThat(command(context, tenant) { state.close(e1) }).isTrue()
            assertThat(command(context, tenant) { state.close(e1) }).isFalse()
        }
    }

    @Test
    fun `INV-AC-29240 the grants, the five refused rows and the column set of the version table are exact`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val granted =
                listOf("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES").filter { privilege ->
                    BoundaryFixture.asSuperuser { c ->
                        c.prepareStatement(PRIVILEGE_SQL).use {
                            it.setString(1, privilege)
                            it.executeQuery().use { r -> r.next() && r.getBoolean(1) }
                        }
                    }
                }
            assertThat(granted).isEqualTo(listOf("SELECT", "INSERT", "UPDATE"))
            listOf(
                "'E1', 'ACC-002', 1",
                "'E1', 'ACC-001', 0",
                "'', 'ACC-001', 1",
                "'   ', 'ACC-001', 1",
                "E'\\t', 'ACC-001', 1",
            ).forEach { values ->
                assertThatThrownBy {
                    BoundaryFixture.asSuperuser { c ->
                        c.createStatement().use {
                            it.execute("$INSERT_SQL values (gen_random_uuid(), $values)")
                        }
                    }
                }.isInstanceOfSatisfying(SQLException::class.java) {
                    assertThat(it.sqlState).isEqualTo(CHECK_VIOLATION)
                }
            }
            val columns =
                BoundaryFixture.asSuperuser { c ->
                    c.createStatement().use { s ->
                        s.executeQuery(COLUMNS_SQL).use { rows ->
                            generateSequence { if (rows.next()) rows.getString(1) else null }.toSet()
                        }
                    }
                }
            assertThat(columns).isEqualTo(setOf("tenant_id", "entity_ref", "acc_code", "state_version"))
        }
    }

    @Test
    fun `INV-AC-29240 both events of the real ACC-001 check roll back or commit with its state and version`() {
        BoundaryFixture.runner().run { context ->
            context.startupFailure?.let { throw it }
            val tenant = TenantId(UUID.randomUUID())
            OrphanEnv.entity(context, tenant, "E1")
            Seeds.grant(context, tenant, OrphanEnv.lapsed("user:old", Scope.Entity(EntityRef("E1"))))
            val alerts = context.getBean(AccessAlerts::class.java)
            assertThat(alerts).isInstanceOf(AccessAlertOutbox::class.java)
            val check =
                OrphanedApprovers(
                    context.getBean(ActiveApprovers::class.java),
                    context.getBean(HeldApprover::class.java),
                    context.getBean(OrphanAlertState::class.java),
                    context.getBean(EntityDirectory::class.java),
                    alerts,
                    context.getBean(Clock::class.java),
                    publisher(context),
                )
            val scope = Scope.Entity(EntityRef("E1"))

            val marker = IllegalStateException("roll back after the check")
            assertThatThrownBy {
                command(context, tenant) {
                    check.afterChange(scope)
                    throw marker
                }
            }.isSameAs(marker)
            assertThat(eventTypes(tenant)).isEqualTo(emptyList<String>())
            assertThat(OrphanEnv.openRows(tenant)).isEqualTo(emptySet<String>())
            assertThat(versions(tenant)).isEqualTo(emptyList<String>())

            command(context, tenant) { check.afterChange(scope) }
            assertThat(eventTypes(tenant).sorted())
                .isEqualTo(listOf(AccessAlertOutbox.EVENT_TYPE, AccessAlertStateOutbox.EVENT_TYPE).sorted())
            assertThat(settledEvents(tenant)).isEqualTo(listOf("E1:RAISED:1"))
            assertThat(OrphanEnv.openRows(tenant)).isEqualTo(setOf("E1"))
            assertThat(versions(tenant)).isEqualTo(listOf("E1:ACC-001:1"))
        }
    }

    private companion object {
        const val VERSIONS_SQL =
            "select entity_ref || ':' || acc_code || ':' || state_version from access.orphan_alert_version " +
                "where tenant_id = ? order by 1"
        const val TYPES_SQL = "select type from access.outbox where tenant_id = ? order by seq"
        const val SETTLED_SQL = "select data::text from access.outbox where tenant_id = ? and type = ? order by seq"
        const val PRIVILEGE_SQL = "select has_table_privilege('access_runtime', 'access.orphan_alert_version', ?)"
        const val INSERT_SQL =
            "insert into access.orphan_alert_version (tenant_id, entity_ref, acc_code, state_version)"
        const val COLUMNS_SQL =
            "select column_name from information_schema.columns " +
                "where table_schema = 'access' and table_name = 'orphan_alert_version'"
        const val CHECK_VIOLATION = "23514"
    }
}
