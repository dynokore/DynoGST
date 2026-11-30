package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.SignedBindings
import com.dynokore.gst.payload.adapters.build.ConnectionFamilyLookup
import com.dynokore.gst.payload.application.build.FamilyRequest
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-30304 (INV-T-30305): the VP-71 read of the full service context, over the `PolicyReader` bean that
 * service-runtime's ConfigResolverWiring builds (a JdbcPolicyReader), returns the catalogue default with no stored
 * row and the stored election of a tenant from the service-owned config tables, and nothing of another tenant.
 */
class ServiceRuntimeConfigReaderDbTest {
    private val actor = "svc:payload-svc"
    private val entity = "E-30304"
    private val connection = "C-30304"
    private val day = LocalDate.of(2026, 12, 1)

    private class Reader(
        context: ApplicationContext,
    ) {
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val policy: PolicyReader = context.getBean(PolicyReader::class.java)
    }

    private fun run(
        dir: Path,
        block: (Reader) -> Unit,
    ) {
        PayloadContext.online(dir).run { context -> block(Reader(context)) }
    }

    private fun Reader.family(
        tenant: UUID,
        date: LocalDate,
    ): String? =
        scope.bind(TenantId(tenant), actor) {
            runner.inTransaction {
                ConnectionFamilyLookup(policy) { TenantId(tenant) }.optionKeyOf(FamilyRequest(entity, connection, date))
            }
        }

    private fun store(
        tenant: UUID,
        level: String,
        scopeId: String,
    ) = PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
        c.autoCommit = false
        SignedBindings.bind(c, tenant)
        c
            .prepareStatement(
                "insert into payload.config_setting (id, tenant_id, entity_id, vp_key, scope_level, scope_id, " +
                    "option_keys, option_values, source, effective_from, set_by, reason, recorded_at) values " +
                    "(?, ?, ?, 'VP-71', ?, ?, array['SG_PEPPOL_BIS'], null, 'OVERRIDE', ?, 'user-1', " +
                    "'a reason', now())",
            ).use {
                it.setObject(1, UUID.randomUUID())
                it.setObject(2, tenant)
                it.setString(3, entity)
                it.setString(4, level)
                it.setString(5, scopeId)
                it.setObject(6, day.minusDays(1))
                it.executeUpdate()
            }
        c.commit()
    }

    @Test
    fun `INV-AC-30304 with no stored row the VP-71 read returns the catalogue default PINT_SG`(
        @TempDir dir: Path,
    ) = run(dir) { reader ->
        reader.policy.javaClass.name shouldBe "com.dynokore.platform.configresolver.JdbcPolicyReader"
        reader.family(UUID.randomUUID(), day) shouldBe "PINT_SG"
    }

    @Test
    fun `INV-AC-30304 the stored VP-71 election is read as T1 and is not seen as T2`(
        @TempDir dir: Path,
    ) = run(dir) { reader ->
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        store(t1, "AP_CONNECTION", connection)
        reader.family(t1, day) shouldBe "SG_PEPPOL_BIS"
        reader.family(t2, day) shouldBe "PINT_SG"
    }
}
