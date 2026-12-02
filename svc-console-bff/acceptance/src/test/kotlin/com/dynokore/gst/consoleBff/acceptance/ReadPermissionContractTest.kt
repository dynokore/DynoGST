package com.dynokore.gst.consoleBff.acceptance

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.consoleBff.adapters.authz.CatalogueReadPermissions
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File

/** INV-AC-20321: the read-permission table covers every GET operation of the pinned contract (OWASP ASVS V4.1.1). */
@Suppress("LargeClass") // CS-03: INV-T-27717 keeps its case in the one declared test file
class ReadPermissionContractTest {
    private data class Op(
        val operationId: String,
        val path: String,
    )

    private val openapi = File(File(System.getProperty("gst.contract.dir")), "openapi.yaml").readText()

    /** The GET operations of an OpenAPI text by operationId. */
    private fun getOperations(spec: String): List<Op> {
        val paths = (Yaml().load<Map<String, Any?>>(spec)["paths"] as? Map<*, *>).orEmpty()
        return paths.entries.flatMap { (path, item) ->
            (item as? Map<*, *>)
                .orEmpty()
                .entries
                .filter { (it.key as? String)?.lowercase() == "get" }
                .mapNotNull {
                    ((it.value as? Map<*, *>)?.get("operationId") as? String)?.let { id ->
                        Op(id, path as String)
                    }
                }
        }
    }

    private fun allKeys(): Set<String> = DeploymentForm.entries.flatMap { OperationRoles.keys(it) }.toSet()

    /** Every offence of the criterion, each naming the offender; empty when the table covers the contract. */
    private fun findings(
        contract: List<Op>,
        table: List<CatalogueReadPermissions.Entry>,
        domainTable: List<CatalogueReadPermissions.DomainEntry>,
        unmapped: Set<String>,
        keys: Set<String>,
    ): List<String> {
        val out = mutableListOf<String>()
        val contractIds = contract.map { it.operationId }.toSet()
        val tableIds = (table.map { it.operationId } + domainTable.map { it.operationId }).toSet()
        (contractIds - tableIds - unmapped).sorted().forEach {
            out +=
                "GET operation not in the table or the unmapped list: $it"
        }
        (tableIds - contractIds).sorted().forEach { out += "table entry is not a GET operation of the contract: $it" }
        (unmapped - contractIds).sorted().forEach {
            out += "unmapped entry is not a GET operation of the contract: $it"
        }
        (unmapped.intersect(tableIds)).sorted().forEach { out += "operation both in the table and unmapped: $it" }
        table.forEach { e ->
            val op = contract.firstOrNull { it.operationId == e.operationId }
            if (op != null && (e.method != "GET" || e.pathTemplate != op.path)) {
                out += "table entry ${e.operationId} is ${e.method} ${e.pathTemplate}, contract has GET ${op.path}"
            }
            if (e.permissionKey !in
                keys
            ) {
                out += "table key of ${e.operationId} is not listed by the generated map: ${e.permissionKey}"
            }
        }
        out += domainFindings(contract, domainTable, keys)
        return out
    }

    /** The offences of the domain-keyed entries: route, and every key of every domain against the generated map. */
    private fun domainFindings(
        contract: List<Op>,
        domainTable: List<CatalogueReadPermissions.DomainEntry>,
        keys: Set<String>,
    ): List<String> {
        val out = mutableListOf<String>()
        domainTable.forEach { e ->
            val op = contract.firstOrNull { it.operationId == e.operationId }
            if (op != null && (e.method != "GET" || e.pathTemplate != op.path)) {
                out += "domain entry ${e.operationId} is ${e.method} ${e.pathTemplate}, contract has GET ${op.path}"
            }
            e.keysByDomain.forEach { (domain, key) ->
                if (key !in keys) {
                    out += "domain key of ${e.operationId} for $domain is not listed by the generated map: $key"
                }
            }
        }
        return out
    }

    private fun real() =
        findings(getOperations(openapi), CatalogueReadPermissions.ENTRIES, DOMAINS, EXPECTED_UNMAPPED, allKeys())

    @Test
    fun `INV-AC-20321 the table covers every GET operation of the pinned contract with listed keys`() {
        val offences = real()
        check(offences.isEmpty()) { offences.joinToString("; ") }
        check(getOperations(openapi).isNotEmpty()) { "the pinned contract lists no GET operation" }
    }

    @Test
    fun `INV-AC-20321 a contract GET operation absent from the table and the unmapped list fails`() {
        val extra =
            openapi.replaceFirst(
                "paths:",
                "paths:\n  /v1/probe:\n    get:\n      operationId: probeOperation\n" +
                    "      responses:\n        '200':\n          description: ok",
            )
        val offences =
            findings(getOperations(extra), CatalogueReadPermissions.ENTRIES, DOMAINS, EXPECTED_UNMAPPED, allKeys())
        check(offences == listOf("GET operation not in the table or the unmapped list: probeOperation")) { "$offences" }
    }

    @Test
    fun `INV-AC-20321 a table entry that is not a GET operation of the contract fails`() {
        val post = CatalogueReadPermissions.Entry("GET", "/v1/exceptions", "overrideException", "exception.view")
        val offences =
            findings(
                getOperations(openapi),
                CatalogueReadPermissions.ENTRIES + post,
                DOMAINS,
                EXPECTED_UNMAPPED,
                allKeys(),
            )
        check(offences.any { it.contains("not a GET operation of the contract: overrideException") }) { "$offences" }
    }

    @Test
    fun `INV-AC-20321 a path template different from the contract fails`() {
        val moved = CatalogueReadPermissions.ENTRIES.map { it.copy(pathTemplate = it.pathTemplate + "/") }
        val offences = findings(getOperations(openapi), moved, DOMAINS, EXPECTED_UNMAPPED, allKeys())
        check(offences.any { it.contains("contract has GET") }) { "$offences" }
    }

    @Test
    fun `INV-AC-20321 a key one character off or absent from the generated map fails`() {
        val off = CatalogueReadPermissions.ENTRIES.map { it.copy(permissionKey = it.permissionKey + "s") }
        val offences = findings(getOperations(openapi), off, DOMAINS, EXPECTED_UNMAPPED, allKeys())
        check(offences.any { it.contains("exception.views") }) { "$offences" }
    }

    @Test
    fun `INV-AC-26281 GET v1 portfolio maps to period-readiness view and is no longer unmapped`() {
        val portfolio =
            CatalogueReadPermissions.ENTRIES.filter {
                it.operationId == "getPortfolio" || it.pathTemplate == "/v1/portfolio"
            }
        check(portfolio.size == 1) { "expected exactly one portfolio entry: $portfolio" }
        val e = portfolio.single()
        check(e.method == "GET") { "method: ${e.method}" }
        check(e.pathTemplate == "/v1/portfolio") { "path template: ${e.pathTemplate}" }
        check(e.operationId == "getPortfolio") { "operation id: ${e.operationId}" }
        check(e.permissionKey == "period-readiness.view") { "key: ${e.permissionKey}" }
        check("period-readiness.view" in allKeys()) { "key not in the generated map of the pinned catalogue" }
        check("getPortfolio" !in EXPECTED_UNMAPPED) { "getPortfolio is still listed as unmapped" }
    }

    @Test
    fun `INV-AC-27035 the real table decides previewConfigurationPromotion by domain and the contract passes`() {
        check("previewConfigurationPromotion" !in EXPECTED_UNMAPPED) { "still listed as unmapped" }
        val e = DOMAINS.single { it.operationId == "previewConfigurationPromotion" }
        check(e.method == "GET") { "method: ${e.method}" }
        check(e.pathTemplate == "/bff/configuration-bundles/{bundleId}/promotion-diff") { "path: ${e.pathTemplate}" }
        check(e.domainParameter == "domain") { "parameter: ${e.domainParameter}" }
        check(
            e.keysByDomain ==
                mapOf("mapping-pack" to "mapping-pack.author", "identity-triple" to "entity-config.manage"),
        ) { "keys: ${e.keysByDomain}" }
        check(
            CatalogueReadPermissions.ENTRIES.none {
                it.operationId == e.operationId ||
                    it.pathTemplate == e.pathTemplate
            },
        ) {
            "the route is also in ENTRIES"
        }
        val offences = real()
        check(offences.isEmpty()) { offences.joinToString("; ") }
    }

    @Test
    fun `INV-AC-27035 a domain key one character off the generated map fails by naming that key`() {
        val off =
            DOMAINS.map { e ->
                e.copy(keysByDomain = e.keysByDomain + ("identity-triple" to "entity-config.manages"))
            }
        val offences =
            findings(getOperations(openapi), CatalogueReadPermissions.ENTRIES, off, EXPECTED_UNMAPPED, allKeys())
        check(offences.any { it.contains("entity-config.manages") }) { "$offences" }
        check(offences.size == 1) { "$offences" }
    }

    @Test
    fun `INV-AC-27605 the pinned contract and catalogue hold the route and its key`() {
        check("getEntityRenditionEvidence" !in EXPECTED_UNMAPPED) { "still listed as unmapped" }
        val e = CatalogueReadPermissions.ENTRIES.single { it.operationId == "getEntityRenditionEvidence" }
        check(e.method == "GET") { "method: ${e.method}" }
        check(e.pathTemplate == "/bff/entities/{entityRef}/rendition-evidence") { "path: ${e.pathTemplate}" }
        check(e.permissionKey == "rendition-evidence.view") { "key: ${e.permissionKey}" }
        check(e.entityPathVariable == "entityRef") { "entity variable: ${e.entityPathVariable}" }
        check("rendition-evidence.view" in allKeys()) { "key not in the generated map of the pinned catalogue" }
        check(real().isEmpty()) { "${real()}" }
        val others = CatalogueReadPermissions.ENTRIES.filter { it.operationId != "getEntityRenditionEvidence" }
        check(findings(getOperations(openapi), others, DOMAINS, EXPECTED_UNMAPPED, allKeys()).isNotEmpty()) {
            "entry removed went unnoticed"
        }
        val variants =
            listOf(
                e.copy(permissionKey = "rendition-evidence.view "),
                e.copy(permissionKey = "rendition-evidences.view"),
                e.copy(pathTemplate = "/bff/entities/{entityRef}/rendition-evidences"),
            )
        for (v in variants) {
            val table = others + v
            check(findings(getOperations(openapi), table, DOMAINS, EXPECTED_UNMAPPED, allKeys()).isNotEmpty()) {
                "variant passed: $v"
            }
        }
    }

    @Test
    fun `INV-AC-27783 the route of getRenditionSampleContent is mapped to its key at entity scope`() {
        val template = "/bff/entities/{entityRef}/rendition-sample-checks/{checkId}/content"
        check("getRenditionSampleContent" !in EXPECTED_UNMAPPED) { "listed as unmapped" }
        val e = CatalogueReadPermissions.ENTRIES.single { it.operationId == "getRenditionSampleContent" }
        check(
            e ==
                CatalogueReadPermissions.Entry(
                    "GET",
                    template,
                    "getRenditionSampleContent",
                    "rendition-evidence.view",
                    entityPathVariable = "entityRef",
                ),
        ) { "entry: $e" }
        check(real().isEmpty()) { "${real()}" }
        check(ask("keyFor", "GET", template) == "rendition-evidence.view") { "key of the template" }
        check(ask("entityPathVariableFor", "GET", template) == "entityRef") { "entity variable" }
        check(ask("entityParameterFor", "GET", template) == null) { "a query parameter names the entity" }
        check(ask("admitsAnyEntityFor", "GET", template) == false) { "admits any entity" }
        val path = "/bff/entities/ENT-0001/rendition-sample-checks/chk-0001/content"
        check(ask("keyFor", "GET", path) == "rendition-evidence.view") { "key of a path" }
        check(ask("entityRefFor", "GET", path) == "ENT-0001") { "entity of a path" }
        for (other in listOf(template.removeSuffix("/content"), "$template/")) {
            check(ask("keyFor", "GET", other) == null) { "mapped: $other" }
            check(ask("entityRefFor", "GET", other) == null) { "entity taken: $other" }
        }
        check(ask("keyFor", "POST", template) == null) { "mapped for POST" }
    }

    @Test
    fun `INV-AC-29068 searchDocuments is one marked entry of its key naming no entity and is not unmapped`() {
        val template = "/bff/document-search"
        val e =
            CatalogueReadPermissions.ENTRIES
                .single { it.operationId == "searchDocuments" || it.pathTemplate == template }
        check(
            e ==
                CatalogueReadPermissions.Entry(
                    "GET",
                    template,
                    "searchDocuments",
                    "submission.view-status",
                    entityListRead = true,
                ),
        ) { "entry: $e" }
        check(DOMAINS.none { it.operationId == e.operationId || it.pathTemplate == template }) { "also domain-keyed" }
        check("searchDocuments" !in EXPECTED_UNMAPPED) { "searchDocuments is still listed as unmapped" }
        check(Op("searchDocuments", template) in getOperations(openapi)) { "not in the pinned contract" }
        check("submission.view-status" in allKeys()) { "key not in the generated map of the pinned catalogue" }
        check(real().isEmpty()) { "${real()}" }
        check(ask("keyFor", "GET", template) == "submission.view-status") { "key of the route" }
        check(ask("admitsAnyEntityFor", "GET", template) == true) { "not an entity list read" }
        check(ask("entityParameterFor", "GET", template) == null) { "a query parameter names the entity" }
        check(ask("entityPathVariableFor", "GET", template) == null) { "a path variable names the entity" }
        check(ask("entityRefFor", "GET", template) == null) { "an entity is taken from the path" }
    }

    @Test
    fun `INV-AC-29068 the contract check fails on the search entry removed, misspelled or left unmapped`() {
        val e = CatalogueReadPermissions.ENTRIES.single { it.operationId == "searchDocuments" }
        val others = CatalogueReadPermissions.ENTRIES.filter { it != e }

        fun offences(
            table: List<CatalogueReadPermissions.Entry>,
            unmapped: Set<String> = EXPECTED_UNMAPPED,
        ) = findings(getOperations(openapi), table, DOMAINS, unmapped, allKeys())
        val removed = offences(others)
        check(removed == listOf("GET operation not in the table or the unmapped list: searchDocuments")) { "$removed" }
        val misspelled = offences(others + e.copy(permissionKey = "submission.view-statuss"))
        check(
            misspelled ==
                listOf("table key of searchDocuments is not listed by the generated map: submission.view-statuss"),
        ) { "$misspelled" }
        val both = offences(CatalogueReadPermissions.ENTRIES, EXPECTED_UNMAPPED + "searchDocuments")
        check(both == listOf("operation both in the table and unmapped: searchDocuments")) { "$both" }
    }

    /**
     * One lookup in the real table. It is called by reflection: the table implements a port of the application module,
     * which is not on the compile classpath of this module.
     */
    private fun ask(
        lookup: String,
        method: String,
        path: String,
    ): Any? =
        CatalogueReadPermissions::class.java
            .getMethod(lookup, String::class.java, String::class.java)
            .invoke(CatalogueReadPermissions::class.java.getConstructor().newInstance(), method, path)

    @Test
    fun `INV-AC-27783 the contract check fails on the sample content entry removed or changed`() {
        val e = CatalogueReadPermissions.ENTRIES.single { it.operationId == "getRenditionSampleContent" }
        val others = CatalogueReadPermissions.ENTRIES.filter { it != e }
        val removed = findings(getOperations(openapi), others, DOMAINS, EXPECTED_UNMAPPED, allKeys())
        check(removed == listOf("GET operation not in the table or the unmapped list: getRenditionSampleContent")) {
            "$removed"
        }
        val variants =
            listOf(
                e.copy(permissionKey = "rendition-evidence.view "),
                e.copy(permissionKey = "rendition-evidence.views"),
                e.copy(pathTemplate = e.pathTemplate.removeSuffix("/content")),
                e.copy(pathTemplate = e.pathTemplate + "/"),
            )
        for (v in variants) {
            val offences = findings(getOperations(openapi), others + v, DOMAINS, EXPECTED_UNMAPPED, allKeys())
            check(offences.size == 1 && "getRenditionSampleContent" in offences.single()) { "$v: $offences" }
        }
    }

    /** Every table entry whose contract operation has no `x-operation.permission` equal to the entry key. */
    private fun permissionFindings(
        spec: String,
        table: List<CatalogueReadPermissions.Entry>,
    ): List<String> {
        val paths = (Yaml().load<Map<String, Any?>>(spec)["paths"] as? Map<*, *>).orEmpty()
        val operations =
            paths.values
                .flatMap { (it as? Map<*, *>).orEmpty().values }
                .filterIsInstance<Map<*, *>>()
                .filter { it["operationId"] is String }
        return table.mapNotNull { e ->
            val operation = operations.singleOrNull { it["operationId"] == e.operationId }
            val block = operation?.get("x-operation")
            if (e.operationId in NO_X_OPERATION_YET) {
                if (operation != null && block == null) {
                    null
                } else {
                    "${e.operationId} is in NO_X_OPERATION_YET and must have no x-operation: remove from the staged set"
                }
            } else {
                val permission = (block as? Map<*, *>)?.get("permission")
                if (permission == e.permissionKey) {
                    null
                } else {
                    "x-operation.permission of ${e.operationId} is $permission, the table key is ${e.permissionKey}"
                }
            }
        }
    }

    @Test
    fun `INV-AC-26979 every table key equals the x-operation permission of its operation in the pinned contract`() {
        check(CatalogueReadPermissions.ENTRIES.isNotEmpty()) { "the table is empty" }
        val offences = permissionFindings(openapi, CatalogueReadPermissions.ENTRIES)
        check(offences.isEmpty()) { offences.joinToString("; ") }
    }

    @Test
    fun `INV-AC-26979 a changed key, a missing x-operation and a missing permission fail the comparison`() {
        val e = CatalogueReadPermissions.ENTRIES.single { it.operationId == "getOverridePreview" }
        for (key in listOf("exception.views", "validation.override", "Exception.view", "exception.view ", "")) {
            val offences = permissionFindings(openapi, listOf(e.copy(permissionKey = key)))
            check(offences.size == 1) { "key '$key' passed: $offences" }
        }
        val operation = "paths:\n  /p:\n    get:\n      operationId: getOverridePreview\n"
        for (spec in listOf(
            operation,
            "$operation      x-operation:\n        kind: PERMISSION\n",
            "paths: {}\n",
        )) {
            check(permissionFindings(spec, listOf(e)).size == 1) { "passed: $spec" }
        }
    }

    @Test
    fun `INV-AC-26979 getOverridePreview is one entry of exception view and is no longer unmapped`() {
        val template = "/bff/exceptions/{id}/override-preview"
        val e =
            CatalogueReadPermissions.ENTRIES
                .single { it.operationId == "getOverridePreview" || it.pathTemplate == template }
        check(e == CatalogueReadPermissions.Entry("GET", template, "getOverridePreview", "exception.view")) {
            "entry: $e"
        }
        check(EXPECTED_UNMAPPED == setOf("getExceptionDecisionTrace", "compareDocumentVersions")) {
            "unmapped: $EXPECTED_UNMAPPED"
        }
        check(real().isEmpty()) { "${real()}" }
    }

    @Test
    fun `INV-AC-27713 the period override preview entry is in the table with the contract path and key`() {
        val template = "/bff/exceptions/{id}/period-override-preview"
        val expected = CatalogueReadPermissions.Entry("GET", template, "getPeriodOverridePreview", "exception.view")
        val e = CatalogueReadPermissions.ENTRIES.singleOrNull { it.operationId == "getPeriodOverridePreview" }
        check(e == expected) { "entry: $e" }
        check("getPeriodOverridePreview" !in EXPECTED_UNMAPPED) { "unmapped: $EXPECTED_UNMAPPED" }
        val contract = getOperations(openapi).single { it.operationId == "getPeriodOverridePreview" }
        check(contract.path == template) { "contract path: ${contract.path}" }
        check(permissionFindings(openapi, listOf(e)).isEmpty()) { "key differs from x-operation.permission" }
        check(real().isEmpty()) { "${real()}" }
        // fail-closed: a missing entry, a moved path and a changed key each fail
        val without = CatalogueReadPermissions.ENTRIES.filter { it.operationId != "getPeriodOverridePreview" }
        check(findings(getOperations(openapi), without, DOMAINS, EXPECTED_UNMAPPED, allKeys()).isNotEmpty()) {
            "a missing entry passed"
        }
        val moved = listOf(e.copy(pathTemplate = "$template-s"), e.copy(pathTemplate = "/bff/exceptions/{id}/x"))
        for (m in moved) {
            val offences =
                findings(getOperations(openapi), without + m, DOMAINS, EXPECTED_UNMAPPED, allKeys())
            check(offences.any { "contract has GET $template" in it }) { "moved path passed: $offences" }
        }
        for (key in listOf("exception.views", "validation.override", "Exception.view", "")) {
            check(permissionFindings(openapi, listOf(e.copy(permissionKey = key))).size == 1) { "key '$key' passed" }
        }
    }

    @Test
    fun `INV-AC-26979 the staged set is exactly three and fails when one gains an x-operation or a fourth lacks one`() {
        check(NO_X_OPERATION_YET == setOf("searchDocuments", "getEntityRenditionEvidence", "getRenditionSampleContent"))
        val entries = CatalogueReadPermissions.ENTRIES
        for (id in NO_X_OPERATION_YET) {
            val e = entries.single { it.operationId == id }
            val spec =
                "paths:\n  /p:\n    get:\n      operationId: $id\n" +
                    "      x-operation:\n        permission: ${e.permissionKey}\n"
            val offences = permissionFindings(spec, listOf(e))
            check(offences.size == 1 && "remove from the staged set" in offences.single()) { "$id: $offences" }
        }
        val fourth = CatalogueReadPermissions.Entry("GET", "/p", "getOverridePreview", "exception.view")
        val bare = "paths:\n  /p:\n    get:\n      operationId: getOverridePreview\n"
        check(permissionFindings(bare, listOf(fourth)).size == 1) { "a fourth entry without x-operation passed" }
        val lookAlike = CatalogueReadPermissions.Entry("GET", "/p", "searchDocument", "submission.view-status")
        check(permissionFindings("paths: {}\n", listOf(lookAlike)).size == 1) { "look-alike passed" }
    }

    private companion object {
        /** Staged (INV-T-31240 adds the blocks, INV-T-31242 raises the pin and deletes this set). */
        val NO_X_OPERATION_YET: Set<String> =
            setOf("searchDocuments", "getEntityRenditionEvidence", "getRenditionSampleContent")

        val DOMAINS: List<CatalogueReadPermissions.DomainEntry> = CatalogueReadPermissions.DOMAIN_ENTRIES

        /** GET operations of the contract that have no permission decision yet (the filter refuses their routes). */
        val EXPECTED_UNMAPPED: Set<String> =
            setOf(
                "getExceptionDecisionTrace",
                "compareDocumentVersions",
            )
    }
}
