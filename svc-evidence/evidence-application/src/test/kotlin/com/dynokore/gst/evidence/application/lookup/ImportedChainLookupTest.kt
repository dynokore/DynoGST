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
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ImportedChainLookupTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-10T00:00:00Z"), ZoneOffset.UTC)
    private val t1 = TenantId(UUID.fromString("00000000-0000-0000-0000-000000000001"))
    private val doc = UUID.fromString("3fa85f64-5717-4562-b3fc-2c963f66afa6")
    private val priorDoc = UUID.fromString("9b2d7c1e-0a4f-4e55-8c1d-2f6b0a7e4d31")
    private val nilDoc = UUID.fromString("00000000-0000-0000-0000-000000000000")
    private val user = Principal("user-42", PrincipalKind.HUMAN)
    private val noKeyUser = Principal("user-43", PrincipalKind.HUMAN)
    private val importedAt = Instant.parse("2026-04-02T08:15:30.123456Z")
    private val systemAt = Instant.parse("2026-03-20T03:10:00Z")

    /** The ports in call order, with the bounds of the audited read around them. */
    private val calls = mutableListOf<String>()

    /** The reference only the System holds, the one only an import holds, and the one both hold. */
    private val systemRefs = setOf(SYSTEM_REF, SHARED_REF)

    private fun record(
        ackId: String,
        priorDocUuid: UUID?,
    ) = ImportedChain("ENT-9", "2025-Q4", "INV-0042", ackId, priorDocUuid, importedAt)

    private var imports =
        listOf(record(IMPORTED_REF, priorDoc), record(SHARED_REF, priorDoc)).associateBy { it.acknowledgementRef }

    private val systemItem =
        ChainItem(
            ChainItemKind.ACKNOWLEDGEMENT,
            systemAt,
            SYSTEM_REF,
            1,
            ChainCursor(systemAt, ChainItemKind.ACKNOWLEDGEMENT, 0),
        )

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
            calls += "locator"
            return if (tenant == t1 && ackId in systemRefs) AcknowledgementLocator(ackId, doc, 2) else null
        }
    }

    private val records =
        ChainRecordReader { _, _, _, _ ->
            calls += "records"
            ChainRecords.Complete(listOf(systemItem), "ENT-1", "2026-Q1", "MAP-1", "SCOPE-1", "SCH-1")
        }

    private val priorEvidence =
        PriorEvidenceChainReader { tenant, ackId ->
            calls += "prior"
            if (tenant == t1) imports[ackId] else null
        }

    private inner class Audit : AuditedOperations {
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
            calls += "audit-begin"
            return block().also { calls += "audit-end" }
        }
    }

    /** Answers a run only for the one configured pair; every other pair has never run. */
    private class Integrity(
        private val verified: Pair<String, String>?,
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
            if (entityRef to period != verified) return null
            val runAt = Instant.parse("2026-11-01T00:00:00Z")
            return IntegrityRunRow(entityRef, period, "R1", runAt, RunResult.VERIFIED, RunCause.VERIFICATION, 2, null)
        }
    }

    private var store = Integrity("ENT-9" to "2025-Q4")
    private val audit = Audit()
    private val context =
        EventContext(t1, EntityRef("ENT-9"), null, null, "agg", null, CorrelationId("c"), CausationId("d"))

    private fun replica(): AuthorityReplica {
        val roles =
            OperationRoleMap {
                if (it == ENQUIRY_LOOKUP_BY_ACKNOWLEDGEMENT) {
                    mapOf("auditor" to CellAllowance.PERMITTED)
                } else {
                    emptyMap()
                }
            }
        val unavailable = ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { _, _ -> FallbackResult.Unavailable }
        val replica = AuthorityReplica(clock, roles, fallback = unavailable)
        val grant = RoleGrant("auditor", GrantScope.TENANT, t1.value.toString(), Instant.parse(SINCE), null)
        val granted = AuthorityRecord.RoleGrantRecord("g1", RoleGrantState.ACTIVE, grant)
        replica.accept(AuthorityChanged(t1, user.id, 1, granted))
        replica.onSnapshotComplete(1)
        replica.observeHead(1)
        return replica
    }

    private fun lookup(
        ackId: String = IMPORTED_REF,
        who: Principal = user,
        limit: Int = 100,
        cursor: ChainCursor? = null,
    ) = AcknowledgementChainLookup(
        replica(),
        Locators(),
        records,
        IntegrityStatusQueryHandler(store),
        AuditedReads(audit),
        priorEvidence,
    ).lookup(t1, who, ackId, limit, cursor, context)

    private fun found(
        ackId: String = IMPORTED_REF,
        limit: Int = 100,
        cursor: ChainCursor? = null,
    ) = lookup(ackId = ackId, limit = limit, cursor = cursor).shouldBeInstanceOf<ChainLookupResult.Found>()

    private fun assertImportedChain(answer: ChainLookupResult.Found) {
        answer.ackId shouldBe IMPORTED_REF
        answer.imported shouldBe true
        answer.importedGaps shouldBe listOf(ImportedGap.DECISION_TRACE, ImportedGap.PACK_VERSION)
        answer.version shouldBe 1
        answer.items.map { it.kind } shouldBe
            listOf(ChainItemKind.ACKNOWLEDGEMENT, ChainItemKind.SOURCE_DOCUMENT_REFERENCE)
        answer.items.map { it.reference } shouldBe listOf(IMPORTED_REF, "INV-0042")
        answer.items.map { it.recordedAt } shouldBe listOf(importedAt, importedAt)
        answer.items.map { it.sequence } shouldBe listOf(1L, 2L)
        answer.items.map { it.packVersions } shouldBe listOf(emptyList(), emptyList())
        answer.nextCursor shouldBe null
    }

    @Test
    fun `INV-AC-28462 an imported reference answers the imported chain with the stored Doc UUID`() {
        val answer = found()
        assertImportedChain(answer)
        answer.docUuid shouldBe priorDoc
        answer.integrityStatus shouldBe IntegrityState.VERIFIED
        store.asked shouldBe listOf("ENT-9" to "2025-Q4")
    }

    @Test
    fun `INV-AC-28462 a record without a prior Doc UUID answers the nil UUID and NEVER_RUN for a period never run`() {
        imports = mapOf(IMPORTED_REF to record(IMPORTED_REF, null))
        store = Integrity(null)
        val answer = found()
        assertImportedChain(answer)
        answer.docUuid shouldBe nilDoc
        answer.integrityStatus shouldBe IntegrityState.NEVER_RUN
        store.asked shouldBe listOf("ENT-9" to "2025-Q4")
    }

    @Test
    fun `INV-AC-28462 a page cursor continues the order of the imported chain`() {
        val first = found(limit = 1)
        first.items.map { it.kind to it.sequence } shouldBe listOf(ChainItemKind.ACKNOWLEDGEMENT to 1L)
        first.nextCursor shouldBe ChainCursor(importedAt, ChainItemKind.ACKNOWLEDGEMENT, 0)
        val second = found(limit = 1, cursor = first.nextCursor)
        second.items.map { it.kind to it.sequence } shouldBe listOf(ChainItemKind.SOURCE_DOCUMENT_REFERENCE to 2L)
        second.nextCursor shouldBe null
        second.imported shouldBe true
        second.importedGaps shouldBe listOf(ImportedGap.DECISION_TRACE, ImportedGap.PACK_VERSION)
    }

    @Test
    fun `INV-AC-28462 a System reference answers as before with imported false and no gaps`() {
        val answer = found(ackId = SYSTEM_REF)
        answer.imported shouldBe false
        answer.importedGaps shouldBe emptyList()
        answer.items shouldBe listOf(systemItem)
        answer.docUuid shouldBe doc
        answer.version shouldBe 2
        store.asked shouldBe listOf("ENT-1" to "2026-Q1")
        calls shouldBe listOf("audit-begin", "locator", "records", "audit-end")
    }

    @Test
    fun `INV-AC-28462 a reference held by a System chain and an imported record answers the System chain`() {
        val answer = found(ackId = SHARED_REF)
        answer.imported shouldBe false
        answer.importedGaps shouldBe emptyList()
        answer.items shouldBe listOf(systemItem)
        answer.docUuid shouldBe doc
        calls shouldBe listOf("audit-begin", "locator", "records", "audit-end")
    }

    @Test
    fun `INV-AC-28462 an unknown reference answers NotFound and the integrity query is not asked`() {
        lookup(ackId = "NOPE") shouldBe ChainLookupResult.NotFound
        store.asked shouldBe emptyList()
        calls shouldBe listOf("audit-begin", "locator", "prior", "audit-end")
    }

    @Test
    fun `INV-AC-28462 a denied permission answers Forbidden and no port is read`() {
        lookup(who = noKeyUser) shouldBe ChainLookupResult.Forbidden
        calls shouldBe emptyList()
        audit.entries shouldBe emptyList()
        store.asked shouldBe emptyList()
    }

    @Test
    fun `INV-AC-28462 the imported read is inside the audited read that carries the acting user ID`() {
        found()
        calls shouldBe listOf("audit-begin", "locator", "prior", "audit-end")
        audit.entries.single().actor shouldBe "user-42"
    }

    private companion object {
        const val SINCE = "2026-01-01T00:00:00Z"
        const val SYSTEM_REF = "A1"
        const val IMPORTED_REF = "PRIOR-77"
        const val SHARED_REF = "BOTH-5"
    }
}
