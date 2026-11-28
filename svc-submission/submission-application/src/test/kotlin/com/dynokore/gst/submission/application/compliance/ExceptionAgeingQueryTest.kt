package com.dynokore.gst.submission.application.compliance

import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.DecisionReason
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
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ExceptionAgeingQueryTest {
    private companion object {
        const val KEY = "exception-ageing.view"

        /** The holder of the fake role map; a stand-in, not a catalogue role. */
        const val FAKE_HOLDER = "fake-holder"
    }

    private val clock = Clock.fixed(Instant.parse("2026-11-28T00:00:00Z"), ZoneOffset.UTC)
    private val deadline = Deadline.after(Duration.ofSeconds(5), clock)
    private val tenantA = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000a"))
    private val tenantB = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000b"))
    private val caller = Principal("caller", PrincipalKind.HUMAN)

    /** The permission keys the replica asked the role map about, in order. */
    private val keysAsked = mutableListOf<String>()

    /** The requests the cold replica sent on, in order. */
    private val requestsAsked = mutableListOf<AuthorizationRequest>()

    private val roles =
        OperationRoleMap { key ->
            keysAsked += key
            if (key == KEY) mapOf(FAKE_HOLDER to CellAllowance.PERMITTED) else emptyMap()
        }

    /** A replica with no version received: an entity read is answered by [answer] and recorded. */
    private fun coldReplica(answer: FallbackResult<AuthorityVerdict>): AuthorityReplica {
        val fallback =
            ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { request, _ ->
                requestsAsked += request
                answer
            }
        return AuthorityReplica(clock, roles, fallback = fallback)
    }

    private fun answerOf(allowed: Boolean) = FallbackResult.Found(AuthorityVerdict(allowed))

    /** A current replica; with [grantIn] the caller holds a tenant-wide grant of the fake role in that tenant. */
    private fun warmReplica(grantIn: TenantId?) =
        AuthorityReplica(clock, roles).also {
            it.onSnapshotComplete(0)
            if (grantIn != null) {
                val grant =
                    RoleGrant(FAKE_HOLDER, GrantScope.TENANT, grantIn.toString(), clock.instant().minusSeconds(60))
                val record = AuthorityRecord.RoleGrantRecord("g1", RoleGrantState.ACTIVE, grant)
                it.accept(AuthorityChanged(grantIn, caller.id, 1, record))
            }
        }

    private class FakeSource(
        private val pages: Map<TenantId, OpenExceptionPage>,
    ) : ExceptionAgeingSource {
        val calls = mutableListOf<Pair<TenantId, ExceptionAgeingCriteria>>()

        override fun page(
            tenant: TenantId,
            criteria: ExceptionAgeingCriteria,
        ): OpenExceptionPage {
            calls += tenant to criteria
            return pages.getValue(tenant)
        }
    }

    private class FakeOwners : ErrorCodeOwners {
        val asked = mutableListOf<String>()

        override fun ownerOf(code: String): String {
            asked += code
            return mapOf("SUB-015" to "owner-one", "SUB-016" to "owner-two", "OTH-001" to "owner-other")
                .getValue(code)
        }
    }

    private fun group(
        code: String,
        entity: String,
        count: Int,
    ) = OpenExceptionGroup(
        code,
        entity,
        "2026Q1",
        count,
        Instant.parse("2026-03-01T08:00:00Z"),
        listOf(AgeBand("band-a", count - 1), AgeBand("band-b", 1)),
    )

    private fun bucket(
        code: String,
        owner: String,
        entity: String,
        count: Int,
    ) = ExceptionAgeingBucket(
        code,
        owner,
        entity,
        "2026Q1",
        count,
        Instant.parse("2026-03-01T08:00:00Z"),
        listOf(AgeBand("band-a", count - 1), AgeBand("band-b", 1)),
    )

    private val source =
        FakeSource(
            mapOf(
                tenantA to
                    OpenExceptionPage(
                        listOf(group("SUB-016", "e1", 2), group("SUB-015", "e1", 3), group("SUB-016", "e2", 4)),
                        "next-a",
                    ),
                tenantB to OpenExceptionPage(listOf(group("OTH-001", "x1", 9)), null),
            ),
        )
    private val owners = FakeOwners()

    private fun ask(
        replica: AuthorityReplica,
        criteria: ExceptionAgeingCriteria,
        tenant: TenantId = tenantA,
    ) = ExceptionAgeingQuery(replica, source, owners)
        .handle(ExceptionAgeingRequest(tenant, caller, criteria), deadline)

    private val oneEntity = ExceptionAgeingCriteria("e1", "2026Q1", "cursor-1", 25)
    private val everyEntity = ExceptionAgeingCriteria(null, "2026Q1", "cursor-2", 50)

    private val expectedBuckets =
        listOf(
            bucket("SUB-016", "owner-two", "e1", 2),
            bucket("SUB-015", "owner-one", "e1", 3),
            bucket("SUB-016", "owner-two", "e2", 4),
        )

    private fun nothingRead() {
        source.calls shouldBe emptyList()
        owners.asked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29115 the ageing key is the constant exception-ageing view`() {
        ExceptionAgeingActions.VIEW shouldBe KEY
    }

    @Test
    fun `INV-AC-29115 an entity read asks the replica for exactly the ageing key of the caller and entity`() {
        ask(coldReplica(answerOf(true)), oneEntity)
        requestsAsked shouldBe listOf(AuthorizationRequest(tenantA, caller, "e1", KEY))
    }

    @Test
    fun `INV-AC-29115 a tenant wide read asks the replica for exactly the ageing key`() {
        ask(warmReplica(grantIn = tenantA), everyEntity)
        keysAsked shouldBe listOf(KEY)
    }

    @Test
    fun `INV-AC-29115 a denied entity read is refused and no port is called`() {
        ask(coldReplica(answerOf(false)), oneEntity) shouldBe
            ExceptionAgeingResult.Forbidden(DecisionReason.NO_GRANT)
        requestsAsked shouldBe listOf(AuthorizationRequest(tenantA, caller, "e1", KEY))
        nothingRead()
    }

    @Test
    fun `INV-AC-29115 a denied tenant wide read is refused and no port is called`() {
        ask(warmReplica(grantIn = null), everyEntity) shouldBe
            ExceptionAgeingResult.Forbidden(DecisionReason.NO_GRANT)
        keysAsked shouldBe listOf(KEY)
        nothingRead()
    }

    @Test
    fun `INV-AC-29115 a grant in another tenant does not allow a tenant wide read`() {
        ask(warmReplica(grantIn = tenantB), everyEntity) shouldBe
            ExceptionAgeingResult.Forbidden(DecisionReason.NO_GRANT)
        nothingRead()
    }

    @Test
    fun `INV-AC-29115 AUTHORITY_UNAVAILABLE refuses an entity read and no port is called`() {
        ask(coldReplica(FallbackResult.Unavailable), oneEntity) shouldBe
            ExceptionAgeingResult.Forbidden(DecisionReason.AUTHORITY_UNAVAILABLE)
        requestsAsked shouldBe listOf(AuthorizationRequest(tenantA, caller, "e1", KEY))
        nothingRead()
    }

    @Test
    fun `INV-AC-29115 AUTHORITY_UNAVAILABLE refuses a tenant wide read and no port is called`() {
        ask(coldReplica(answerOf(true)), everyEntity) shouldBe
            ExceptionAgeingResult.Forbidden(DecisionReason.AUTHORITY_UNAVAILABLE)
        nothingRead()
    }

    @Test
    fun `INV-AC-29115 an allowed entity read passes the tenant filters and cursor unchanged`() {
        ask(coldReplica(answerOf(true)), oneEntity)
        source.calls shouldBe listOf(tenantA to ExceptionAgeingCriteria("e1", "2026Q1", "cursor-1", 25))
    }

    @Test
    fun `INV-AC-29115 an allowed tenant wide read passes absent filters and cursor as null`() {
        ask(warmReplica(grantIn = tenantA), ExceptionAgeingCriteria(null, null, null, 100))
        source.calls shouldBe listOf(tenantA to ExceptionAgeingCriteria(null, null, null, 100))
    }

    @Test
    fun `INV-AC-29115 the port receives the tenant of the caller and no other`() {
        ask(warmReplica(grantIn = tenantB), everyEntity, tenant = tenantB) shouldBe
            ExceptionAgeingResult.Allowed(listOf(bucket("OTH-001", "owner-other", "x1", 9)), null)
        source.calls shouldBe listOf(tenantB to everyEntity)
    }

    @Test
    fun `INV-AC-29115 each bucket carries the owner the lookup gives for its code`() {
        ask(warmReplica(grantIn = tenantA), everyEntity) shouldBe
            ExceptionAgeingResult.Allowed(expectedBuckets, "next-a")
        owners.asked shouldBe listOf("SUB-016", "SUB-015", "SUB-016")
    }

    @Test
    fun `INV-AC-29115 the ageing result and the port page carry no total count`() {
        instanceFields(ExceptionAgeingResult.Allowed::class.java) shouldBe setOf("buckets", "nextCursor")
        instanceFields(OpenExceptionPage::class.java) shouldBe setOf("groups", "nextCursor")
    }

    private fun instanceFields(type: Class<*>) =
        type.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
}
