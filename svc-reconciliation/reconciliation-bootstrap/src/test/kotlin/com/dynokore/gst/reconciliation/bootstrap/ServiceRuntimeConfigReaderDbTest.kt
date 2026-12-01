package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.gst.reconciliation.adapters.policy.PolicyReaderSingleAttestation
import com.dynokore.gst.reconciliation.application.workpaper.SoleAttester
import com.dynokore.platform.configresolver.BusinessDate
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.configresolver.RelaxationReader
import com.dynokore.platform.configresolver.VariationPointCatalogue
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.CurrentConnection
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-30313 (INV-T-30314): the VP-40 read of the composed service returns the value stored in the config tables
 * of its own schema. Every read and store runs as the runtime login in a tenant-bound transaction, through the beans
 * `policyReader` and `relaxationReader` of service-runtime's ConfigResolverWiring and the pinned gst-catalogue.
 */
class ServiceRuntimeConfigReaderDbTest {
    private val actor = "svc:reconciliation-svc"
    private val entity = "E-30314"
    private val principal = "user-p-30314"
    private val day = LocalDate.of(2026, 6, 15)
    private val vp40 = VariationPointKey("VP-40")

    private class Wiring(
        context: ApplicationContext,
    ) {
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val connection: CurrentConnection = context.getBean(CurrentConnection::class.java)
        val catalogue: VariationPointCatalogue = context.getBean(VariationPointCatalogue::class.java)
        val policy: PolicyReader = context.getBean(PolicyReader::class.java)
        val relaxations: RelaxationReader = context.getBean(RelaxationReader::class.java)
    }

    private fun run(
        dir: Path,
        block: (Wiring) -> Unit,
    ) {
        ReconciliationContext.online(dir).run { context -> block(Wiring(context)) }
    }

    private fun Wiring.soleOperator(tenant: UUID): SoleAttester? =
        scope.bind(TenantId(tenant), actor) {
            runner.inTransaction {
                PolicyReaderSingleAttestation(policy, relaxations).soleOperator(tenant.toString(), entity, day)
            }
        }

    /** The role the catalogue names to acknowledge the sole-operator option of VP-40; a stored column, no check. */
    private fun Wiring.catalogueRole(): String {
        val acknowledger =
            catalogue
                .require(vp40)
                .options
                .first { it.key == SOLE }
                .acknowledgers
                .first()
        return checkNotNull(acknowledger.role ?: acknowledger.roleByForm.values.firstOrNull())
    }

    private fun Wiring.store(
        tenant: UUID,
        relaxationRef: UUID,
        acknowledgedRelaxation: UUID,
    ) = scope.bind(TenantId(tenant), actor) {
        runner.inTransaction {
            // the open transaction's own connection (runtime login, tenant bound); the guarded DSL refuses raw SQL
            val raw = DSL.using(connection.require(), SQLDialect.POSTGRES)
            raw.execute(
                "insert into reconciliation.config_setting (id, tenant_id, entity_id, vp_key, scope_level, scope_id, " +
                    "option_keys, option_values, source, effective_from, set_by, reason, recorded_at, " +
                    "relaxation_ref) " +
                    "values (?, ?, ?, 'VP-40', 'ENTITY', ?, array['$SOLE'], null, 'OVERRIDE', ?::date, ?, " +
                    "'a reason', now(), ?)",
                UUID.randomUUID(),
                tenant,
                entity,
                entity,
                day.toString(),
                principal,
                relaxationRef,
            )
            raw.execute(
                "insert into reconciliation.config_relaxation_acknowledgement (id, relaxation_id, tenant_id, " +
                    "entity_id, vp_key, scope_level, scope_id, option_keys, role, principal, effective_from, " +
                    "acknowledged_at) values (?, ?, ?, ?, 'VP-40', 'ENTITY', ?, array['$SOLE'], ?, ?, ?::date, " +
                    "?::timestamptz)",
                UUID.randomUUID(),
                acknowledgedRelaxation,
                tenant,
                entity,
                entity,
                catalogueRole(),
                principal,
                day.toString(),
                day
                    .atTime(10, 0)
                    .atZone(BusinessDate.ZONE)
                    .toOffsetDateTime()
                    .toString(),
            )
        }
    }

    @Test
    fun `INV-AC-30313 with no stored row the VP-40 read returns null without a database error`(
        @TempDir dir: Path,
    ) = run(dir) { wiring ->
        wiring.soleOperator(UUID.randomUUID()) shouldBe null
    }

    @Test
    fun `INV-AC-30313 with the stored rows the VP-40 read returns the acknowledger for the tenant and null for another`(
        @TempDir dir: Path,
    ) = run(dir) { wiring ->
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        val x = UUID.randomUUID()
        wiring.store(t1, x, x)
        wiring.soleOperator(t1) shouldBe SoleAttester(principal, day)
        wiring.soleOperator(t2) shouldBe null
    }

    private companion object {
        const val SOLE = "SINGLE_ATTESTATION_SOLE_OPERATOR"
    }
}
