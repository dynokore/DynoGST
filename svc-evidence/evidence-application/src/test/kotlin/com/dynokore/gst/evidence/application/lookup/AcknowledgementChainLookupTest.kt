package com.dynokore.gst.evidence.application.lookup

import com.dynokore.gst.evidence.application.auditedread.AuditedReads
import com.dynokore.gst.evidence.application.chain.AcknowledgementLocator
import com.dynokore.gst.evidence.application.chain.AcknowledgementLocatorStore
import com.dynokore.gst.evidence.application.integrity.IntegrityFailureRow
import com.dynokore.gst.evidence.application.integrity.IntegrityRunRow
import com.dynokore.gst.evidence.application.integrity.IntegrityStatusQueryHandler
import com.dynokore.gst.evidence.application.integrity.IntegrityStore
import com.dynokore.gst.evidence.domain.integrity.IntegrityState
import com.dynokore.gst.evidence.domain.integrity.RunCause
import com.dynokore.gst.evidence.domain.integrity.RunResult
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditedOperations
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class AcknowledgementChainLookupTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-10T00:00:00Z"), ZoneOffset.UTC)
    private val t1 = TenantId(UUID.fromString("00000000-0000-0000-0000-000000000001"))
    private val t2 = TenantId(UUID.fromString("00000000-0000-0000-0000-000000000002"))
    private val doc = UUID.fromString("3fa85f64-5717-4562-b3fc-2c963f66afa6")
    private val user = Principal("user-42", PrincipalKind.HUMAN)
    private val noKeyUser = Principal("user-43", PrincipalKind.HUMAN)
    private val at = Instant.parse("2026-03-20T03:10:00Z")
    private val calls = mutableListOf<String>()

    private fun item(
        kind: ChainItemKind,
        reference: String,
        rank: Long,
        seconds: Long,
    ) = ChainItem(kind, at, reference, rank, ChainCursor(at.plusSeconds(seconds), kind, 0))

    private val payload = item(ChainItemKind.PAYLOAD, "payload/$doc/v2/0", 1, 0)
    private val ack = item(ChainItemKind.ACKNOWLEDGEMENT, "A1", 2, 1)
    private val third = item(ChainItemKind.ACKNOWLEDGEMENT, "A1", 3, 2)

    private inner class Locators : AcknowledgementLocatorStore {
        override fun insert(
            tenant: TenantId,
            eventId: String,
            ackId: String,
            docUuid: UUID,
            version: Int,
            recordedAt: Instant,
        ): Boolean = error("a lookup never writes")

        override fun find(
            tenant: TenantId,
            ackId: String,
        ): AcknowledgementLocator? {
            calls += "find"
            return if (tenant == t1 && ackId == "A1") AcknowledgementLocator("A1", doc, 2) else null
        }
    }

    private inner class Reader(
        private val answer: ChainRecords,
    ) : ChainRecordReader {
        override fun read(
            tenant: TenantId,
            ackId: String,
            docUuid: UUID,
            version: Int,
        ): ChainRecords {
            calls += "read"
            return answer
        }
    }

    private class Audit : AuditedOperations {
        val entries = mutableListOf<AuditEntry>()

        override fun <T> change(
            entry: AuditEntry,
            context: EventContext,
            block: () -> T,
        ): T = error("not used")

        override fun <T> read(
            entry: AuditEntry,
            context: EventContext,
            block: () -> T,
        ): T {
            entries += entry
            return block()
        }
    }

    private fun complete(vararg items: ChainItem) =
        ChainRecords.Complete(items.toList(), "ENT-1", "2026-Q1", "MAP-1", "SCOPE-1", "SCH-1")

    private fun recorded(
        mapping: String? = "MAP-1",
        scope: String? = "SCOPE-1",
        schematron: String? = "SCH-1",
    ) = ChainRecords.Complete(listOf(ack, payload), "ENT-1", "2026-Q1", mapping, scope, schematron)

    private class Integrity(
        private val run: RunResult?,
    ) : IntegrityStore {
        val asked = mutableListOf<Pair<String, String>>()

        override fun lock(
            tenant: TenantId,
            entityRef: String,
            period: String,
        ) = error("not used")

        override fun failureExists(
            tenant: TenantId,
            row: IntegrityFailureRow,
        ): Boolean = error("not used")

        override fun insertFailure(
            tenant: TenantId,
            row: IntegrityFailureRow,
        ) = error("not used")

        override fun insertRun(
            tenant: TenantId,
            row: IntegrityRunRow,
        ) = error("not used")

        override fun latestRun(
            tenant: TenantId,
            entityRef: String,
            period: String,
        ): IntegrityRunRow? {
            asked += entityRef to period
            return run?.let {
                val runAt = Instant.parse("2026-11-01T00:00:00Z")
                IntegrityRunRow(entityRef, period, "R1", runAt, it, RunCause.VERIFICATION, 2, null)
            }
        }
    }

    private var store = Integrity(null)
    private val audit = Audit()
    private val context =
        EventContext(t1, EntityRef("ENT-1"), null, null, "agg", null, CorrelationId("c"), CausationId("d"))

    private fun grant(
        tenant: TenantId,
        version: Long,
        scope: GrantScope,
        scopeRef: String?,
    ) = AuthorityChanged(
        tenant,
        user.id,
        version,
        AuthorityRecord.RoleGrantRecord(
            "g$version",
            RoleGrantState.ACTIVE,
            RoleGrant("auditor", scope, scopeRef ?: tenant.value.toString(), Instant.parse(SINCE), null),
        ),
    )

    private fun replica(
        key: String = ENQUIRY_LOOKUP_BY_ACKNOWLEDGEMENT,
        current: Boolean = true,
        scope: GrantScope = GrantScope.TENANT,
        scopeRef: String? = null,
    ): AuthorityReplica {
        val roles = OperationRoleMap { if (it == key) mapOf("auditor" to CellAllowance.PERMITTED) else emptyMap() }
        val unavailable = ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { _, _ -> FallbackResult.Unavailable }
        val replica = AuthorityReplica(clock, roles, fallback = unavailable)
        listOf(t1, t2).forEachIndexed { i, tenant -> replica.accept(grant(tenant, i + 1L, scope, scopeRef)) }
        if (current) {
            replica.onSnapshotComplete(2)
            replica.observeHead(2)
        }
        return replica
    }

    @Suppress("LongParameterList") // every input of one lookup, each defaulted to the happy case
    private fun lookup(
        tenant: TenantId = t1,
        ackId: String = "A1",
        who: Principal = user,
        replica: AuthorityReplica = replica(),
        records: ChainRecords = complete(ack, payload),
        limit: Int = 100,
        cursor: ChainCursor? = null,
    ) = AcknowledgementChainLookup(
        replica,
        Locators(),
        Reader(records),
        IntegrityStatusQueryHandler(store),
        AuditedReads(audit),
        PriorEvidenceChainReader { _, _ -> null },
    ).lookup(tenant, who, ackId, limit, cursor, context)

    @Test
    fun `INV-AC-20574 found answers PAYLOAD then ACKNOWLEDGEMENT in sequence order and no DECISION_TRACE item`() {
        val found = lookup().shouldBeInstanceOf<ChainLookupResult.Found>()
        found.items shouldBe listOf(payload, ack)
        found.items.map { it.kind.name } shouldBe listOf("PAYLOAD", "ACKNOWLEDGEMENT")
        found.docUuid shouldBe doc
        found.version shouldBe 2
        found.nextCursor shouldBe null
        calls shouldBe listOf("find", "read")
    }

    @Test
    fun `INV-AC-20574 the page follows limit and cursor`() {
        val first = lookup(limit = 1).shouldBeInstanceOf<ChainLookupResult.Found>()
        first.items shouldBe listOf(payload)
        first.nextCursor shouldBe payload.key
        val second = lookup(limit = 1, cursor = first.nextCursor).shouldBeInstanceOf<ChainLookupResult.Found>()
        second.items shouldBe listOf(ack)
        second.nextCursor shouldBe null
    }

    @Test
    fun `INV-AC-20574 three records with limit 2 give ranks 1 2 3 and the cursor of page one holds no rank`() {
        val all = complete(third, payload, ack)
        val first = lookup(records = all, limit = 2).shouldBeInstanceOf<ChainLookupResult.Found>()
        first.items.map { it.sequence } shouldBe listOf(1L, 2L)
        first.nextCursor shouldBe ack.key
        val second =
            lookup(records = all, limit = 2, cursor = first.nextCursor)
                .shouldBeInstanceOf<ChainLookupResult.Found>()
        second.items.map { it.sequence } shouldBe listOf(3L)
        second.nextCursor shouldBe null
    }

    @Test
    fun `INV-AC-20574 a principal whose only grant of the key is of entity scope is Forbidden`() {
        val entityOnly = replica(scope = GrantScope.ENTITY, scopeRef = "ENT-1")
        lookup(replica = entityOnly) shouldBe ChainLookupResult.Forbidden
        calls shouldBe emptyList()
        lookup().shouldBeInstanceOf<ChainLookupResult.Found>()
    }

    @Test
    fun `INV-AC-20574 another tenant's id and an unknown id give the identical NotFound`() {
        val foreign = lookup(tenant = t2)
        val unknown = lookup(ackId = "NOPE")
        foreign shouldBe ChainLookupResult.NotFound
        unknown shouldBe foreign
    }

    @Test
    fun `INV-AC-20574 a caller without the key is Forbidden and no store is read`() {
        lookup(who = noKeyUser) shouldBe ChainLookupResult.Forbidden
        calls shouldBe emptyList()
        audit.entries shouldBe emptyList()
    }

    @Test
    fun `INV-AC-20574 a locator whose record is missing is Incomplete`() {
        lookup(records = ChainRecords.Incomplete) shouldBe ChainLookupResult.Incomplete
    }

    @Test
    fun `INV-AC-20574 AUTHORITY_UNAVAILABLE is Forbidden, fail closed`() {
        lookup(replica = replica(current = false)) shouldBe ChainLookupResult.Forbidden
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-20574 the audited read receives the acting user id and no role string`() {
        lookup()
        val entry = audit.entries.single()
        entry.actor shouldBe "user-42"
        listOf(entry.actor, entry.action, entry.scope, entry.reason).forEach { it shouldNotBe "auditor" }
        entry.scope.contains("auditor") shouldBe false
    }

    @Test
    fun `INV-AC-20574 the look-alike key enquiry-lookup-reverse does not allow the lookup`() {
        lookup(replica = replica(key = "enquiry-lookup.reverse")) shouldBe ChainLookupResult.Forbidden
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-21785 found carries integrityStatus of the configured run, asked once for the reader pair`() {
        for ((run, state) in listOf(
            RunResult.VERIFIED to IntegrityState.VERIFIED,
            RunResult.FAILED to IntegrityState.FAILED,
            null to IntegrityState.NEVER_RUN,
        )) {
            store = Integrity(run)
            lookup().shouldBeInstanceOf<ChainLookupResult.Found>().integrityStatus shouldBe state
            store.asked shouldBe listOf("ENT-1" to "2026-Q1")
        }
    }

    @Test
    fun `INV-AC-21785 the integrity store is not asked for a refused caller, unknown id or incomplete version`() {
        store = Integrity(RunResult.VERIFIED)
        lookup(who = noKeyUser) shouldBe ChainLookupResult.Forbidden
        lookup(ackId = "NOPE") shouldBe ChainLookupResult.NotFound
        lookup(records = ChainRecords.Incomplete) shouldBe ChainLookupResult.Incomplete
        store.asked shouldBe emptyList()
    }

    private fun with41(index: Int): ChainRecords.Complete {
        val long = "x".repeat(41)
        return recorded(
            if (index == 0) long else "MAP-1",
            if (index == 1) long else "SCOPE-1",
            if (index == 2) long else "SCH-1",
        )
    }

    private fun absent(index: Int) =
        recorded(
            if (index == 0) null else "MAP-1",
            if (index == 1) null else "SCOPE-1",
            if (index == 2) null else "SCH-1",
        )

    @Test
    fun `INV-AC-29350 each value absent in turn refuses the first page and a cursor page as the whole result`() {
        for (i in 0..2) {
            lookup(records = absent(i), limit = 1) shouldBe ChainLookupResult.ReproductionUnavailable
            lookup(records = absent(i), limit = 1, cursor = payload.key) shouldBe
                ChainLookupResult.ReproductionUnavailable
        }
    }

    @Test
    fun `INV-AC-29350 each value of 41 characters in turn refuses the first page and a cursor page`() {
        for (i in 0..2) {
            lookup(records = with41(i), limit = 1) shouldBe ChainLookupResult.ReproductionUnavailable
            lookup(records = with41(i), limit = 1, cursor = payload.key) shouldBe
                ChainLookupResult.ReproductionUnavailable
        }
    }

    @Test
    fun `INV-AC-29350 an empty value and 41 code points of surrogate pairs are refused`() {
        lookup(records = recorded(mapping = "")) shouldBe ChainLookupResult.ReproductionUnavailable
        lookup(records = recorded(schematron = "\uD83D\uDE00".repeat(41))) shouldBe
            ChainLookupResult.ReproductionUnavailable
    }

    @Test
    fun `INV-AC-29350 40 characters of each value is Found with the values unchanged on both pages`() {
        val forty = { c: Char -> c.toString().repeat(40) }
        val records = recorded(forty('m'), forty('s'), forty('h'))
        val expected = ChainLookupResult.Reproduction(forty('m'), forty('s'), forty('h'))
        val first = lookup(records = records, limit = 1).shouldBeInstanceOf<ChainLookupResult.Found>()
        first.reproduction shouldBe expected
        lookup(records = records, limit = 1, cursor = first.nextCursor)
            .shouldBeInstanceOf<ChainLookupResult.Found>()
            .reproduction shouldBe expected
        lookup(records = recorded(schematron = "\uD83D\uDE00".repeat(40)))
            .shouldBeInstanceOf<ChainLookupResult.Found>()
            .reproduction shouldBe ChainLookupResult.Reproduction("MAP-1", "SCOPE-1", "\uD83D\uDE00".repeat(40))
    }

    @Test
    fun `INV-AC-29350 the three values keep their own places in Found`() {
        lookup(records = recorded("M", "S", "H")).shouldBeInstanceOf<ChainLookupResult.Found>().reproduction shouldBe
            ChainLookupResult.Reproduction("M", "S", "H")
    }

    @Test
    fun `INV-AC-29350 a caller without the key is Forbidden and an unknown id NotFound when nothing is recorded`() {
        lookup(who = noKeyUser, records = absent(0)) shouldBe ChainLookupResult.Forbidden
        lookup(ackId = "NOPE", records = absent(1)) shouldBe ChainLookupResult.NotFound
    }

    @Test
    fun `INV-AC-29350 a broken chain is still Incomplete`() {
        lookup(records = ChainRecords.Incomplete) shouldBe ChainLookupResult.Incomplete
    }

    @Test
    fun `INV-AC-29350 the refusal runs inside the audited read and the entry carries the user id`() {
        lookup(records = absent(2)) shouldBe ChainLookupResult.ReproductionUnavailable
        audit.entries.single().actor shouldBe "user-42"
    }

    private companion object {
        const val SINCE = "2026-01-01T00:00:00Z"
    }
}
