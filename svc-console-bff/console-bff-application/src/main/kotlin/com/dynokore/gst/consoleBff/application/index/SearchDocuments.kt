package com.dynokore.gst.consoleBff.application.index

import com.dynokore.gst.consoleBff.application.exceptions.EntityScope

/** Scoped permission key of the counterparty and amount criteria. */
const val SEARCH_CONTENT_KEY = "doc.view.content"

/** Scoped permission key of the acknowledgement identifier criterion. */
const val SEARCH_BY_ACK_KEY = "enquiry-lookup.by-acknowledgement"

/**
 * The searchDocuments read (INV-REQ-1037): limit checked first, then the allowed entities of each distinct criterion
 * key, asked once per key; a key allowed on no entity refuses the whole call. The read covers only the entity scope of
 * the caller intersected with every such answer (least privilege, NIST SP 800-53 AC-6), then narrowed to `entityRef`.
 * An empty result answers the empty page without a read. The page sizes come from named configuration, no default here.
 */
class SearchDocuments(
    private val scope: EntityScope,
    private val criterionScopes: DocumentSearchScopes,
    private val reads: DocumentIndexReads,
    private val maxLimit: Int,
    private val defaultLimit: Int,
) {
    fun search(query: SearchDocumentsQuery): SearchDocumentsResult {
        val limit = query.criteria.limit ?: defaultLimit
        return if (limit < 1 || limit > maxLimit) SearchDocumentsResult.BadLimit else read(query, limit)
    }

    private fun read(
        query: SearchDocumentsQuery,
        limit: Int,
    ): SearchDocumentsResult {
        val answers =
            requiredKeys(query).map { criterionScopes.entitiesAllowed(query.tenantId, query.principalId, it) }
        return if (answers.any { it.isEmpty() }) {
            SearchDocumentsResult.Forbidden
        } else {
            SearchDocumentsResult.Found(page(query, limit, answers))
        }
    }

    private fun page(
        query: SearchDocumentsQuery,
        limit: Int,
        answers: List<Set<String>>,
    ): DocumentSearchPage {
        val granted =
            answers.fold(
                scope.entitiesOf(query.tenantId, query.principalId),
            ) { held, allowed -> held intersect allowed }
        val ref = query.criteria.entityRef
        val entities = if (ref == null) granted else granted intersect setOf(ref)
        return if (entities.isEmpty()) {
            DocumentSearchPage(emptyList(), null)
        } else {
            reads.search(query.tenantId, entities, query.criteria, limit, query.criteria.cursor)
        }
    }

    private fun requiredKeys(query: SearchDocumentsQuery): Set<String> {
        val c = query.criteria
        return buildSet {
            if (c.counterparty != null || c.amountFrom != null || c.amountTo != null) add(SEARCH_CONTENT_KEY)
            if (c.acknowledgementId != null) add(SEARCH_BY_ACK_KEY)
        }
    }
}
