package com.dynokore.gst.consoleBff.adapters.authz

import com.dynokore.gst.consoleBff.application.authz.ReadPermissions
import com.dynokore.gst.consoleBff.application.index.DocumentIndexReads
import com.dynokore.gst.consoleBff.application.index.DocumentSearchPage
import com.dynokore.gst.consoleBff.application.index.DocumentSearchScopes
import com.dynokore.gst.consoleBff.application.index.SearchDocuments
import com.dynokore.gst.consoleBff.application.index.SearchDocumentsQuery
import com.dynokore.gst.consoleBff.application.index.SearchDocumentsResult
import com.dynokore.gst.consoleBff.domain.index.DocumentSearchCriteria
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** INV-AC-29070: a search criterion with its own key reads only the entities allowed for it and the scope key. */
class ReplicaDocumentSearchScopeTest {
    private class MovableClock : Clock() {
        var now: Instant = Instant.parse("2026-11-28T10:00:00Z")
        var failing = false

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant {
            check(!failing) { "clock unavailable" }
            return now
        }
    }

    private val clock = MovableClock()
    private val tenant = TenantId.of("11111111-1111-1111-1111-111111111111")
    private val otherTenant = TenantId.of("22222222-2222-2222-2222-222222222222")

    /** The keys whose role lookup throws. */
    private val throwingKeys = mutableSetOf<String>()

    /** Each fixture role carries one permission key; the adapter sees keys only. */
    private val roles =
        OperationRoleMap { key ->
            check(key !in throwingKeys) { "role map unavailable" }
            mapOf("fixture-holder-of-$key" to CellAllowance.PERMITTED)
        }
    private val replica = AuthorityReplica(clock, roles)
    private var version = 0L

    private val reads = mutableListOf<Set<String>>()
    private val asks = mutableListOf<String>()

    private fun grant(
        entity: String,
        key: String,
        subject: AuthorityReplica = replica,
    ) = subject.accept(
        AuthorityChanged(
            tenant,
            PRINCIPAL,
            ++version,
            AuthorityRecord.RoleGrantRecord(
                "g-$entity-$key",
                RoleGrantState.ACTIVE,
                RoleGrant("fixture-holder-of-$key", GrantScope.ENTITY, entity, clock.now.minusSeconds(60)),
            ),
        ),
    )

    /** Status on E1 and E2, content on E1 only, acknowledgement on E2 only, nothing on E3. */
    private fun seed(subject: AuthorityReplica = replica) {
        grant("E1", STATUS, subject)
        grant("E2", STATUS, subject)
        grant("E1", CONTENT, subject)
        grant("E2", BY_ACK, subject)
        subject.onSnapshotComplete(version)
    }

    /** The feed head moves on and nothing is applied until the lag is beyond the bound. */
    private fun fallBehind(subject: AuthorityReplica) {
        subject.tracker.observeHead(version + 1)
        clock.now = clock.now.plus(subject.lagBound).plusSeconds(1)
    }

    private fun adapter(
        subject: AuthorityReplica = replica,
        permissions: ReadPermissions = CatalogueReadPermissions(),
    ) = ReplicaDocumentSearchScope(subject, permissions, clock, Duration.ofSeconds(1))

    private fun search(
        criteria: DocumentSearchCriteria,
        subject: AuthorityReplica = replica,
    ): SearchDocumentsResult {
        reads.clear()
        asks.clear()
        val scope = adapter(subject)
        val recordingScopes =
            DocumentSearchScopes { tenantId, principalId, key ->
                asks += key
                scope.entitiesAllowed(tenantId, principalId, key)
            }
        val index =
            object : DocumentIndexReads {
                override fun search(
                    tenantId: String,
                    entityRefs: Set<String>,
                    criteria: DocumentSearchCriteria,
                    limit: Int,
                    cursor: String?,
                ): DocumentSearchPage {
                    reads += entityRefs.toSet()
                    return DocumentSearchPage(emptyList(), "next")
                }
            }
        return SearchDocuments(scope, recordingScopes, index, maxLimit = 100, defaultLimit = 25)
            .search(SearchDocumentsQuery(tenant.toString(), PRINCIPAL, criteria))
    }

    private fun refused(
        criteria: DocumentSearchCriteria,
        subject: AuthorityReplica = replica,
    ) {
        search(criteria, subject) shouldBe SearchDocumentsResult.Forbidden
        reads shouldBe emptyList()
    }

    private fun emptyPageWithoutRead(criteria: DocumentSearchCriteria) {
        search(criteria) shouldBe SearchDocumentsResult.Found(DocumentSearchPage(emptyList(), null))
        reads shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29070 no criterion reads E1 and E2 and asks no criterion key`() {
        seed()
        search(DocumentSearchCriteria())
        reads shouldBe listOf(setOf("E1", "E2"))
        asks shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29070 a counterparty criterion reads E1 only and asks the content key once`() {
        seed()
        search(DocumentSearchCriteria(counterparty = "ACME"))
        reads shouldBe listOf(setOf("E1"))
        asks shouldBe listOf(CONTENT)
    }

    @Test
    fun `INV-AC-29070 an amount criterion reads E1 only and asks the content key once`() {
        seed()
        for (criteria in listOf(
            DocumentSearchCriteria(amountFrom = BigDecimal.ONE),
            DocumentSearchCriteria(amountTo = BigDecimal.TEN),
            DocumentSearchCriteria(counterparty = "A", amountFrom = BigDecimal.ONE, amountTo = BigDecimal.TEN),
        )) {
            search(criteria)
            reads shouldBe listOf(setOf("E1"))
            asks shouldBe listOf(CONTENT)
        }
    }

    @Test
    fun `INV-AC-29070 an acknowledgement criterion reads E2 only and asks its key once`() {
        seed()
        search(DocumentSearchCriteria(acknowledgementId = "ACK1"))
        reads shouldBe listOf(setOf("E2"))
        asks shouldBe listOf(BY_ACK)
    }

    @Test
    fun `INV-AC-29070 both kinds together give the empty page without a read and ask each key once`() {
        seed()
        emptyPageWithoutRead(
            DocumentSearchCriteria(counterparty = "A", amountTo = BigDecimal.TEN, acknowledgementId = "ACK1"),
        )
        asks.sorted() shouldBe listOf(CONTENT, BY_ACK)
    }

    @Test
    fun `INV-AC-29070 entityRef E2 with a counterparty gives the empty page without a read`() {
        seed()
        emptyPageWithoutRead(DocumentSearchCriteria(entityRef = "E2", counterparty = "A"))
        search(DocumentSearchCriteria(entityRef = "E1", counterparty = "A"))
        reads shouldBe listOf(setOf("E1"))
    }

    @Test
    fun `INV-AC-29070 a criterion key allowed outside the search scope adds no entity`() {
        seed()
        grant("E4", CONTENT)
        replica.onSnapshotComplete(version)
        search(DocumentSearchCriteria(counterparty = "A"))
        reads shouldBe listOf(setOf("E1"))
        emptyPageWithoutRead(DocumentSearchCriteria(entityRef = "E4", counterparty = "A"))
    }

    @Test
    fun `INV-AC-29070 a criterion key denied on every held entity is forbidden with no read`() {
        grant("E1", STATUS)
        grant("E2", STATUS)
        replica.onSnapshotComplete(version)
        refused(DocumentSearchCriteria(counterparty = "A"))
        asks shouldBe listOf(CONTENT)
        refused(DocumentSearchCriteria(amountFrom = BigDecimal.ONE))
        refused(DocumentSearchCriteria(acknowledgementId = "ACK1"))
        asks shouldBe listOf(BY_ACK)
    }

    @Test
    fun `INV-AC-29070 one criterion key allowed nowhere forbids a call with both kinds`() {
        grant("E1", STATUS)
        grant("E1", CONTENT)
        replica.onSnapshotComplete(version)
        refused(DocumentSearchCriteria(counterparty = "A", acknowledgementId = "ACK1"))
        asks.sorted() shouldBe listOf(CONTENT, BY_ACK)
    }

    @Test
    fun `INV-AC-29070 a degraded decision on the criterion key is forbidden with no read`() {
        // beyond the lag bound the other keys are answered by the fallback; the content key gets no answer
        val partly =
            AuthorityReplica(
                clock,
                roles,
                fallback =
                    ReplicaFallback { request, _ ->
                        if (request.action == CONTENT) {
                            FallbackResult.Unavailable
                        } else {
                            FallbackResult.Found(AuthorityVerdict(true))
                        }
                    },
            )
        seed(partly)
        fallBehind(partly)
        refused(DocumentSearchCriteria(counterparty = "A"), partly)
        search(DocumentSearchCriteria(), partly)
        reads shouldBe listOf(setOf("E1", "E2"))
    }

    @Test
    fun `INV-AC-29070 beyond the lag bound with no fallback no entity is allowed`() {
        seed()
        adapter().entitiesAllowed(tenant.toString(), PRINCIPAL, CONTENT) shouldBe setOf("E1")
        fallBehind(replica)
        val request = AuthorizationRequest(tenant, Principal(PRINCIPAL, PrincipalKind.HUMAN), "E1", CONTENT)
        val decision = replica.decide(request, Deadline.after(Duration.ofSeconds(1), clock))
        decision.source shouldBe DecisionSource.DEGRADED
        decision.allowed shouldBe false
        replica.heldEntities(tenant, PRINCIPAL) shouldBe setOf("E1", "E2")
        adapter().entitiesAllowed(tenant.toString(), PRINCIPAL, CONTENT) shouldBe emptySet()
        adapter().entitiesOf(tenant.toString(), PRINCIPAL) shouldBe emptySet()
        refused(DocumentSearchCriteria(counterparty = "A"))
        refused(DocumentSearchCriteria(acknowledgementId = "ACK1"))
    }

    @Test
    fun `INV-AC-29070 a decision that throws on the criterion key is forbidden with no read`() {
        seed()
        throwingKeys += CONTENT
        adapter().entitiesAllowed(tenant.toString(), PRINCIPAL, CONTENT) shouldBe emptySet()
        refused(DocumentSearchCriteria(counterparty = "A"))
        throwingKeys += BY_ACK
        refused(DocumentSearchCriteria(acknowledgementId = "ACK1"))
    }

    @Test
    fun `INV-AC-29070 held entities that throw give no entity`() {
        seed()
        clock.failing = true
        shouldThrow<IllegalStateException> { replica.heldEntities(tenant, PRINCIPAL) }
        adapter().entitiesAllowed(tenant.toString(), PRINCIPAL, CONTENT) shouldBe emptySet()
        adapter().entitiesOf(tenant.toString(), PRINCIPAL) shouldBe emptySet()
    }

    @Test
    fun `INV-AC-29070 a decision that throws after an allowed one gives no entity at all`() {
        var questions = 0
        val failing =
            AuthorityReplica(
                clock,
                OperationRoleMap { key ->
                    questions++
                    check(questions == 1) { "role map unavailable" }
                    roles.rolesFor(key)
                },
            )
        seed(failing)
        adapter(failing).entitiesAllowed(tenant.toString(), PRINCIPAL, STATUS) shouldBe emptySet()
        questions shouldBe 2
    }

    @Test
    fun `INV-AC-29070 entitiesAllowed keeps the held entities the replica allows for the asked key`() {
        seed()
        grant("E5", "fixture.other-key")
        replica.onSnapshotComplete(version)
        val scope = adapter()
        scope.entitiesAllowed(tenant.toString(), PRINCIPAL, STATUS) shouldBe setOf("E1", "E2")
        scope.entitiesAllowed(tenant.toString(), PRINCIPAL, CONTENT) shouldBe setOf("E1")
        scope.entitiesAllowed(tenant.toString(), PRINCIPAL, BY_ACK) shouldBe setOf("E2")
        scope.entitiesAllowed(tenant.toString(), "p2", STATUS) shouldBe emptySet()
        scope.entitiesAllowed(otherTenant.toString(), PRINCIPAL, STATUS) shouldBe emptySet()
    }

    @Test
    fun `INV-AC-29070 entitiesOf asks the key of the searchDocuments table entry`() {
        seed()
        grant("E5", CONTENT)
        replica.onSnapshotComplete(version)
        adapter().entitiesOf(tenant.toString(), PRINCIPAL) shouldBe setOf("E1", "E2")
        val routes = mutableListOf<Pair<String, String>>()
        val rekeyed =
            ReadPermissions { method, path ->
                routes += method to path
                BY_ACK
            }
        adapter(permissions = rekeyed).entitiesOf(tenant.toString(), PRINCIPAL) shouldBe setOf("E2")
        val entry = CatalogueReadPermissions.ENTRIES.single { it.operationId == "searchDocuments" }
        routes shouldBe listOf(entry.method to entry.pathTemplate)
    }

    @Test
    fun `INV-AC-29070 a missing table entry gives no entity`() {
        seed()
        val without =
            CatalogueReadPermissions(
                entries = CatalogueReadPermissions.ENTRIES.filterNot { it.operationId == "searchDocuments" },
            )
        adapter(permissions = without).entitiesOf(tenant.toString(), PRINCIPAL) shouldBe emptySet()
    }

    @Test
    fun `INV-AC-29070 a malformed tenant id gives no entity`() {
        seed()
        adapter().entitiesOf("not-a-tenant", PRINCIPAL) shouldBe emptySet()
        adapter().entitiesAllowed("not-a-tenant", PRINCIPAL, CONTENT) shouldBe emptySet()
    }

    private companion object {
        const val PRINCIPAL = "p1"
        const val STATUS = "submission.view-status"
        const val CONTENT = "doc.view.content"
        const val BY_ACK = "enquiry-lookup.by-acknowledgement"
    }
}
