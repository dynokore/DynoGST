package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.reconciliation.adapters.http.AuthorityReplicaReconciliationReadAuthority
import com.dynokore.platform.productruntime.catalogue.GstOperationRoleMap
import com.dynokore.platform.serviceruntime.replica.AuthorityDecision
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.MachineEntityCoverage
import com.dynokore.platform.serviceruntime.replica.MachinePrincipalFixtures
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** INV-AC-29692 (INV-T-29696): the shared read authority port over a recording fake and over a real replica. */
class ReconciliationReadAuthorityTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-28T08:00:00Z"), ZoneOffset.UTC)
    private val tenant = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"))
    private val otherTenant = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a2"))
    private val deadline = Deadline.after(Duration.ofSeconds(30), clock)

    private val asked = mutableListOf<Pair<AuthorizationRequest, Deadline>>()
    private var answer: () -> AuthorityDecision = { decision(true, DecisionSource.LOCAL) }

    private fun tenantsOf(bound: () -> TenantId) =
        object : TenantContext {
            override fun current(): TenantId = bound()

            override fun currentActor(): String? = null

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    private val fake =
        AuthorityReplicaReconciliationReadAuthority(
            { request, callDeadline ->
                asked += request to callDeadline
                answer()
            },
            tenantsOf { tenant },
        )

    private fun decision(
        allowed: Boolean,
        source: DecisionSource,
    ) = AuthorityDecision(allowed, source, if (allowed) DecisionReason.GRANTED else DecisionReason.NO_GRANT)

    private fun <T> bound(block: () -> T): T = CurrentDeadline.callWith(deadline, block)

    private fun machine(
        type: String = "reporting",
        covered: String = "E1",
    ) = MachinePrincipalFixtures.machine("m1", tenant, MachineEntityCoverage.Entity(covered), type)

    private fun assertAsksExactly(principal: Principal) {
        asked.clear()
        bound { fake.decide(principal, KEY, "E1") } shouldBe true
        val (request, callDeadline) = asked.single()
        // data-class equality: every other member of the request is at its default
        request shouldBe AuthorizationRequest(tenant, principal, "E1", KEY)
        request.tenant shouldBe tenant
        request.principal shouldBeSameInstanceAs principal
        request.entityRef shouldBe "E1"
        request.action shouldBe KEY
        request.resourcePeriod shouldBe null
        callDeadline shouldBeSameInstanceAs deadline
    }

    @Test
    fun `INV-AC-29692 a machine principal is asked once, unchanged, for the tenant, entity and key`() {
        assertAsksExactly(machine())
    }

    @Test
    fun `INV-AC-29692 a person principal is asked once, unchanged, for the tenant, entity and key`() {
        assertAsksExactly(Principal("U7", PrincipalKind.HUMAN))
        assertAsksExactly(Principal("A7", PrincipalKind.CONSENT_AGENT))
    }

    @Test
    fun `INV-AC-29692 a different key or entity gives a different request`() {
        val principal = machine()
        bound {
            fake.decide(principal, KEY, "E1")
            fake.decide(principal, "${KEY}s", "E1")
            fake.decide(principal, KEY, "E2")
        }
        val requests = asked.map { it.first }
        requests.map { it.action to it.entityRef } shouldBe listOf(KEY to "E1", "${KEY}s" to "E1", KEY to "E2")
        requests[1] shouldNotBe requests[0]
        requests[2] shouldNotBe requests[0]
    }

    @Test
    fun `INV-AC-29692 only a LOCAL or FALLBACK allow grants`() {
        DecisionSource.entries.forEach { source ->
            listOf(true, false).forEach { allowed ->
                asked.clear()
                answer = { decision(allowed, source) }
                val granted = bound { fake.decide(machine(), KEY, "E1") }
                Triple(source, allowed, granted) shouldBe
                    Triple(source, allowed, allowed && source != DecisionSource.DEGRADED)
                asked.size shouldBe 1
            }
        }
    }

    @Test
    fun `INV-AC-29692 an exception of the decision refuses`() {
        listOf(IllegalStateException("failed"), java.io.IOException("unreachable")).forEach { failure ->
            asked.clear()
            answer = { throw failure }
            bound { fake.decide(machine(), KEY, "E1") } shouldBe false
            asked.size shouldBe 1
        }
    }

    @Test
    fun `INV-AC-29692 an unbound tenant refuses and asks nothing`() {
        val authority =
            AuthorityReplicaReconciliationReadAuthority(
                { request, callDeadline ->
                    asked += request to callDeadline
                    answer()
                },
                tenantsOf { error("no tenant is bound") },
            )
        bound { authority.decide(machine(), KEY, "E1") } shouldBe false
        asked.size shouldBe 0
    }

    @Test
    fun `INV-AC-29692 a missing deadline refuses and asks nothing`() {
        fake.decide(machine(), KEY, "E1") shouldBe false
        asked.size shouldBe 0
    }

    private fun overReplica(
        form: DeploymentForm,
        principal: Principal,
        key: String = KEY,
        requestTenant: TenantId = tenant,
    ): Boolean {
        val replica = AuthorityReplica(clock, GstOperationRoleMap(form)).also { it.onSnapshotComplete(0) }
        val authority = AuthorityReplicaReconciliationReadAuthority(replica, tenantsOf { requestTenant })
        return bound { authority.decide(principal, key, "E1") }
    }

    @Test
    fun `INV-AC-29692 a real replica allows a reporting machine principal that covers the entity`() {
        DeploymentForm.entries.forEach { form ->
            (form to overReplica(form, machine())) shouldBe (form to true)
        }
    }

    @Test
    fun `INV-AC-29692 a real replica refuses another tenant's request`() {
        DeploymentForm.entries.forEach { overReplica(it, machine(), requestTenant = otherTenant) shouldBe false }
    }

    @Test
    fun `INV-AC-29692 a real replica refuses a coverage that excludes the entity`() {
        DeploymentForm.entries.forEach { overReplica(it, machine(covered = "E2")) shouldBe false }
    }

    @Test
    fun `INV-AC-29692 a real replica refuses a filing-workflow machine principal`() {
        DeploymentForm.entries.forEach { overReplica(it, machine(type = "filing-workflow")) shouldBe false }
    }

    @Test
    fun `INV-AC-29692 a real replica refuses the look-alike key`() {
        DeploymentForm.entries.forEach {
            overReplica(it, machine(), key = "machine.reconciliation.reads") shouldBe false
        }
    }

    private companion object {
        const val KEY = "machine.reconciliation.read"
    }
}
