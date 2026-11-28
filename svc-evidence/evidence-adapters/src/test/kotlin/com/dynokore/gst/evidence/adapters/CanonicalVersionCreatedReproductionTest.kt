package com.dynokore.gst.evidence.adapters

import com.dynokore.gst.evidence.adapters.events.CanonicalVersionCreatedHandler
import com.dynokore.gst.evidence.application.chain.AppliedRecord
import com.dynokore.gst.evidence.application.chain.AppliedStore
import com.dynokore.gst.evidence.application.chain.LocatorRecorder
import com.dynokore.gst.evidence.application.chain.LocatorStore
import com.dynokore.gst.evidence.application.chain.PendingRecord
import com.dynokore.gst.evidence.application.chain.PendingStore
import com.dynokore.gst.evidence.application.chain.RecordAppender
import com.dynokore.gst.evidence.application.chain.SubmissionIndexCategoryStore
import com.dynokore.gst.evidence.application.chain.SubmissionIndexRow
import com.dynokore.gst.evidence.application.chain.SubmissionIndexStore
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind.MAPPING
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind.SCOPE
import com.dynokore.gst.evidence.domain.chain.DocumentLocator
import com.dynokore.gst.evidence.domain.chain.RecordKind
import com.dynokore.platform.evidencestore.EvidenceLedger
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.platform.outboxandqueue.EntityRef as EventEntityRef

/** INV-AC-29346: the versions the handler records from the `packType` of the applied pack versions. */
class CanonicalVersionCreatedReproductionTest {
    private data class Call(
        val tenant: TenantId,
        val eventId: String,
        val docUuid: UUID,
        val version: Int,
        val kind: ReproductionVersionKind,
        val packVersion: String,
        val payloadSha256: String,
        val recordedAt: Instant,
    )

    private val tenant = TenantId(UUID.randomUUID())
    private val doc = UUID.randomUUID()
    private val now = Instant.parse("2026-01-15T08:00:00Z")
    private val calls = mutableListOf<Call>()
    private var locatorIsNew = true

    private var stored: DocumentLocator? = null
    private val locators =
        object : LocatorStore {
            override fun find(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ): DocumentLocator? = stored

            override fun insert(
                tenant: TenantId,
                eventId: String,
                locator: DocumentLocator,
                recordedAt: Instant,
            ): Boolean {
                stored = locator
                return locatorIsNew
            }

            override fun lock(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ) = Unit
        }
    private val pending =
        object : PendingStore {
            override fun insert(
                tenant: TenantId,
                record: PendingRecord,
            ) = true

            override fun unapplied(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ): List<PendingRecord> = emptyList()
        }
    private val applied =
        object : AppliedStore {
            override fun isApplied(
                tenant: TenantId,
                eventId: String,
            ) = false

            override fun insert(
                tenant: TenantId,
                record: AppliedRecord,
            ) = Unit
        }
    private val ledger =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(EvidenceLedger::class.java)) { _, _, _ ->
            error("not reached")
        } as EvidenceLedger
    private val index =
        object : SubmissionIndexStore {
            override fun upsertDocument(
                tenant: TenantId,
                row: SubmissionIndexRow,
            ) = true

            override fun markDespatched(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ) = false

            override fun upsertAcknowledgement(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
                ackId: String,
                acknowledgedAt: Instant,
            ): Boolean = false
        }
    private val categories =
        object : SubmissionIndexCategoryStore {
            override fun insertAll(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
                codes: Set<String>,
            ) = Unit
        }
    private val handler =
        CanonicalVersionCreatedHandler(
            LocatorRecorder(
                locators,
                RecordAppender(RecordKind.entries.associateWith { ledger }, locators, pending, applied),
                index,
                categories,
            ),
            { tenant, eventId, docUuid, version, kind, packVersion, payloadSha256, recordedAt ->
                calls += Call(tenant, eventId, docUuid, version, kind, packVersion, payloadSha256, recordedAt)
            },
            Clock.fixed(now, ZoneOffset.UTC),
        )

    /** Runs one version-2 event whose `appliedPackVersions` items are [items]. */
    private fun run(vararg items: String): HandleOutcome {
        calls.clear()
        val data =
            """{"docUuid":"$doc","version":2,"prescribedPeriodRef":"2026-Q1","transactionDate":"2026-01-15",""" +
                """"traceReference":"tr","appliedPackVersions":[${items.joinToString(",")}]}"""
        return handler.handle(
            Envelope(
                id = EventId("ev-1"),
                source = "/gst/canonical-svc",
                type = "com.dynokore.gst.canonical.CanonicalVersionCreated.v1",
                subject = "s",
                time = Instant.parse("2026-01-15T00:00:00Z"),
                tenant = tenant,
                entity = EventEntityRef("ENT-1"),
                docUuid = DocUuid(doc),
                transactionDate = LocalDate.of(2026, 1, 15),
                docSequence = 2,
                instanceId = "i-0",
                correlation = CorrelationId("c"),
                causation = CausationId("c"),
                dataJson = data,
            ),
        )
    }

    private fun item(
        type: String?,
        version: String? = "\"1.0.0\"",
        identifier: String = "pack-a",
    ): String {
        val members =
            listOfNotNull(
                """"packIdentifier":"$identifier"""",
                version?.let { """"version":$it""" },
                type?.let { """"packType":"$it"""" },
            )
        return members.joinToString(",", "{", "}")
    }

    private fun call(
        kind: ReproductionVersionKind,
        packVersion: String,
    ) = Call(tenant, "ev-1", doc, 2, kind, packVersion, "", now)

    @Test
    fun `INV-AC-29346 SCOPE and MAPPING items give exactly two records with an empty digest`() {
        run(
            item("SCOPE", "\"s-3\"", "sg-scope-rules"),
            item("MAPPING", "\"m-7\"", "sg-mapping-table"),
        ) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call(MAPPING, "m-7"), call(SCOPE, "s-3"))
    }

    @Test
    fun `INV-AC-29346 an MDE item records nothing`() {
        run(item("MDE")) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29346 items without a packType record nothing and the event is applied`() {
        run(item(null), item(null, identifier = "pack-b")) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29346 the type in other case records nothing`() {
        run(item("Scope")) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29346 the type with a trailing space records nothing`() {
        run(item("MAPPING ")) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29346 a packIdentifier named MAPPING without a packType records nothing`() {
        run(item(null, identifier = "MAPPING")) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29346 two different MAPPING versions record nothing for MAPPING and SCOPE is still recorded`() {
        run(item("MAPPING", "\"m-1\""), item("MAPPING", "\"m-2\""), item("SCOPE", "\"s-1\"")) shouldBe
            HandleOutcome.APPLIED
        calls shouldBe listOf(call(SCOPE, "s-1"))
    }

    @Test
    fun `INV-AC-29346 a MAPPING item without a version beside one with a version records nothing for MAPPING`() {
        run(item("MAPPING", "\"m-1\""), item("MAPPING", null)) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29346 two MAPPING items with the same version record once`() {
        run(item("MAPPING", "\"m-1\""), item("MAPPING", "\"m-1\"", "pack-b")) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call(MAPPING, "m-1"))
    }

    @Test
    fun `INV-AC-29346 a blank version records nothing for its type`() {
        run(item("MAPPING", "\"  \""), item("SCOPE", "\"s-1\"")) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call(SCOPE, "s-1"))
    }

    @Test
    fun `INV-AC-29346 a numeric version records nothing for its type`() {
        run(item("MAPPING", "7"), item("SCOPE", "\"s-1\"")) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call(SCOPE, "s-1"))
    }

    @Test
    fun `INV-AC-29346 a 65 character version records nothing for its type and 64 characters are recorded`() {
        run(item("MAPPING", "\"${"v".repeat(65)}\""), item("SCOPE", "\"${"w".repeat(64)}\"")) shouldBe
            HandleOutcome.APPLIED
        calls shouldBe listOf(call(SCOPE, "w".repeat(64)))
    }

    @Test
    fun `INV-AC-29346 a version with a NUL records nothing for its type and the event is applied`() {
        run(item("MAPPING", "\"m\\u00007\""), item("SCOPE", "\"s-1\"")) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call(SCOPE, "s-1"))
    }

    @Test
    fun `INV-AC-29346 a version with an unpaired surrogate records nothing and a surrogate pair is recorded`() {
        for (unpaired in listOf("\\ud800", "\\udc00")) {
            run(item("MAPPING", "\"m$unpaired\""), item("SCOPE", "\"s\\ud83d\\ude00\"")) shouldBe
                HandleOutcome.APPLIED
            calls shouldBe listOf(call(SCOPE, "s\uD83D\uDE00"))
            stored = null
        }
    }

    @Test
    fun `INV-AC-29346 a repeat of the event records nothing`() {
        locatorIsNew = false
        run(item("MAPPING"), item("SCOPE")) shouldBe HandleOutcome.IGNORED
        calls shouldBe emptyList()
    }
}
