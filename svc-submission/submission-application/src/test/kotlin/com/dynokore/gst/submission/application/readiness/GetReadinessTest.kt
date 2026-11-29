package com.dynokore.gst.submission.application.readiness

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.submission.application.completeness.FindingSpan
import com.dynokore.gst.submission.application.completeness.MissedPart
import com.dynokore.gst.submission.application.completeness.MissedWindowParts
import com.dynokore.gst.submission.application.completeness.ReadWindowFindings
import com.dynokore.gst.submission.application.completeness.WINDOW_FINDING_CODE
import com.dynokore.gst.submission.application.completeness.WindowFinding
import com.dynokore.gst.submission.application.drain.DrainBacklog
import com.dynokore.gst.submission.application.drain.DrainSelection
import com.dynokore.gst.submission.application.drain.ResidualCandidate
import com.dynokore.gst.submission.application.drain.ResidualKind
import com.dynokore.gst.submission.application.drain.ResidualSource
import com.dynokore.gst.submission.application.drain.ResidualTiers
import com.dynokore.gst.submission.application.drain.SafetyMarginAnswer
import com.dynokore.gst.submission.application.drain.SafetyMargins
import com.dynokore.gst.submission.application.drain.TierBlocked
import com.dynokore.gst.submission.application.filing.FilingFact
import com.dynokore.gst.submission.application.filing.FilingFactStore
import com.dynokore.gst.submission.application.filing.NewFilingFact
import com.dynokore.gst.submission.application.pack.PackMargin
import com.dynokore.gst.submission.application.register.PeriodDueDates
import com.dynokore.gst.submission.application.register.UpsertResult
import com.dynokore.gst.submission.domain.drain.Tier
import com.dynokore.gst.submission.domain.gate.CheckVerdict
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.gst.submission.domain.readiness.CompletenessState
import com.dynokore.gst.submission.domain.readiness.ReadinessEntry
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityDecision
import com.dynokore.platform.serviceruntime.replica.AuthorityFallback
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.DecisionSource
import com.dynokore.platform.serviceruntime.replica.DegradedAllowTable
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.MachineEntityCoverage
import com.dynokore.platform.serviceruntime.replica.MachinePrincipalFixtures
import com.dynokore.platform.serviceruntime.replica.OperationKey
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

private const val SCOPE = "drain-runner"

class GetReadinessTest {
    private val now = Instant.parse("2026-11-28T08:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val deadline = Deadline.after(Duration.ofSeconds(5), clock)
    private val tenant = TenantId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"))
    private val day = LocalDate.parse("2026-10-15")
    private val human = Principal("user-1", PrincipalKind.HUMAN)
    private val agent = Principal("agent-1", PrincipalKind.CONSENT_AGENT)
    private val roleMap =
        OperationRoleMap { key ->
            OperationRoles.rolesFor(DeploymentForm.SAAS, key).mapValues { CellAllowance.valueOf(it.value.name) }
        }

    /** A machine of a token type the catalogue lists for the machine key; no role name is written in this test. */
    private val machine =
        MachinePrincipalFixtures.machine(
            "machine-1",
            tenant,
            MachineEntityCoverage.Entity("E1"),
            roleMap
                .rolesFor("machine.readiness.view")
                .keys
                .sorted()
                .first()
                .removePrefix("machine."),
            SCOPE,
        )

    private val clean = listOf(ReadinessEntry("D1", listOf(LifecycleState.ACKNOWLEDGED), day, overridden = false))
    private val held =
        clean + ReadinessEntry("D2", listOf(LifecycleState.HELD), day, overridden = false)

    private val missedAt = Instant.parse("2026-11-20T00:00:00Z")
    private val missed = listOf(MissedPart(day, day.plusDays(1), missedAt, spanKnown = true))
    private val finding =
        WindowFinding(WINDOW_FINDING_CODE, missedAt, listOf(FindingSpan(day, day.plusDays(1), true)))

    private val fact =
        FilingFact("E1", "P1", day, "ACK-1", null, false, "user-9", Instant.parse("2026-11-01T00:00:00Z"))

    private fun candidate(doc: String) =
        ResidualCandidate(doc, 1, ResidualKind.DEAD_LETTERED, "PAY-014", Instant.parse("2026-11-01T00:00:00Z"))

    /** The fakes of every port behind the use case, sharing one event log so that the order can be asserted. */
    private inner class World(
        var entries: List<ReadinessEntry>? = clean,
        var residual: List<ResidualCandidate>? = emptyList(),
        var parts: List<MissedPart> = emptyList(),
        var filed: List<FilingFact> = emptyList(),
        var recorderFailure: RuntimeException? = null,
    ) {
        val events = mutableListOf<String>()
        val asked = mutableListOf<AuthorizationRequest>()
        val appended = mutableListOf<StoredReadinessCheck>()
        val inTransaction = mutableMapOf<String, Boolean>()
        private var open = false

        private fun log(event: String) {
            events += event
            inTransaction[event] = open
        }

        /** The replica allows exactly the pairs of principal kind and key it is given. */
        fun byKey(
            vararg allowed: Pair<PrincipalKind, String> =
                arrayOf(
                    PrincipalKind.HUMAN to "period-readiness.view",
                    PrincipalKind.CONSENT_AGENT to "period-readiness.view",
                    PrincipalKind.MACHINE to "machine.readiness.view",
                ),
        ): AuthorityReplica =
            AuthorityReplica(
                clock,
                roleMap,
                fallback =
                    AuthorityFallback { request, _ ->
                        log("decide")
                        asked += request
                        FallbackResult.Found(AuthorityVerdict((request.principal.kind to request.action) in allowed))
                    },
            )

        private val recorder =
            object : ReadinessCheckRecorder {
                override fun append(
                    entityRef: String,
                    periodRef: String,
                    verdict: CheckVerdict,
                    checkedAt: Instant,
                    approver: String,
                    outcomeValues: String?,
                ): StoredReadinessCheck {
                    log("append")
                    recorderFailure?.let { throw it }
                    val seq = appended.size + 1L
                    return StoredReadinessCheck(
                        seq,
                        StoredReadinessCheck.checkIdOf(seq),
                        entityRef,
                        periodRef,
                        verdict,
                        checkedAt,
                        approver,
                        outcomeValues,
                    ).also { appended += it }
                }
            }

        private val run =
            RunReadiness(
                { _, _ ->
                    log("entries")
                    entries
                },
                { _, _ -> ReadinessInputs(day, CompletenessState.Passed) },
                recorder,
                clock,
                memory = RecordingMemory(false),
                signals = RecordingSignals(),
            )

        /**
         * The clock of the tier selection: before the window opens at its first reading and on the opening date after
         * it, so that one residual read can hold versions of tier 2 and of tier 1.
         */
        private val selectionClock =
            object : Clock() {
                private var readings = 0

                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId): Clock = this

                override fun instant(): Instant =
                    Instant.parse(if (readings++ == 0) "2026-11-28T08:00:00Z" else "2026-12-08T08:00:00Z")
            }

        private val dueDates =
            object : PeriodDueDates {
                override fun upsert(
                    tenant: TenantId,
                    entityRef: String,
                    periodRef: String,
                    dueDate: LocalDate,
                    dueDateVersion: Long,
                ): UpsertResult = throw UnsupportedOperationException()

                override fun find(
                    tenant: TenantId,
                    entityRef: String,
                    periodRef: String,
                ): LocalDate = LocalDate.parse("2026-12-15")
            }

        private val residuals =
            ResidualSource { asked, entityRef, periodRef ->
                log("residual")
                if (asked == tenant && entityRef == "E1" && periodRef == "P1") residual else emptyList()
            }

        private val selection =
            DrainSelection(
                DrainBacklog { throw UnsupportedOperationException() },
                dueDates,
                SafetyMargins { _, _, _ -> SafetyMarginAnswer.Known(PackMargin.of(7, "DAYS")!!) },
                selectionClock,
            )

        private val windows =
            ReadWindowFindings(
                MissedWindowParts { asked, entityRef, periodRef ->
                    log("windows")
                    if (asked == tenant && entityRef == "E1" && periodRef == "P1") parts else emptyList()
                },
            )

        private val facts =
            object : FilingFactStore {
                override fun facts(
                    entityRef: String,
                    periodRef: String,
                ): List<FilingFact> {
                    log("facts")
                    return filed.filter { it.entityRef == entityRef && it.periodRef == periodRef }
                }

                override fun append(fact: NewFilingFact): Unit = throw UnsupportedOperationException()
            }

        private val transactions =
            object : TransactionRunner {
                override fun <T> inTransaction(block: () -> T): T {
                    check(!open) { "nested transaction" }
                    open = true
                    try {
                        return block()
                    } finally {
                        open = false
                    }
                }
            }

        private val tenants =
            object : TenantContext {
                override fun current(): TenantId = tenant

                override fun currentActor(): String? = null

                override fun <T> bind(
                    tenant: TenantId,
                    actor: String,
                    block: () -> T,
                ): T = block()
            }

        fun execute(
            principal: Principal = human,
            replica: AuthorityReplica = byKey(),
        ): ReadinessViewResult =
            GetReadiness(
                replica,
                run,
                ResidualTiers(residuals, selection),
                windows,
                facts,
                transactions,
                tenants,
            ).execute(principal, "E1", "P1", deadline)

        fun viewed(principal: Principal = human): ReadinessView =
            execute(principal).shouldBeInstanceOf<ReadinessViewResult.Viewed>().view

        fun nothingRan() {
            events.filterNot { it == "decide" } shouldBe emptyList()
            appended shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-27750 case 1 each principal kind is decided once with its key before any read`() {
        val expected =
            listOf(
                human to "period-readiness.view",
                agent to "period-readiness.view",
                machine to "machine.readiness.view",
            )
        expected.forEach { (principal, key) ->
            val w = World()
            w.viewed(principal)
            w.asked shouldBe listOf(AuthorizationRequest(tenant, principal, "E1", key))
            w.events.first() shouldBe "decide"
            w.events.count { it == "decide" } shouldBe 1
        }
        READINESS_VIEW_PERSON shouldBe "period-readiness.view"
        READINESS_VIEW_MACHINE shouldBe "machine.readiness.view"
    }

    @Test
    fun `INV-AC-27750 case 2 a denied decision is Forbidden and nothing else runs`() {
        listOf(human, agent, machine).forEach { principal ->
            val refused = World(parts = missed, filed = listOf(fact))
            refused.execute(principal, refused.byKey(*emptyArray())) shouldBe ReadinessViewResult.Forbidden
            refused.nothingRan()
        }
    }

    @Test
    fun `INV-AC-27750 case 2 an allowed decision of source DEGRADED is Forbidden and nothing else runs`() {
        // Only service-runtime can put an OperationKey on a request, so the test attaches one in the fallback call:
        // the real replica then answers an allowed decision of source DEGRADED, the one the use case must refuse.
        val operation =
            OperationKey::class.java
                .getDeclaredConstructor(String::class.java, String::class.java, String::class.java)
                .newInstance("GET", "/v1/readiness", SCOPE)
        val decisions = mutableListOf<AuthorizationRequest>()
        val degraded =
            AuthorityReplica(
                clock,
                roleMap,
                fallback =
                    AuthorityFallback { request, _ ->
                        decisions += request
                        AuthorizationRequest::class.java
                            .getDeclaredField("operation")
                            .apply { isAccessible = true }
                            .set(request, operation)
                        FallbackResult.Unavailable
                    },
                degradedAllow = DegradedAllowTable(setOf("GET" to "/v1/readiness")),
            )
        degraded.decide(
            AuthorizationRequest(tenant, machine, "E1", "machine.readiness.view"),
            deadline,
        ) shouldBe AuthorityDecision(true, DecisionSource.DEGRADED, DecisionReason.MACHINE_FLOW_CONTINUES)
        decisions.clear()

        val w = World(parts = missed)
        w.execute(machine, degraded) shouldBe ReadinessViewResult.Forbidden
        decisions.size shouldBe 1
        w.nothingRan()
    }

    @Test
    fun `INV-AC-27750 case 2 an unavailable authority is Forbidden and a failing one propagates`() {
        val cold = World()
        cold.execute(human, AuthorityReplica(clock, roleMap)) shouldBe ReadinessViewResult.Forbidden
        cold.nothingRan()

        val boom = IllegalStateException("replica down")
        val failing = World()
        val replica = AuthorityReplica(clock, roleMap, fallback = AuthorityFallback { _, _ -> throw boom })
        shouldThrow<IllegalStateException> { failing.execute(human, replica) } shouldBe boom
        failing.nothingRan()
    }

    @Test
    fun `INV-AC-27750 case 2 a local grant of the key is allowed`() {
        val replica = AuthorityReplica(clock, roleMap).also { it.onSnapshotComplete(0) }
        val role =
            roleMap
                .rolesFor("period-readiness.view")
                .keys
                .sorted()
                .first()
        val grant = RoleGrant(role, GrantScope.ENTITY, "E1", now.minusSeconds(60))
        val record = AuthorityRecord.RoleGrantRecord("g-1", RoleGrantState.ACTIVE, grant)
        replica.accept(AuthorityChanged(tenant, human.id, 1, record))
        replica
            .decide(AuthorizationRequest(tenant, human, "E1", "period-readiness.view"), deadline)
            .source shouldBe DecisionSource.LOCAL

        World().execute(human, replica).shouldBeInstanceOf<ReadinessViewResult.Viewed>()
    }

    @Test
    fun `INV-AC-27750 case 3 a Ready run gives ready true, no tier and the fields of the stored check`() {
        val w = World()
        val view = w.viewed()

        view shouldBe
            ReadinessView("E1", "P1", true, emptyList(), now, "chk-1", null, false, null)
        w.appended.single().approver shouldBe human.id
    }

    @Test
    fun `INV-AC-27750 case 4 a NotReady run gives ready false and the residual tiers 1 and 2 with their counts`() {
        val w = World(entries = held, residual = listOf(candidate("D2"), candidate("D3"), candidate("D4")))
        val view = w.viewed()

        view.ready shouldBe false
        view.tiers shouldBe listOf(TierBlocked(Tier.WINDOW_OPEN, 2), TierBlocked(Tier.DRAINED_PERIOD, 1))
        view.outcomeValues shouldBe """{"heldDocUuids":["D2"]}"""
        view.checkId shouldBe w.appended.single().checkId
        view.computedAt shouldBe w.appended.single().checkedAt
        w.appended.single().verdict shouldBe CheckVerdict.NOT_READY
    }

    @Test
    fun `INV-AC-27750 case 5 ready and tiers are the same with the window finding and without it`() {
        listOf(clean to emptyList(), held to listOf(candidate("D2"), candidate("D3"))).forEach { (entries, residual) ->
            val with = World(entries = entries, residual = residual, parts = missed).viewed()
            val without = World(entries = entries, residual = residual).viewed()

            with.windowFinding shouldBe finding
            without.windowFinding shouldBe null
            with.ready shouldBe without.ready
            with.tiers shouldBe without.tiers
        }
    }

    @Test
    fun `INV-AC-27750 case 6 the window finding is returned unchanged and null stays null`() {
        World(parts = missed).viewed().windowFinding shouldBe finding
        World().viewed().windowFinding shouldBe null
    }

    @Test
    fun `INV-AC-27750 case 6 the check, then the finding and the facts, are each read in a transaction`() {
        val w = World(parts = missed)
        w.viewed()

        w.events shouldBe listOf("decide", "entries", "append", "residual", "facts", "windows")
        listOf("append", "facts", "windows").map { w.inTransaction[it] } shouldBe listOf(true, true, true)
        w.inTransaction["residual"] shouldBe false
    }

    @Test
    fun `INV-AC-27750 case 7 an Undetermined run is Unavailable and reads no finding`() {
        val w = World(entries = null, parts = missed)

        w.execute() shouldBe ReadinessViewResult.Unavailable
        w.events shouldBe listOf("decide", "entries")
        w.appended shouldBe emptyList()
    }

    @Test
    fun `INV-AC-27750 case 7 a run that throws is Unavailable and reads no finding`() {
        val w = World(parts = missed, recorderFailure = IllegalStateException("store down"))

        w.execute() shouldBe ReadinessViewResult.Unavailable
        w.events shouldBe listOf("decide", "entries", "append")
    }

    @Test
    fun `INV-AC-27750 case 8 an unreadable residual is Unavailable and reads no finding`() {
        val w = World(residual = null, parts = missed)

        w.execute() shouldBe ReadinessViewResult.Unavailable
        w.events shouldBe listOf("decide", "entries", "append", "residual")
    }

    @Test
    fun `INV-AC-27750 case 9 filingDateRecorded follows the filing facts of the period`() {
        World(filed = listOf(fact)).viewed().filingDateRecorded shouldBe true
        World().viewed().filingDateRecorded shouldBe false
        World(filed = listOf(fact.copy(periodRef = "P2"))).viewed().filingDateRecorded shouldBe false
    }

    @Test
    fun `INV-AC-27750 case 10 the run is called once per call and appends one check`() {
        val w = World()
        w.viewed()
        w.events.count { it == "entries" } shouldBe 1
        w.appended.size shouldBe 1

        w.viewed().checkId shouldBe "chk-2"
        w.events.count { it == "entries" } shouldBe 2
        w.appended.size shouldBe 2
    }
}
