package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.adapters.http.CounterpartyCorrectionAudit
import com.dynokore.gst.masterdata.adapters.persistence.JooqBulkResolveOperations
import com.dynokore.gst.masterdata.adapters.persistence.JooqCounterpartyRepository
import com.dynokore.gst.masterdata.adapters.persistence.JooqPendingChangeRepository
import com.dynokore.gst.masterdata.adapters.persistence.JooqStructureNodeRepository
import com.dynokore.gst.masterdata.adapters.persistence.JooqTripleRepository
import com.dynokore.gst.masterdata.application.counterparty.ApplyStructureNode
import com.dynokore.gst.masterdata.application.counterparty.BulkResolve
import com.dynokore.gst.masterdata.application.counterparty.BulkResolveOperations
import com.dynokore.gst.masterdata.application.counterparty.CorrectCounterpartyData
import com.dynokore.gst.masterdata.application.counterparty.CounterpartyRepository
import com.dynokore.gst.masterdata.application.counterparty.MasterDataResolvedPublisher
import com.dynokore.gst.masterdata.application.counterparty.ReadCounterpartyHistory
import com.dynokore.gst.masterdata.application.counterparty.RecordCounterparty
import com.dynokore.gst.masterdata.application.counterparty.ResolveCounterparty
import com.dynokore.gst.masterdata.application.counterparty.StructureNodeRepository
import com.dynokore.gst.masterdata.application.identity.BackdatedCorrections
import com.dynokore.gst.masterdata.application.identity.ConfirmIdentityTripleChange
import com.dynokore.gst.masterdata.application.identity.ConfirmerAuthority
import com.dynokore.gst.masterdata.application.identity.ConfirmerPolicy
import com.dynokore.gst.masterdata.application.identity.PendingChangeRepository
import com.dynokore.gst.masterdata.application.identity.ProposeIdentityTripleChange
import com.dynokore.gst.masterdata.application.identity.ReadActiveIdentityTriples
import com.dynokore.gst.masterdata.application.identity.ResolveIdentityTriple
import com.dynokore.gst.masterdata.application.identity.TripleRepository
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.serviceruntime.http.IdempotencyStore
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * TPL-18: the only place a use case is constructed. No DataSource bean here or anywhere in the service (owner ruling
 * INV-Q-4196): the one application pool is Spring Boot's `dataSource` from spring.datasource.* (TPL-16).
 */
@Configuration(proxyBeanMethods = false)
@Suppress("TooManyFunctions") // one bean method per wired part (INV-Q-4629), as the sibling configurations do
class UseCases {
    @Bean
    fun tripleRepository(
        dsl: DSLContext,
        clock: Clock,
    ): TripleRepository = JooqTripleRepository(dsl, clock)

    @Bean
    fun resolveIdentityTriple(
        tx: TransactionRunner,
        triples: TripleRepository,
    ) = ResolveIdentityTriple(tx, triples)

    @Bean
    fun readActiveIdentityTriples(
        tx: TransactionRunner,
        triples: TripleRepository,
        clock: Clock,
    ) = ReadActiveIdentityTriples(tx, triples, clock)

    @Bean
    fun pendingChangeRepository(
        dsl: DSLContext,
        clock: Clock,
    ): PendingChangeRepository = JooqPendingChangeRepository(dsl, clock)

    @Bean
    fun proposeIdentityTripleChange(
        tx: TransactionRunner,
        changes: PendingChangeRepository,
    ) = ProposeIdentityTripleChange(tx, changes)

    @Bean
    fun confirmIdentityTripleChange(
        tx: TransactionRunner,
        changes: PendingChangeRepository,
        triples: TripleRepository,
        authority: ConfirmerAuthority,
        corrections: BackdatedCorrections,
    ) = ConfirmIdentityTripleChange(tx, changes, triples, authority, corrections)

    @Bean
    fun counterpartyRepository(
        dsl: DSLContext,
        clock: Clock,
    ): CounterpartyRepository = JooqCounterpartyRepository(dsl, clock)

    @Bean
    fun bulkResolveOperations(
        dsl: DSLContext,
        clock: Clock,
    ): BulkResolveOperations = JooqBulkResolveOperations(dsl, clock)

    @Bean
    fun structureNodeRepository(
        dsl: DSLContext,
        clock: Clock,
    ): StructureNodeRepository = JooqStructureNodeRepository(dsl, clock)

    @Bean
    fun resolveCounterparty(
        tx: TransactionRunner,
        parties: CounterpartyRepository,
        structure: StructureNodeRepository,
    ) = ResolveCounterparty(tx, parties, structure)

    @Bean
    fun recordCounterparty(
        tx: TransactionRunner,
        parties: CounterpartyRepository,
        clock: Clock,
        publisher: MasterDataResolvedPublisher,
    ) = RecordCounterparty(tx, parties, clock, publisher)

    @Bean
    fun bulkResolve(
        tx: TransactionRunner,
        record: RecordCounterparty,
        operations: BulkResolveOperations,
    ) = BulkResolve(tx, record, operations)

    @Bean
    fun correctCounterpartyData(
        tx: TransactionRunner,
        parties: CounterpartyRepository,
        record: RecordCounterparty,
    ) = CorrectCounterpartyData(tx, parties, record)

    @Bean
    fun counterpartyCorrectionAudit(
        writer: AuditWriter,
        tenants: TenantContext,
    ) = CounterpartyCorrectionAudit(writer, tenants)

    @Bean
    fun readCounterpartyHistory(
        tx: TransactionRunner,
        parties: CounterpartyRepository,
    ) = ReadCounterpartyHistory(tx, parties)

    @Bean
    fun applyStructureNode(
        tx: TransactionRunner,
        nodes: StructureNodeRepository,
    ) = ApplyStructureNode(tx, nodes)

    /**
     * Fail-fast (12-factor): the correction route resolves [IdempotencyStore] lazily, so a context that has the
     * platform's end-user resolver (the condition under which platform-libs creates the store) but no store must fail
     * at startup, not answer 500 at the first call.
     */
    @Bean
    fun idempotencyStoreStartupCheck(
        resolver: ObjectProvider<EndUserPrincipalResolver>,
        store: ObjectProvider<IdempotencyStore>,
    ) = SmartInitializingSingleton {
        check(resolver.getIfAvailable() == null || store.getIfAvailable() != null) {
            "IdempotencyStore bean is missing although an EndUserPrincipalResolver exists"
        }
    }
}
