package com.dynokore.gst.consoleBff.adapters.authz

import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import com.dynokore.gst.consoleBff.application.authz.ReadPermissions
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.PrincipalState
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** INV-AC-20309: a read is authorised by permission key through the authority replica; unmapped reads are refused. */
class ConsoleReadAuthorisationFilterTest {
    private class FixedClock : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.parse("2026-11-10T10:00:00Z")
    }

    private val clock = FixedClock()
    private val tenant = TenantId.of("11111111-1111-1111-1111-111111111111")
    private val roles =
        OperationRoleMap { key ->
            if (key ==
                "exception.view"
            ) {
                mapOf(FIXTURE_ROLE to CellAllowance.PERMITTED)
            } else {
                emptyMap()
            }
        }
    private val replica = AuthorityReplica(clock, roles)
    private val production = CatalogueReadPermissions()
    private val filter = ConsoleReadAuthorisationFilter(production, replica, clock)

    private class Outcome(
        val response: MockHttpServletResponse,
        val chain: MockFilterChain,
    ) {
        val called get() = chain.request != null
    }

    private fun run(
        method: String = "GET",
        uri: String = "/v1/exceptions",
        principal: String? = "p1",
        subject: ConsoleReadAuthorisationFilter = filter,
    ): Outcome {
        val request = MockHttpServletRequest(method, uri).apply { requestURI = uri }
        if (principal != null) {
            request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, principal)
            request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        subject.doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    private fun caughtUp() = replica.onSnapshotComplete(1)

    private fun grant(version: Long) =
        replica.accept(
            AuthorityChanged(
                tenant,
                "p1",
                version,
                AuthorityRecord.RoleGrantRecord(
                    "g1",
                    RoleGrantState.ACTIVE,
                    RoleGrant(FIXTURE_ROLE, GrantScope.TENANT, tenant.toString(), clock.instant().minusSeconds(60)),
                ),
            ),
        )

    private fun grantEntity(
        version: Long,
        entity: String,
        ref: String = "g-$entity",
    ) = replica.accept(
        AuthorityChanged(
            tenant,
            "p1",
            version,
            AuthorityRecord.RoleGrantRecord(
                ref,
                RoleGrantState.ACTIVE,
                RoleGrant(FIXTURE_ROLE, GrantScope.ENTITY, entity, clock.instant().minusSeconds(60)),
            ),
        ),
    )

    /** A fixture route that names an entity parameter; the production table has no such entry yet. */
    private val entityRoute =
        object : ReadPermissions {
            override fun keyFor(
                method: String,
                pathTemplate: String,
            ): String? = if (method == "GET" && pathTemplate == "/v1/fixture") "exception.view" else null

            override fun entityParameterFor(
                method: String,
                pathTemplate: String,
            ): String? = if (keyFor(method, pathTemplate) != null) "entity" else null
        }

    private fun runEntity(entityQuery: List<String>): Outcome {
        val request = MockHttpServletRequest("GET", "/v1/fixture").apply { requestURI = "/v1/fixture" }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p1")
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        entityQuery.forEach { request.addParameter("entity", it) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        ConsoleReadAuthorisationFilter(entityRoute, replica, clock).doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    private fun revoke(version: Long) =
        replica.accept(AuthorityChanged(tenant, "p1", version, AuthorityRecord.PrincipalRecord(PrincipalState.REVOKED)))

    @Test
    fun `INV-AC-20309 an allowed read passes and the chain is called once`() {
        caughtUp()
        grant(2)
        val out = run()
        out.response.status shouldBe 200
        out.called shouldBe true
        run(method = "HEAD").called shouldBe true
    }

    @Test
    fun `INV-AC-20309 a denied read is 403 and the chain is not called`() {
        caughtUp()
        val out = run()
        out.response.status shouldBe 403
        out.response.contentType shouldContain "application/problem+json"
        out.response.contentAsString shouldContain "SRT-004"
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 a read that passed before a revocation is refused on the next request`() {
        caughtUp()
        grant(2)
        run().called shouldBe true
        revoke(3)
        val out = run()
        out.response.status shouldBe 403
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 a replica beyond its lag bound never turns into an allow`() {
        val out = run()
        out.response.status shouldBe 403
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 a GET route with no permission key is refused and the chain is not called`() {
        caughtUp()
        grant(2)
        val unmapped = ConsoleReadAuthorisationFilter({ _, _ -> null }, replica, clock)
        val out = run(subject = unmapped)
        out.response.status shouldBe 403
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 a request without a principal is refused 401`() {
        caughtUp()
        grant(2)
        val out = run(principal = null)
        out.response.status shouldBe 401
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 CatalogueReadPermissions conforms to ReadPermissions`() {
        val p: ReadPermissions = CatalogueReadPermissions()
        p.keyFor("GET", "/v1/exceptions") shouldBe "exception.view"
    }

    @Test
    fun `INV-AC-20309 POST on the same path is not decided by this filter and is passed on`() {
        caughtUp()
        run(method = "POST").called shouldBe true
    }

    @Test
    fun `INV-AC-20309 a trailing segment and a near-miss path are unmapped and refused`() {
        caughtUp()
        grant(2)
        for (uri in listOf("/v1/exceptions/extra", "/v1/exception", "/v1/exceptions/", "/V1/exceptions")) {
            production.keyFor("GET", uri) shouldBe null
            val out = run(uri = uri)
            out.response.status shouldBe 403
            out.called shouldBe false
        }
        production.keyFor("POST", "/v1/exceptions") shouldBe null
    }

    @Test
    fun `INV-AC-20309 a refusal body contains no role name`() {
        caughtUp()
        val out = run()
        out.response.contentAsString shouldNotContain FIXTURE_ROLE
    }

    @Test
    fun `INV-AC-20309 a principal holding only an entity-scope grant of the key is refused on a tenant read`() {
        caughtUp()
        grantEntity(2, "e1")
        val unmarked =
            CatalogueReadPermissions(
                entries = CatalogueReadPermissions.ENTRIES.map { it.copy(entityListRead = false) },
            )
        val out = run(subject = ConsoleReadAuthorisationFilter(unmarked, replica, clock))
        out.response.status shouldBe 403
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-29110 the entity list reads of the production table are exactly this list`() {
        CatalogueReadPermissions.ENTRIES.filter { it.entityListRead }.map { it.operationId } shouldBe
            listOf("getExceptions", "getPortfolio", "searchDocuments")
    }

    @Test
    fun `INV-AC-20309 a tenant read beyond the lag bound is refused even when an access fallback would allow`() {
        // decideTenant never asks the fallback (AUTHORITY_UNAVAILABLE); decide with an invented entity ref would
        val allowing =
            AuthorityReplica(
                clock,
                roles,
                fallback = ReplicaFallback { _, _ -> FallbackResult.Found(AuthorityVerdict(true)) },
            )
        val out = run(subject = ConsoleReadAuthorisationFilter(production, allowing, clock))
        out.response.status shouldBe 403
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 the production getExceptions entry names no entity parameter`() {
        production.entityParameterFor("GET", "/v1/exceptions") shouldBe null
    }

    @Test
    fun `INV-AC-20309 an entity read is decided by decide with the ref of the request`() {
        caughtUp()
        grantEntity(2, "e1")
        runEntity(listOf("e1")).called shouldBe true
        // an entity-scope grant never satisfies decideTenant, so the allow above came from decide with the ref
        val other = runEntity(listOf("e2"))
        other.response.status shouldBe 403
        other.called shouldBe false
    }

    @Test
    fun `INV-AC-20309 an entity read with a missing, blank or repeated entity value is refused`() {
        caughtUp()
        grantEntity(2, "e1")
        for (values in listOf(emptyList(), listOf(""), listOf("e1", "e1"))) {
            val out = runEntity(values)
            out.response.status shouldBe 403
            out.called shouldBe false
        }
    }

    private val asked = mutableListOf<String>()
    private val domainReplica =
        AuthorityReplica(
            clock,
            OperationRoleMap { key ->
                asked += key
                if (key == "key.a") mapOf(FIXTURE_ROLE to CellAllowance.PERMITTED) else emptyMap()
            },
        )
    private val domainFilter =
        ConsoleReadAuthorisationFilter(
            CatalogueReadPermissions(
                domainEntries =
                    listOf(
                        CatalogueReadPermissions.DomainEntry(
                            "GET",
                            "/x/{id}/y",
                            "fixtureOp",
                            "d",
                            mapOf("a" to "key.a", "b" to "key.b"),
                        ),
                    ),
            ),
            domainReplica,
            clock,
        )

    private fun runDomain(
        uri: String,
        vararg query: Pair<String, String>,
    ): Outcome {
        val request = MockHttpServletRequest("GET", uri).apply { requestURI = uri }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p1")
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        query.forEach { request.addParameter(it.first, it.second) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        domainFilter.doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    private fun domainGranted() {
        domainReplica.onSnapshotComplete(1)
        domainReplica.accept(
            AuthorityChanged(
                tenant,
                "p1",
                2,
                AuthorityRecord.RoleGrantRecord(
                    "g1",
                    RoleGrantState.ACTIVE,
                    RoleGrant(FIXTURE_ROLE, GrantScope.TENANT, tenant.toString(), clock.instant().minusSeconds(60)),
                ),
            ),
        )
    }

    private fun refused(out: Outcome) {
        out.response.status shouldBe 403
        out.response.contentAsString shouldContain "SRT-004"
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-27033 the first domain value passes, the chain is called once and only its key is asked`() {
        domainGranted()
        val out = runDomain("/x/q1/y", "d" to "a")
        out.response.status shouldBe 200
        out.called shouldBe true
        asked shouldBe listOf("key.a")
    }

    @Test
    fun `INV-AC-27033 the second domain value is refused 403 SRT-004`() {
        domainGranted()
        refused(runDomain("/x/q1/y", "d" to "b"))
    }

    @Test
    fun `INV-AC-27033 an unlisted, case look-alike, missing, doubled or blank value is refused`() {
        domainGranted()
        refused(runDomain("/x/q1/y", "d" to "c"))
        refused(runDomain("/x/q1/y", "d" to "A"))
        refused(runDomain("/x/q1/y"))
        refused(runDomain("/x/q1/y", "d" to "a", "d" to "a"))
        refused(runDomain("/x/q1/y", "d" to ""))
        asked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27033 a path of another shape is refused`() {
        domainGranted()
        for (uri in listOf("/x//y", "/x/q1/z/y", "/x/q1/y/", "/x/q1", "/x/q1/z", "/w/q1/y")) {
            refused(runDomain(uri, "d" to "a"))
        }
        asked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27033 a template without braces still matches by equality`() {
        caughtUp()
        grant(2)
        run(uri = "/v1/exceptions").called shouldBe true
        refused(run(uri = "/v1/exceptions/"))
        CatalogueReadPermissions.DOMAIN_ENTRIES.map { it.pathTemplate } shouldBe
            listOf("/bff/configuration-bundles/{bundleId}/promotion-diff")
    }

    private val promoRoles =
        OperationRoleMap { key ->
            when (key) {
                "mapping-pack.author" -> mapOf(AUTHOR_ROLE to CellAllowance.PERMITTED)
                "entity-config.manage" -> mapOf(MANAGER_ROLE to CellAllowance.PERMITTED)
                "exception.view" -> mapOf(FIXTURE_ROLE to CellAllowance.PERMITTED)
                else -> emptyMap()
            }
        }
    private val promoReplica = AuthorityReplica(clock, promoRoles)
    private val promoFilter = ConsoleReadAuthorisationFilter(CatalogueReadPermissions(), promoReplica, clock)

    private fun promoGrants() {
        promoReplica.onSnapshotComplete(1)
        listOf("p-author" to AUTHOR_ROLE, "p-manager" to MANAGER_ROLE, "p-viewer" to FIXTURE_ROLE).forEachIndexed {
            i,
            (p, r),
            ->
            promoReplica.accept(
                AuthorityChanged(
                    tenant,
                    p,
                    2L + i,
                    AuthorityRecord.RoleGrantRecord(
                        "g-$p",
                        RoleGrantState.ACTIVE,
                        RoleGrant(r, GrantScope.TENANT, tenant.toString(), clock.instant().minusSeconds(60)),
                    ),
                ),
            )
        }
    }

    private fun promo(
        principal: String,
        vararg query: Pair<String, String>,
    ): Outcome {
        val uri = "/bff/configuration-bundles/b1/promotion-diff"
        val request = MockHttpServletRequest("GET", uri).apply { requestURI = uri }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, principal)
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        query.forEach { request.addParameter(it.first, it.second) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        promoFilter.doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    private fun passed(out: Outcome) {
        out.response.status shouldBe 200
        out.called shouldBe true
    }

    @Test
    fun `INV-AC-27035 the mapping-pack author passes for mapping-pack and is refused for identity-triple`() {
        promoGrants()
        passed(promo("p-author", "domain" to "mapping-pack"))
        refused(promo("p-author", "domain" to "identity-triple"))
    }

    @Test
    fun `INV-AC-27035 the entity-config manager passes for identity-triple and is refused for mapping-pack`() {
        promoGrants()
        passed(promo("p-manager", "domain" to "identity-triple"))
        refused(promo("p-manager", "domain" to "mapping-pack"))
    }

    @Test
    fun `INV-AC-27035 a domain outside the two and a missing domain are refused for both callers`() {
        promoGrants()
        for (p in listOf("p-author", "p-manager")) {
            refused(promo(p, "domain" to "other"))
            refused(promo(p))
        }
    }

    @Test
    fun `INV-AC-27035 a case look-alike, a plural look-alike and a blank domain are refused for both callers`() {
        promoGrants()
        for (p in listOf("p-author", "p-manager")) {
            refused(promo(p, "domain" to "Mapping-Pack"))
            refused(promo(p, "domain" to "mapping-packs"))
            refused(promo(p, "domain" to ""))
            refused(promo(p, "domain" to "  "))
        }
    }

    @Test
    fun `INV-AC-27035 an exception view holder reading the route is refused`() {
        promoGrants()
        for (d in listOf("mapping-pack", "identity-triple")) refused(promo("p-viewer", "domain" to d))
    }

    private companion object {
        const val FIXTURE_ROLE = "fixture-holder"
        const val AUTHOR_ROLE = "fixture-author"
        const val MANAGER_ROLE = "fixture-manager"
    }
}

/** INV-AC-27619: a route template with one path variable is matched by segment equality and decided per entity. */
class ConsoleReadAuthorisationEntityPathTest {
    private class FixedClock : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.parse("2026-11-10T10:00:00Z")
    }

    private class Outcome(
        val response: MockHttpServletResponse,
        val chain: MockFilterChain,
    ) {
        val called get() = chain.request != null
    }

    private val clock = FixedClock()
    private val tenant = TenantId.of("11111111-1111-1111-1111-111111111111")

    private fun refused(out: Outcome) {
        out.response.status shouldBe 403
        out.response.contentAsString shouldContain "SRT-004"
        out.called shouldBe false
    }

    private val evidenceAsked = mutableListOf<String>()
    private val evidenceReplica =
        AuthorityReplica(
            clock,
            OperationRoleMap { key ->
                evidenceAsked += key
                if (key == "key.evidence") mapOf(FIXTURE_ROLE to CellAllowance.PERMITTED) else emptyMap()
            },
        )
    private val evidenceFilter =
        ConsoleReadAuthorisationFilter(
            CatalogueReadPermissions(
                entries =
                    listOf(
                        CatalogueReadPermissions.Entry(
                            "GET",
                            "/bff/entities/{entityRef}/rendition-evidence",
                            "getEntityRenditionEvidence",
                            "key.evidence",
                            entityPathVariable = "entityRef",
                        ),
                    ),
            ),
            evidenceReplica,
            clock,
        )

    private fun evidenceGrant(entity: String) {
        evidenceReplica.onSnapshotComplete(1)
        evidenceReplica.accept(
            AuthorityChanged(
                tenant,
                "p1",
                2,
                AuthorityRecord.RoleGrantRecord(
                    "g-$entity",
                    RoleGrantState.ACTIVE,
                    RoleGrant(FIXTURE_ROLE, GrantScope.ENTITY, entity, clock.instant().minusSeconds(60)),
                ),
            ),
        )
    }

    private fun evidence(uri: String): Outcome {
        val request = MockHttpServletRequest("GET", uri).apply { requestURI = uri }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p1")
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        evidenceFilter.doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    @Test
    fun `INV-AC-27619 the templated route is decided at entity scope with the segment ref and passes if allowed`() {
        evidenceGrant("E1")
        val out = evidence("/bff/entities/E1/rendition-evidence")
        out.response.status shouldBe 200
        out.called shouldBe true
        evidenceAsked shouldBe listOf("key.evidence")
        // the grant is for E1 only, so the decision was taken with the segment and not at tenant scope
        refused(evidence("/bff/entities/E2/rendition-evidence"))
    }

    @Test
    fun `INV-AC-27619 a denied decision on the templated route gives 403`() {
        evidenceReplica.onSnapshotComplete(1)
        refused(evidence("/bff/entities/E1/rendition-evidence"))
        evidenceGrant("E9")
        refused(evidence("/bff/entities/E1/rendition-evidence"))
    }

    @Test
    fun `INV-AC-27619 a DEGRADED decision on the templated route gives 403 even with a grant for the entity`() {
        // never caught up: the replica is beyond its lag bound, so decide returns a degraded, non-allowing decision
        evidenceReplica.accept(
            AuthorityChanged(
                tenant,
                "p1",
                2,
                AuthorityRecord.RoleGrantRecord(
                    "g-E1",
                    RoleGrantState.ACTIVE,
                    RoleGrant(FIXTURE_ROLE, GrantScope.ENTITY, "E1", clock.instant().minusSeconds(60)),
                ),
            ),
        )
        refused(evidence("/bff/entities/E1/rendition-evidence"))
    }

    @Test
    fun `INV-AC-27619 a null decision (no entity ref for a matched variable) gives 403 and no replica call`() {
        evidenceGrant("E1")
        evidenceAsked.clear()
        val noRef =
            object : ReadPermissions {
                override fun keyFor(
                    method: String,
                    pathTemplate: String,
                ): String? = "key.evidence"

                override fun entityPathVariableFor(
                    method: String,
                    pathTemplate: String,
                ): String? = "entityRef"

                override fun entityRefFor(
                    method: String,
                    path: String,
                ): String? = null
            }
        val uri = "/bff/entities/E1/rendition-evidence"
        val request = MockHttpServletRequest("GET", uri).apply { requestURI = uri }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p1")
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        ConsoleReadAuthorisationFilter(noRef, evidenceReplica, clock).doFilter(request, response, chain)
        refused(Outcome(response, chain))
        evidenceAsked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27619 a blank entity segment gives no decision and 403`() {
        evidenceGrant("E1")
        evidenceAsked.clear()
        refused(evidence("/bff/entities/ /rendition-evidence"))
        evidenceAsked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27619 the table itself maps no key for a blank or empty entity segment`() {
        val table =
            CatalogueReadPermissions(
                entries =
                    listOf(
                        CatalogueReadPermissions.Entry(
                            "GET",
                            "/bff/entities/{entityRef}/rendition-evidence",
                            "getEntityRenditionEvidence",
                            "key.evidence",
                            entityPathVariable = "entityRef",
                        ),
                    ),
            )
        table.keyFor("GET", "/bff/entities/E1/rendition-evidence") shouldBe "key.evidence"
        table.entityRefFor("GET", "/bff/entities/E1/rendition-evidence") shouldBe "E1"
        for (segment in listOf("", " ", "\t")) {
            table.keyFor("GET", "/bff/entities/$segment/rendition-evidence") shouldBe null
            table.entityRefFor("GET", "/bff/entities/$segment/rendition-evidence") shouldBe null
        }
    }

    @Test
    fun `INV-AC-27619 the five look-alike paths and a prefix or case variant are refused without a replica call`() {
        evidenceGrant("E1")
        evidenceAsked.clear()
        val lookAlikes =
            listOf(
                "/bff/entities//rendition-evidence",
                "/bff/entities/E1/E2/rendition-evidence",
                "/bff/entities/E1/rendition-evidences",
                "/bff/entity/E1/rendition-evidence",
                "/v1/entities/E1/rendition-evidence",
                "/bff/entities/E1/rendition-evidence/x",
                "/bff/entities/E1/rendition-evidence/",
                "/BFF/entities/E1/rendition-evidence",
                "/bff/entities/E1/Rendition-Evidence",
            )
        for (uri in lookAlikes) refused(evidence(uri))
        evidenceAsked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27619 the entity path variable is exposed by the port and absent for the existing entries`() {
        val table = CatalogueReadPermissions()
        table.entityPathVariableFor("GET", "/v1/exceptions") shouldBe null
        table.entityPathVariableFor("GET", "/v1/portfolio") shouldBe null
        CatalogueReadPermissions.ENTRIES.map { it.pathTemplate } shouldBe
            listOf(
                "/v1/exceptions",
                "/v1/portfolio",
                "/bff/entities/{entityRef}/rendition-evidence",
                "/bff/entities/{entityRef}/rendition-sample-checks/{checkId}/content",
                "/bff/document-search",
                "/bff/exceptions/{id}/override-preview",
                "/bff/exceptions/{id}/period-override-preview",
            )
        table.entityPathVariableFor("GET", "/bff/entities/{entityRef}/rendition-evidence") shouldBe "entityRef"
    }

    private companion object {
        const val FIXTURE_ROLE = "fixture-holder"
    }
}

/** INV-AC-29068: the document search route is decided by the read filter with the production table. */
class ConsoleReadAuthorisationDocumentSearchTest {
    private class FixedClock : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.parse("2026-11-10T10:00:00Z")
    }

    private class Outcome(
        val response: MockHttpServletResponse,
        val chain: MockFilterChain,
    ) {
        val called get() = chain.request != null
    }

    private val clock = FixedClock()
    private val tenant = TenantId.of("11111111-1111-1111-1111-111111111111")
    private val asked = mutableListOf<String>()
    private val replica =
        AuthorityReplica(
            clock,
            OperationRoleMap { key ->
                asked += key
                mapOf((if (key == "submission.view-status") SEARCH_ROLE else OTHER_ROLE) to CellAllowance.PERMITTED)
            },
        ).apply { onSnapshotComplete(1) }
    private val filter = ConsoleReadAuthorisationFilter(CatalogueReadPermissions(), replica, clock)
    private var version = 1L

    private fun grant(
        scope: GrantScope,
        ref: String,
        role: String = SEARCH_ROLE,
        state: RoleGrantState = RoleGrantState.ACTIVE,
    ) = replica.accept(
        AuthorityChanged(
            tenant,
            "p1",
            ++version,
            AuthorityRecord.RoleGrantRecord(
                "g-$role-$ref",
                state,
                RoleGrant(role, scope, ref, clock.instant().minusSeconds(60)),
            ),
        ),
    )

    private fun search(
        method: String = "GET",
        uri: String = PATH,
        entityRefs: List<String> = emptyList(),
    ): Outcome {
        val request = MockHttpServletRequest(method, uri).apply { requestURI = uri }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p1")
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        entityRefs.forEach { request.addParameter("entityRef", it) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    /** No entityRef, the held one, one not held, a blank one and a repeated one: the filter reads none of them. */
    private val entityRefQueries =
        listOf(emptyList(), listOf("E1"), listOf("E9"), listOf(""), listOf("E1", "E9"))

    private fun passesWithAndWithoutEntityRef() {
        for (method in listOf("GET", "HEAD")) {
            for (refs in entityRefQueries) {
                val out = search(method, entityRefs = refs)
                out.response.status shouldBe 200
                out.called shouldBe true
            }
        }
        asked.toSet() shouldBe setOf("submission.view-status")
    }

    private fun refused(out: Outcome) {
        out.response.status shouldBe 403
        out.response.contentAsString shouldContain "SRT-004"
        out.called shouldBe false
    }

    private fun refusedWithAndWithoutEntityRef() {
        for (method in listOf("GET", "HEAD")) {
            for (refs in entityRefQueries) refused(search(method, entityRefs = refs))
        }
    }

    @Test
    fun `INV-AC-29068 a tenant-scope grant of a role listed for the key passes with and without entityRef`() {
        grant(GrantScope.TENANT, tenant.toString())
        passesWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 a grant of the key on one entity only passes with and without entityRef`() {
        grant(GrantScope.ENTITY, "E1")
        passesWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 no grant is refused`() {
        refusedWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 a tenant-scope grant of another key only is refused`() {
        grant(GrantScope.TENANT, tenant.toString(), OTHER_ROLE)
        refusedWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 an entity-scoped grant of another key only is refused`() {
        grant(GrantScope.ENTITY, "E1", OTHER_ROLE)
        refusedWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 a revoked tenant-scope grant is refused on the next read`() {
        grant(GrantScope.TENANT, tenant.toString())
        search().called shouldBe true
        grant(GrantScope.TENANT, tenant.toString(), state = RoleGrantState.REMOVED)
        refusedWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 a revoked entity-scoped grant is refused on the next read`() {
        grant(GrantScope.ENTITY, "E1")
        search().called shouldBe true
        grant(GrantScope.ENTITY, "E1", state = RoleGrantState.REMOVED)
        refusedWithAndWithoutEntityRef()
    }

    @Test
    fun `INV-AC-29068 the look-alike paths are refused even with a tenant-scope grant`() {
        grant(GrantScope.TENANT, tenant.toString())
        grant(GrantScope.ENTITY, "E1")
        asked.clear()
        for (uri in listOf("/bff/document-searches", "/bff/document-search/", "/bff/Document-Search")) {
            refused(search(uri = uri))
            refused(search(uri = uri, entityRefs = listOf("E1")))
        }
        asked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29068 the search entry cannot be constructed with an entity parameter or path variable`() {
        val e = CatalogueReadPermissions.ENTRIES.single { it.operationId == "searchDocuments" }
        shouldThrow<IllegalArgumentException> { e.copy(entityParameter = "entityRef") }
        shouldThrow<IllegalArgumentException> { e.copy(entityPathVariable = "entityRef") }
    }

    private companion object {
        const val PATH = "/bff/document-search"
        const val SEARCH_ROLE = "fixture-search-viewer"
        const val OTHER_ROLE = "fixture-other-holder"
    }
}

/** INV-AC-26979: the override preview route is decided by the read filter with the production table. */
class ConsoleReadAuthorisationOverridePreviewTest {
    private class FixedClock : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.parse("2026-11-10T10:00:00Z")
    }

    private class Outcome(
        val response: MockHttpServletResponse,
        val chain: MockFilterChain,
    ) {
        val called get() = chain.request != null
    }

    private val clock = FixedClock()
    private val tenant = TenantId.of("11111111-1111-1111-1111-111111111111")
    private val asked = mutableListOf<String>()
    private val replica =
        AuthorityReplica(
            clock,
            OperationRoleMap { key ->
                asked += key
                if (key == "exception.view") mapOf(FIXTURE_ROLE to CellAllowance.PERMITTED) else emptyMap()
            },
        ).apply { onSnapshotComplete(1) }
    private val production = CatalogueReadPermissions()

    private fun grant(
        scope: GrantScope,
        ref: String,
    ) = replica.accept(
        AuthorityChanged(
            tenant,
            "p1",
            2,
            AuthorityRecord.RoleGrantRecord(
                "g-$ref",
                RoleGrantState.ACTIVE,
                RoleGrant(FIXTURE_ROLE, scope, ref, clock.instant().minusSeconds(60)),
            ),
        ),
    )

    private fun run(
        method: String = "GET",
        uri: String = PATH,
        table: CatalogueReadPermissions = production,
    ): Outcome {
        val request = MockHttpServletRequest(method, uri).apply { requestURI = uri }
        request.setAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE, "p1")
        request.setAttribute(ConsoleSessionFilter.TENANT_ATTRIBUTE, tenant.toString())
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        ConsoleReadAuthorisationFilter(table, replica, clock).doFilter(request, response, chain)
        return Outcome(response, chain)
    }

    private fun refused(out: Outcome) {
        out.response.status shouldBe 403
        out.response.contentAsString shouldContain "SRT-004"
        out.called shouldBe false
    }

    @Test
    fun `INV-AC-26979 the override preview route is allowed by a tenant-scope grant of exception view`() {
        grant(GrantScope.TENANT, tenant.toString())
        for (method in listOf("GET", "HEAD")) {
            val out = run(method = method)
            out.response.status shouldBe 200
            out.called shouldBe true
        }
        asked.toSet() shouldBe setOf("exception.view")
    }

    @Test
    fun `INV-AC-26979 the override preview route is denied without a grant and with an entity-scope grant only`() {
        refused(run())
        // an entity-scope grant never satisfies decideTenant, and the entry names no entity
        grant(GrantScope.ENTITY, "e1")
        refused(run())
    }

    @Test
    fun `INV-AC-26979 the override preview look-alike paths are refused 403 without calling the chain`() {
        grant(GrantScope.TENANT, tenant.toString())
        for (uri in LOOK_ALIKES) {
            production.keyFor("GET", uri) shouldBe null
            refused(run(uri = uri))
        }
        asked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-26979 a request that two entries match is refused 403 without calling the chain`() {
        grant(GrantScope.TENANT, tenant.toString())
        val entry = CatalogueReadPermissions.ENTRIES.single { it.operationId == "getOverridePreview" }
        val ambiguous =
            CatalogueReadPermissions(
                entries =
                    CatalogueReadPermissions.ENTRIES +
                        entry.copy(pathTemplate = "/bff/exceptions/{other}/override-preview"),
            )
        refused(run(table = ambiguous))
    }

    @Test
    fun `INV-AC-26979 POST on the preview path is passed on by the filter`() {
        run(method = "POST").called shouldBe true
        asked shouldBe emptyList()
    }

    private companion object {
        const val FIXTURE_ROLE = "fixture-holder"
        const val PATH = "/bff/exceptions/3fa85f64-5717-4562-b3fc-2c963f66afa6/override-preview"
        val LOOK_ALIKES =
            listOf(
                "/bff/exceptions//override-preview",
                "/bff/exceptions/a/b/override-preview",
                "/bff/exceptions/override-preview",
                "/bff/exceptions/x/override-preview/",
                "/bff/exceptions/x/Override-Preview",
                "/bff/exceptions/x/override",
                "/bff/exception/x/override-preview",
                "/v1/exceptions/x/override-preview",
            )
    }
}
