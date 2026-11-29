package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.deferral.JooqDeferralStore
import com.dynokore.gst.consoleBff.adapters.deferral.JooqDeferralTargets
import com.dynokore.gst.consoleBff.adapters.deferral.ReplicaDeferAuthority
import com.dynokore.gst.consoleBff.application.deferral.DeferTarget
import com.dynokore.gst.consoleBff.application.deferral.DeferralStore
import com.dynokore.gst.consoleBff.application.deferral.DeferralTargets
import com.dynokore.gst.consoleBff.application.deferral.UndeferTarget
import com.dynokore.gst.consoleBff.domain.deferral.Deferral
import com.dynokore.gst.consoleBff.domain.deferral.DeferralTarget
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** deferDocument and undeferDocument (INV-REQ-960): use cases over the jOOQ store and the replica authority. */
@Configuration(proxyBeanMethods = false)
class DeferralsConfiguration {
    @Bean
    fun deferTarget(
        authorityReplica: AuthorityReplica,
        dsl: DSLContext,
        transactions: TransactionRunner,
        tenants: TenantContext,
        clock: Clock,
    ) = DeferTarget(
        ReplicaDeferAuthority(authorityReplica, clock, Duration.ofSeconds(1)),
        transactional(JooqDeferralTargets(dsl), transactions),
        transactional(JooqDeferralStore(dsl, tenants), transactions),
        clock,
        UUID::randomUUID,
    )

    @Bean
    fun undeferTarget(
        authorityReplica: AuthorityReplica,
        dsl: DSLContext,
        transactions: TransactionRunner,
        tenants: TenantContext,
        clock: Clock,
    ) = UndeferTarget(
        ReplicaDeferAuthority(authorityReplica, clock, Duration.ofSeconds(1)),
        transactional(JooqDeferralStore(dsl, tenants), transactions),
    )

    @Bean
    fun deferralsController(
        deferTarget: DeferTarget,
        undeferTarget: UndeferTarget,
    ) = DeferralsController(deferTarget, undeferTarget)

    @Bean
    fun deferralsProblemAdvice() = DeferralsProblemAdvice()

    /** Each target read runs in one transaction: the tenant binding is set on its connection (INV-REQ-854). */
    private fun transactional(
        targets: DeferralTargets,
        transactions: TransactionRunner,
    ) = object : DeferralTargets {
        override fun openDocument(
            entityRef: String,
            docUuid: String,
        ): Boolean = transactions.inTransaction { targets.openDocument(entityRef, docUuid) }

        override fun openGroup(
            entityRef: String,
            groupKey: String,
        ): Boolean = transactions.inTransaction { targets.openGroup(entityRef, groupKey) }
    }

    /** Each store call runs in one transaction: the tenant binding is set on its connection (INV-REQ-854). */
    private fun transactional(
        store: DeferralStore,
        transactions: TransactionRunner,
    ) = object : DeferralStore {
        override fun deferIfAbsent(candidate: Deferral): Deferral =
            transactions.inTransaction { store.deferIfAbsent(candidate) }

        override fun undo(
            entityRef: String,
            deferralId: UUID,
        ): Deferral? = transactions.inTransaction { store.undo(entityRef, deferralId) }

        override fun findDeferred(
            entityRef: String,
            target: DeferralTarget,
        ): Deferral? = transactions.inTransaction { store.findDeferred(entityRef, target) }
    }
}
