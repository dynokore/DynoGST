package com.dynokore.gst.consoleBff.adapters.authz

import com.dynokore.gst.consoleBff.application.authz.ReadPermissions

/**
 * The permission-key source of the read authorisation filter: one table of the reads console-bff serves, each with the
 * `x-operation.permission` of its operation in the console-bff contract (the key the generated operation-to-roles map
 * is asked about). No role name is held (INV-Q-10027). The method is compared by equality and the path by segment
 * equality (a `{name}` segment takes one non-blank segment); any other route, and a request that two or more entries
 * match, is unmapped (null), so the filter refuses it (OWASP ASVS V4.1.1, deny by default).
 */
class CatalogueReadPermissions(
    private val domainEntries: List<DomainEntry> = DOMAIN_ENTRIES,
    private val entries: List<Entry> = ENTRIES,
) : ReadPermissions {
    /** One served read: the route, the contract operation id and its permission key. */
    data class Entry(
        val method: String,
        val pathTemplate: String,
        val operationId: String,
        val permissionKey: String,
        /** The query parameter naming the entity the read is about; absent when the read names no entity. */
        val entityParameter: String? = null,
        /** The `{name}` path variable naming the entity of the read; absent when the entity is not in the path. */
        val entityPathVariable: String? = null,
        /** An entity list read: a caller allowed on at least one entity is admitted. Only for a read naming none. */
        val entityListRead: Boolean = false,
    ) {
        init {
            require(!entityListRead || (entityParameter == null && entityPathVariable == null)) {
                "an entity list read names no entity: $operationId"
            }
        }
    }

    /**
     * One served read whose path template may hold `{name}` segments and whose permission key is chosen by the value
     * of one query parameter ([domainParameter]) through [keysByDomain] (exact, case-sensitive equality).
     */
    data class DomainEntry(
        val method: String,
        val pathTemplate: String,
        val operationId: String,
        val domainParameter: String,
        val keysByDomain: Map<String, String>,
    )

    override fun keyFor(
        method: String,
        pathTemplate: String,
    ): String? = entryOf(method, pathTemplate)?.permissionKey

    override fun keyFor(
        method: String,
        path: String,
        queryValue: (String) -> String?,
    ): String? {
        val matched = entriesMatching(method, path)
        // an ambiguous match is refused here too: it never falls through to the domain-keyed routes
        return if (matched.isNotEmpty()) {
            matched.singleOrNull()?.permissionKey
        } else {
            domainKeyOf(
                method,
                path,
                queryValue,
            )
        }
    }

    private fun domainKeyOf(
        method: String,
        path: String,
        queryValue: (String) -> String?,
    ): String? =
        domainEntries
            .firstOrNull { it.method == method && matches(it.pathTemplate, path) }
            ?.let { entry ->
                queryValue(entry.domainParameter)?.takeIf { it.isNotBlank() }?.let { entry.keysByDomain[it] }
            }

    override fun entityParameterFor(
        method: String,
        pathTemplate: String,
    ): String? = entryOf(method, pathTemplate)?.entityParameter

    override fun entityPathVariableFor(
        method: String,
        pathTemplate: String,
    ): String? = entryOf(method, pathTemplate)?.entityPathVariable

    override fun admitsAnyEntityFor(
        method: String,
        pathTemplate: String,
    ): Boolean = entryOf(method, pathTemplate)?.entityListRead == true

    override fun entityRefFor(
        method: String,
        path: String,
    ): String? {
        val entry = entryOf(method, path)
        val index = entry?.entityPathVariable?.let { entry.pathTemplate.split('/').indexOf("{$it}") } ?: -1
        return if (index >= 0) path.split('/')[index] else null
    }

    private fun entryOf(
        method: String,
        pathTemplate: String,
    ): Entry? = entriesMatching(method, pathTemplate).singleOrNull()

    private fun entriesMatching(
        method: String,
        path: String,
    ): List<Entry> = entries.filter { it.method == method && matchesSegments(it.pathTemplate, path) }

    companion object {
        /**
         * The domain-keyed routes: previewConfigurationPromotion is decided by the direct-editing permission key of
         * the requested domain (INV-REQ-1128), at tenant scope as the route names no entity.
         */
        val DOMAIN_ENTRIES: List<DomainEntry> =
            listOf(
                DomainEntry(
                    "GET",
                    "/bff/configuration-bundles/{bundleId}/promotion-diff",
                    "previewConfigurationPromotion",
                    "domain",
                    mapOf("mapping-pack" to "mapping-pack.author", "identity-triple" to "entity-config.manage"),
                ),
            )

        /**
         * A template matches a path when both have the same number of `/`-separated segments and every segment is
         * equal, except that a `{name}` segment matches exactly one non-empty segment. A template without braces is
         * therefore compared by equality.
         */
        internal fun matches(
            template: String,
            path: String,
        ): Boolean {
            val t = template.split('/')
            val p = path.split('/')
            return t.size == p.size &&
                t.indices.all { i ->
                    val seg = t[i]
                    if (seg.length > 2 && seg.startsWith("{") && seg.endsWith("}")) p[i].isNotEmpty() else seg == p[i]
                }
        }

        /**
         * A template matches a path when both have the same number of `/`-separated segments (an empty segment
         * counts) and each segment is equal (case-sensitive), except that a segment of exactly `{name}` matches one
         * non-blank request segment. No prefix or suffix matching.
         */
        internal fun matchesSegments(
            template: String,
            path: String,
        ): Boolean {
            val t = template.split('/')
            val p = path.split('/')
            return t.size == p.size &&
                t.indices.all { i ->
                    val seg = t[i]
                    if (seg.length > 2 && seg.startsWith("{") && seg.endsWith("}")) p[i].isNotBlank() else seg == p[i]
                }
        }

        val ENTRIES: List<Entry> =
            listOf(
                Entry("GET", "/v1/exceptions", "getExceptions", "exception.view", entityListRead = true),
                Entry("GET", "/v1/portfolio", "getPortfolio", "period-readiness.view", entityListRead = true),
                Entry(
                    "GET",
                    "/bff/entities/{entityRef}/rendition-evidence",
                    "getEntityRenditionEvidence",
                    "rendition-evidence.view",
                    entityPathVariable = "entityRef",
                ),
                Entry(
                    "GET",
                    "/bff/entities/{entityRef}/rendition-sample-checks/{checkId}/content",
                    "getRenditionSampleContent",
                    "rendition-evidence.view",
                    entityPathVariable = "entityRef",
                ),
                Entry(
                    "GET",
                    "/bff/document-search",
                    "searchDocuments",
                    "submission.view-status",
                    entityListRead = true,
                ),
                // the entity-scope decision of validation.override stays in the use case, so a caller needs both
                Entry("GET", "/bff/exceptions/{id}/override-preview", "getOverridePreview", "exception.view"),
                // the period-level preview (INV-REQ-943): no entity parameter, the entity scope stays in the use case
                Entry(
                    "GET",
                    "/bff/exceptions/{id}/period-override-preview",
                    "getPeriodOverridePreview",
                    "exception.view",
                ),
            )
    }
}
