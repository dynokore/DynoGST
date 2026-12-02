package com.dynokore.gst.tenancy.adapters.calendar

import com.dynokore.gst.tenancy.adapters.persistence.column
import com.dynokore.gst.tenancy.application.period.PackActivationRecompute
import com.dynokore.platform.tenancykernel.PlatformTenantBinding
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.LocalDate

/**
 * Fans the pack-activation recompute out per tenant (INV-T-30675). A pack event is delivered under the platform
 * tenant, whose binding reads no customer row (forced row-level security), so the wrapped [PackActivationRecompute]
 * runs once per tenant, each in a transaction of its own bound to that tenant. The tenant ids come from the definer
 * function `tenancy.list_tenant_ids()`, read under the platform binding outside the consumer's open transaction
 * (the same source as the certification directory). The pack rows are platform rows readable by every tenant, but a
 * transaction of its own does not see an uncommitted write of the consumer's transaction, so [committed] writes the
 * replica in a transaction of its own first; every write is idempotent, so a redelivery repeats it safely.
 */
class PerTenantPackRecompute(
    private val delegate: PackActivationRecompute,
    private val dsl: DSLContext,
    private val tenants: TenantContext,
    private val platform: PlatformTenantBinding,
    private val tx: TransactionRunner,
    private val actor: String,
) {
    /** Runs [write] under the platform binding in its own committed transaction, set aside from the open one. */
    fun <T> committed(write: () -> T): T =
        tx.outsideOpenTransaction { platform.bindPlatform(actor) { tx.inTransaction { write() } } }

    fun onStaged(
        packIdentifier: String,
        version: String,
    ) = perTenant { delegate.onStaged(packIdentifier, version) }

    fun onActivated(
        packIdentifier: String,
        version: String,
        effectiveFrom: LocalDate,
    ) = perTenant { delegate.onActivated(packIdentifier, version, effectiveFrom) }

    private fun perTenant(recompute: () -> Unit) {
        tx.outsideOpenTransaction {
            tenantIds().forEach { tenant ->
                tenants.bind(tenant, actor) { tx.inTransaction { recompute() } }
            }
        }
    }

    private fun tenantIds(): List<TenantId> =
        platform.bindPlatform(actor) {
            tx.inTransaction {
                dsl
                    .select(DSL.function(DSL.name("tenancy", "list_tenant_ids"), SQLDataType.UUID))
                    .fetch()
                    .map { TenantId(it.value1().column("tenant_id")) }
            }
        }
}
