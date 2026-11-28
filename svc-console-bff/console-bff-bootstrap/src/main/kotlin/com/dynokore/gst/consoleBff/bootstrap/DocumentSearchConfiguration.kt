package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.authz.CatalogueReadPermissions
import com.dynokore.gst.consoleBff.adapters.authz.ReplicaDocumentSearchScope
import com.dynokore.gst.consoleBff.application.index.DocumentIndexReads
import com.dynokore.gst.consoleBff.application.index.DocumentSearchPage
import com.dynokore.gst.consoleBff.application.index.SearchDocuments
import com.dynokore.gst.consoleBff.domain.index.DocumentSearchCriteria
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

/**
 * The searchDocuments read (INV-REQ-1037): the use case over the jOOQ index reader, with one
 * [ReplicaDocumentSearchScope] as both its entity scope and its criterion scopes. The session's tenant and acting user
 * ID are bound for the call, and only the index read runs in a transaction, so no decision holds a connection.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsoleDocumentSearchProperties::class)
class DocumentSearchConfiguration {
    @Bean
    @Suppress("LongParameterList") // one argument per collaborator of the composition
    fun documentSearch(
        authorityReplica: AuthorityReplica,
        documentIndexReads: DocumentIndexReads,
        tenants: TenantContext,
        transactions: TransactionRunner,
        clock: Clock,
        properties: ConsoleDocumentSearchProperties,
    ): DocumentSearch {
        val scope =
            ReplicaDocumentSearchScope(authorityReplica, CatalogueReadPermissions(), clock, Duration.ofSeconds(1))
        val useCase =
            SearchDocuments(
                scope,
                scope,
                transactional(documentIndexReads, transactions),
                properties.maxLimit,
                properties.defaultLimit,
            )
        return DocumentSearch { query ->
            tenants.bind(TenantId.of(query.tenantId), query.principalId) { useCase.search(query) }
        }
    }

    @Bean
    fun documentSearchController(documentSearch: DocumentSearch) = DocumentSearchController(documentSearch)

    private fun transactional(
        reads: DocumentIndexReads,
        transactions: TransactionRunner,
    ) = object : DocumentIndexReads {
        override fun search(
            tenantId: String,
            entityRefs: Set<String>,
            criteria: DocumentSearchCriteria,
            limit: Int,
            cursor: String?,
        ): DocumentSearchPage =
            transactions.inTransaction { reads.search(tenantId, entityRefs, criteria, limit, cursor) }
    }
}

/**
 * `console.document-search.*`: the largest and the default page size of searchDocuments (INV-REQ-1037). No default in
 * code: a missing or non-positive value, or a default above the maximum, fails the start naming the property
 * (12-factor).
 */
@ConfigurationProperties("console.document-search")
class ConsoleDocumentSearchProperties(
    maxLimit: Int?,
    defaultLimit: Int?,
) {
    val maxLimit: Int =
        requireNotNull(maxLimit) { "console.document-search.max-limit is required" }
            .also { require(it >= 1) { "console.document-search.max-limit must be at least 1, was $it" } }
    val defaultLimit: Int =
        requireNotNull(defaultLimit) { "console.document-search.default-limit is required" }
            .also {
                require(it >= 1 && it <= this.maxLimit) {
                    "console.document-search.default-limit must be between 1 and max-limit, was $it"
                }
            }
}
