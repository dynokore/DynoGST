package com.dynokore.gst.submission.application.compliance

import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class PackActivationHistoryQueryTest {
    private companion object {
        const val KEY = "pack-activation-history.view"
    }

    private val clock = Clock.fixed(Instant.parse("2026-11-28T00:00:00Z"), ZoneOffset.UTC)
    private val deadline = Deadline.after(Duration.ofSeconds(5), clock)
    private val tenantA = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000a"))
    private val tenantB = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000b"))
    private val caller = Principal("caller", PrincipalKind.HUMAN)

    /** The requests the replica sent on, in order. */
    private val requestsAsked = mutableListOf<AuthorizationRequest>()

    /** A replica with no version received: the read is answered by [answer] and recorded. */
    private fun replica(answer: FallbackResult<AuthorityVerdict>): AuthorityReplica {
        val fallback =
            ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { request, _ ->
                requestsAsked += request
                answer
            }
        return AuthorityReplica(clock, OperationRoleMap { emptyMap() }, fallback = fallback)
    }

    private fun allowing() = replica(FallbackResult.Found(AuthorityVerdict(true)))

    private data class Call(
        val tenant: TenantId,
        val entityRef: String,
        val cursor: String?,
        val limit: Int,
    )

    private class FakeSource(
        private val slices: Map<TenantId, PackActivationSlice>,
    ) : PackActivationHistorySource {
        val calls = mutableListOf<Call>()

        override fun page(
            tenant: TenantId,
            entityRef: String,
            cursor: String?,
            limit: Int,
        ): PackActivationSlice {
            calls += Call(tenant, entityRef, cursor, limit)
            return slices.getValue(tenant)
        }
    }

    private fun activation(
        eventId: String,
        at: String,
    ) = PackActivation(
        eventId,
        "e1",
        "pack-$eventId",
        "2026.1",
        LocalDate.of(2026, 4, 1),
        null,
        "u-1001",
        Instant.parse(at),
    )

    private val first = activation("ev-3", "2026-01-10T09:00:00Z")
    private val second = activation("ev-1", "2026-02-10T09:00:00Z")
    private val third = activation("ev-2", "2026-03-10T09:00:00Z")
    private val other = activation("ev-9", "2026-01-01T09:00:00Z")

    private fun sourceOf(
        activations: List<PackActivation>,
        next: String? = "next-a",
    ) = FakeSource(
        mapOf(
            tenantA to PackActivationSlice(activations, next),
            tenantB to PackActivationSlice(listOf(other), null),
        ),
    )

    private fun ask(
        replica: AuthorityReplica,
        source: PackActivationHistorySource,
        tenant: TenantId = tenantA,
        cursor: String? = "cursor-1",
        limit: Int = 25,
    ) = PackActivationHistoryQuery(replica, source)
        .handle(PackActivationHistoryRequest(tenant, caller, "e1", cursor, limit), deadline)

    @Test
    fun `INV-AC-29115 the history key is the constant pack-activation-history view`() {
        PackActivationHistoryActions.VIEW shouldBe KEY
    }

    @Test
    fun `INV-AC-29115 the replica is asked for exactly the history key of the caller and entity`() {
        ask(allowing(), sourceOf(listOf(first)))
        requestsAsked shouldBe listOf(AuthorizationRequest(tenantA, caller, "e1", KEY))
    }

    @Test
    fun `INV-AC-29115 a denied history read is refused and the port is not called`() {
        val source = sourceOf(listOf(first))
        ask(replica(FallbackResult.Found(AuthorityVerdict(false))), source) shouldBe
            PackActivationHistoryResult.Forbidden(DecisionReason.NO_GRANT)
        requestsAsked shouldBe listOf(AuthorizationRequest(tenantA, caller, "e1", KEY))
        source.calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29115 AUTHORITY_UNAVAILABLE refuses the history read and the port is not called`() {
        val source = sourceOf(listOf(first))
        ask(replica(FallbackResult.Unavailable), source) shouldBe
            PackActivationHistoryResult.Forbidden(DecisionReason.AUTHORITY_UNAVAILABLE)
        requestsAsked shouldBe listOf(AuthorizationRequest(tenantA, caller, "e1", KEY))
        source.calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29115 an allowed history read passes the tenant entity and cursor unchanged`() {
        val source = sourceOf(listOf(first))
        ask(allowing(), source)
        source.calls shouldBe listOf(Call(tenantA, "e1", "cursor-1", 25))
    }

    @Test
    fun `INV-AC-29115 an absent history cursor reaches the port as null`() {
        val source = sourceOf(listOf(first))
        ask(allowing(), source, cursor = null, limit = 100)
        source.calls shouldBe listOf(Call(tenantA, "e1", null, 100))
    }

    @Test
    fun `INV-AC-29115 the history port receives the tenant of the caller and no other`() {
        val source = sourceOf(listOf(first))
        ask(allowing(), source, tenant = tenantB) shouldBe PackActivationHistoryResult.Allowed(listOf(other), null)
        source.calls shouldBe listOf(Call(tenantB, "e1", "cursor-1", 25))
    }

    @Test
    fun `INV-AC-29115 the history lists the activations in ascending activation time`() {
        ask(allowing(), sourceOf(listOf(third, first, second))) shouldBe
            PackActivationHistoryResult.Allowed(listOf(first, second, third), "next-a")
    }

    @Test
    fun `INV-AC-29115 the history lists an activation the port repeats once`() {
        ask(allowing(), sourceOf(listOf(second, first, second, third, first))) shouldBe
            PackActivationHistoryResult.Allowed(listOf(first, second, third), "next-a")
    }

    @Test
    fun `INV-AC-29115 two activations of the same time are both listed in event id order`() {
        val tieB = activation("ev-b", "2026-02-10T09:00:00Z")
        val tieA = activation("ev-a", "2026-02-10T09:00:00Z")
        ask(allowing(), sourceOf(listOf(tieB, tieA), next = null)) shouldBe
            PackActivationHistoryResult.Allowed(listOf(tieA, tieB), null)
    }

    @Test
    fun `INV-AC-29115 the history result and the port slice carry no total count`() {
        instanceFields(PackActivationHistoryResult.Allowed::class.java) shouldBe setOf("activations", "nextCursor")
        instanceFields(PackActivationSlice::class.java) shouldBe setOf("activations", "nextCursor")
    }

    private fun instanceFields(type: Class<*>) =
        type.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
}
