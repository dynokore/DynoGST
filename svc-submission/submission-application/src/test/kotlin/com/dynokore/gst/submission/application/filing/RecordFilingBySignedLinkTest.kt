package com.dynokore.gst.submission.application.filing

import com.dynokore.gst.catalogue.DeploymentForm
import com.dynokore.gst.catalogue.OperationRoles
import com.dynokore.gst.submission.application.gate.LatestChecks
import com.dynokore.gst.submission.application.readiness.ReleasedOverrideChecks
import com.dynokore.gst.submission.domain.filer.FilerOption
import com.dynokore.gst.submission.domain.filing.FilingConflict
import com.dynokore.gst.submission.domain.gate.CheckVerdict
import com.dynokore.gst.submission.domain.gate.GateMode
import com.dynokore.gst.submission.domain.gate.LatestCheck
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityFallback
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.ConsentScopeItem
import com.dynokore.platform.serviceruntime.replica.ConsentState
import com.dynokore.platform.serviceruntime.replica.DecisionReason
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class RecordFilingBySignedLinkTest {
    private val clock = Clock.fixed(Instant.parse("2026-04-10T00:00:00Z"), ZoneOffset.UTC)
    private val deadline = Deadline.after(Duration.ofSeconds(5), clock)
    private val tenant = TenantId(UUID.fromString("00000000-0000-0000-0000-00000000000a"))
    private val link = Principal("link:L", PrincipalKind.HUMAN)
    private val due = LocalDate.of(2026, 4, 30)
    private val key = RecordFilingBySignedLinkActions.KEY
    private val forms = DeploymentForm.entries.toList()

    private fun roleMap(form: DeploymentForm) =
        OperationRoleMap { k ->
            OperationRoles.rolesFor(form, k).mapValues { CellAllowance.valueOf(it.value.name) }
        }

    /** A role the catalogue lists for [action] in [form]; no role name is written in this test. */
    private fun roleOf(
        form: DeploymentForm,
        action: String,
    ): String =
        roleMap(form)
            .rolesFor(action)
            .keys
            .sorted()
            .first()

    private class Fixture(
        val replica: AuthorityReplica,
        val store: Store,
        val useCase: RecordFilingBySignedLink,
        val confirm: ConfirmFiling,
    )

    private class Store : FilingFactStore {
        val handed = mutableListOf<NewFilingFact>()
        private val stored = mutableListOf<FilingFact>()

        override fun facts(
            entityRef: String,
            periodRef: String,
        ): List<FilingFact> = stored.filter { it.entityRef == entityRef && it.periodRef == periodRef }

        override fun append(fact: NewFilingFact) {
            handed += fact
            stored +=
                FilingFact(
                    fact.entityRef,
                    fact.periodRef,
                    fact.filedAt,
                    fact.acknowledgementRef,
                    fact.portalRef,
                    fact.correction,
                    fact.recordedBy,
                    Instant.parse("2026-04-18T08:00:00Z"),
                )
        }
    }

    @Suppress("LongParameterList")
    private fun fixture(
        form: DeploymentForm,
        option: FilerOption? = FilerOption.DERIVED,
        mode: GateMode = GateMode.BLOCKING,
        verdict: CheckVerdict = CheckVerdict.READY,
        roleOn: String? = "C",
        roleAction: String = key,
        roleScope: GrantScope = GrantScope.CLIENT_ENTITY,
        consent: Set<ConsentScopeItem>? = null,
        snapshot: Boolean = true,
        fallbackAllows: Boolean = false,
        principal: Principal = link,
    ): Fixture {
        val fallback =
            if (fallbackAllows) {
                AuthorityFallback {
                    _,
                    _,
                    ->
                    FallbackResult.Found(AuthorityVerdict(true))
                }
            } else {
                null
            }
        val replica = AuthorityReplica(clock, roleMap(form), fallback = fallback)
        if (snapshot) replica.onSnapshotComplete(0)
        var version = 1L
        if (roleOn != null) {
            val g = RoleGrant(roleOf(form, roleAction), roleScope, roleOn, clock.instant().minusSeconds(60))
            val rec = AuthorityRecord.RoleGrantRecord("g1", RoleGrantState.ACTIVE, g)
            replica.accept(AuthorityChanged(tenant, principal.id, version++, rec))
        }
        if (consent != null) {
            val rec = AuthorityRecord.ConsentRecord("C", ConsentState.LIVE, consent, clock.instant().minusSeconds(60))
            replica.accept(AuthorityChanged(tenant, "agent1", version, rec))
        }
        val store = Store()
        val dueDates = FilingDueDates { _, period -> if (period == "P2") null else due }
        val latest =
            object : LatestChecks {
                override fun latest(
                    entityRef: String,
                    periodRef: String,
                ): LatestCheck? = if (verdict == CheckVerdict.READY) LatestCheck("chk-7", verdict) else null

                override fun knownCheckIds(
                    entityRef: String,
                    periodRef: String,
                ): Set<String> = emptySet()
            }
        val released = ReleasedOverrideChecks { _, _ -> emptySet() }
        val modes = GateModesAt { _, _ -> mode }
        val options =
            FilerOptionsAt { _, _, _ -> option ?: error("the filer option is unreadable") }
        return Fixture(
            replica,
            store,
            RecordFilingBySignedLink(replica, dueDates, modes, latest, released, store, options, clock),
            ConfirmFiling(replica, dueDates, modes, latest, released, store, options),
        )
    }

    private fun req(
        who: Principal = link,
        entity: String = "C",
        period: String = "P",
        day: Int = 18,
        ack: String = "A1",
    ) = RecordFilingBySignedLinkRequest(tenant, who, entity, period, LocalDate.of(2026, 4, day), ack, "PR1")

    private fun Fixture.recorded(request: RecordFilingBySignedLinkRequest = req()) =
        useCase.handle(request, deadline).shouldBeInstanceOf<RecordFilingBySignedLinkResult.Recorded>()

    private fun Fixture.refused(request: RecordFilingBySignedLinkRequest = req()): RecordFilingBySignedLinkResult {
        val result = useCase.handle(request, deadline)
        result.shouldBeInstanceOf<RecordFilingBySignedLinkResult.Forbidden>()
        store.handed shouldBe emptyList()
        return result
    }

    @Test
    fun `INV-AC-30596 the filer option and the consent item decide, in both forms`() {
        // option, consent items of C (null: no consent record), whether the client may record
        val none = emptySet<ConsentScopeItem>()
        val file = setOf(ConsentScopeItem.FILE_GST_RETURN)
        val cases =
            listOf(
                Triple(FilerOption.DERIVED, null, true),
                Triple(FilerOption.DERIVED, none, true),
                Triple(FilerOption.DERIVED, file, false),
                Triple(FilerOption.ALWAYS_CLIENT, null, true),
                Triple(FilerOption.ALWAYS_CLIENT, file, true),
                Triple(FilerOption.EITHER_PARTY, none, true),
                Triple(FilerOption.EITHER_PARTY, file, true),
            )
        for (form in forms) {
            for ((option, consent, allowed) in cases) {
                val f = fixture(form, option = option, consent = consent)
                if (allowed) {
                    val done = f.recorded()
                    done.governingFiledAt shouldBe LocalDate.of(2026, 4, 18)
                    done.conflict shouldBe null
                    done.recordedAt shouldBe Instant.parse("2026-04-18T08:00:00Z")
                    f.store.handed
                        .single()
                        .recordedBy shouldBe "link:L"
                    f.store.handed
                        .single()
                        .correction shouldBe false
                    f.store.handed
                        .single()
                        .portalRef shouldBe "PR1"
                } else {
                    f.refused()
                }
            }
        }
    }

    @Test
    fun `INV-AC-30596 a withdrawn or expired consent does not count as the agent holding the item`() {
        val file = setOf(ConsentScopeItem.FILE_GST_RETURN)
        val before = clock.instant().minusSeconds(60)
        val records =
            listOf(
                AuthorityRecord.ConsentRecord("C", ConsentState.WITHDRAWN, file, before),
                AuthorityRecord.ConsentRecord("C", ConsentState.LIVE, file, before, clock.instant().minusSeconds(1)),
                AuthorityRecord.ConsentRecord("C", ConsentState.LIVE, file, clock.instant().plusSeconds(60)),
            )
        for (form in forms) {
            for (record in records) {
                val f = fixture(form)
                f.replica.accept(AuthorityChanged(tenant, "agent1", 5, record))
                f.recorded()
            }
        }
    }

    @Test
    fun `INV-AC-30596 a second different date gives the earlier governing date and the conflict`() {
        for (form in forms) {
            val f = fixture(form)
            f.recorded(req(day = 20, ack = "A1"))
            val second = f.recorded(req(day = 18, ack = "A2"))
            second.governingFiledAt shouldBe LocalDate.of(2026, 4, 18)
            second.conflict shouldBe FilingConflict(LocalDate.of(2026, 4, 20))
            f.store.handed.map { it.correction } shouldBe listOf(false, false)
        }
    }

    @Test
    fun `INV-AC-30596 another entity than the one of the link is refused`() {
        for (form in forms) fixture(form).refused(req(entity = "D"))
    }

    @Test
    fun `INV-AC-30596 without the role record the use case refuses`() {
        for (form in forms) fixture(form, roleOn = null).refused()
    }

    @Test
    fun `INV-AC-30596 the replica beyond its lag bound refuses whatever the filer option`() {
        for (form in forms) {
            for (option in FilerOption.entries) {
                val unavailable = fixture(form, option = option, snapshot = false).refused()
                unavailable.shouldBeInstanceOf<RecordFilingBySignedLinkResult.Forbidden>().reason shouldBe
                    DecisionReason.AUTHORITY_UNAVAILABLE
                // access-svc answers allowed by the fallback, the consent held locally is still not trusted
                fixture(form, option = option, snapshot = false, fallbackAllows = true).refused()
            }
        }
    }

    @Test
    fun `INV-AC-30596 an unreadable filer option refuses`() {
        for (form in forms) fixture(form, option = null).refused()
    }

    @Test
    fun `INV-AC-30596 a principal that is not a link principal is refused`() {
        val human = Principal("u1", PrincipalKind.HUMAN)
        val agent = Principal("link:L", PrincipalKind.CONSENT_AGENT)
        val upper = Principal("LINK:L", PrincipalKind.HUMAN)
        for (form in forms) {
            fixture(form, principal = human).refused(req(who = human))
            fixture(form, principal = agent).refused(req(who = agent))
            fixture(form, principal = upper).refused(req(who = upper))
        }
    }

    @Test
    fun `INV-AC-30596 in the gate mode BLOCKING with no READY check the case is refused with PER-001`() {
        for (form in forms) {
            val f = fixture(form, verdict = CheckVerdict.NOT_READY)
            f.useCase.handle(req(), deadline) shouldBe RecordFilingBySignedLinkResult.GateRefused("PER-001")
            f.store.handed shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-30596 a period without a due date is refused and nothing is appended`() {
        for (form in forms) {
            val f = fixture(form)
            f.useCase.handle(req(period = "P2"), deadline) shouldBe RecordFilingBySignedLinkResult.NoDueDate
            f.store.handed shouldBe emptyList()
        }
    }

    @Test
    fun `INV-AC-30596 a principal holding only filing confirm is refused by this use case`() {
        for (form in forms) {
            val f = fixture(form, roleAction = ConfirmFilingActions.PERSON, roleScope = GrantScope.ENTITY)
            f.refused()
        }
    }

    @Test
    fun `INV-AC-30596 the link principal is refused by the confirmFiling use case`() {
        for (form in forms) {
            val f = fixture(form)
            val request =
                ConfirmFilingRequest(tenant, link, "C", "P", LocalDate.of(2026, 4, 18), "A1", null, false)
            f.confirm.handle(request, deadline).shouldBeInstanceOf<ConfirmFilingResult.Forbidden>()
            f.store.handed shouldBe emptyList()
        }
    }
}
