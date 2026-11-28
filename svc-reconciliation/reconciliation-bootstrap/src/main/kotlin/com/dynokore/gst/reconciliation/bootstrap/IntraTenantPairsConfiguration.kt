package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.gst.reconciliation.adapters.http.AuthorityReplicaReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.http.ReconciliationReadAuthority
import com.dynokore.gst.reconciliation.adapters.persistence.JooqIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.application.run.PairingRecordsReader
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TenantContext
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The beans of the intra-tenant pairing view (INV-T-29696, INV-REQ-740): the read adapter and the use case. The use
 * case opens no transaction; its caller does. It also binds the shared read authority port over
 * `AuthorityReplica.decide`.
 */
@Configuration(proxyBeanMethods = false)
class IntraTenantPairsConfiguration {
    @Bean
    fun pairingRecordsReader(dsl: DSLContext): PairingRecordsReader = JooqIntraTenantPairs(dsl)

    @Bean
    fun listIntraTenantPairs(reader: PairingRecordsReader): ListIntraTenantPairs = ListIntraTenantPairs(reader)

    @Bean
    fun reconciliationReadAuthority(
        replica: AuthorityReplica,
        tenants: TenantContext,
    ): ReconciliationReadAuthority = AuthorityReplicaReconciliationReadAuthority(replica, tenants)
}
