package com.dynokore.gst.evidence.adapters

import com.dynokore.gst.evidence.adapters.events.LoggingSealSignals
import com.dynokore.gst.evidence.adapters.events.PayloadReadyHandler
import com.dynokore.gst.evidence.application.payload.HeldPayloadStore
import com.dynokore.gst.evidence.application.payload.ParkedDespatch
import com.dynokore.gst.evidence.application.payload.ParkedDespatchStore
import com.dynokore.gst.evidence.application.payload.PayloadQuarantineStore
import com.dynokore.gst.evidence.application.payload.QuarantineOrigin
import com.dynokore.gst.evidence.application.payload.SealedPayloadSink
import com.dynokore.gst.evidence.application.payload.TransmittedPayloadSealer
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionStore
import com.dynokore.gst.evidence.domain.payload.HeldPayload
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import com.dynokore.platform.outboxandqueue.EntityRef as EventEntityRef

/** INV-AC-29348: the Schematron version a PayloadReady states, recorded bound to the payload digest. */
class PayloadReadyReproductionTest {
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
    private val now = Instant.parse("2026-11-01T00:00:00Z")
    private val calls = mutableListOf<Call>()
    private val rows = mutableMapOf<Pair<UUID, Int>, HeldPayload>()

    private val held =
        object : HeldPayloadStore {
            override fun lock(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ) = Unit

            override fun insert(
                tenant: TenantId,
                eventId: String,
                held: HeldPayload,
                recordedAt: Instant,
            ): Boolean = rows.putIfAbsent(held.docUuid to held.version, held) == null

            override fun find(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ): HeldPayload? = rows[docUuid to version]

            override fun remove(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ) {
                rows.remove(docUuid to version)
            }
        }
    private val parked =
        object : ParkedDespatchStore {
            override fun park(
                tenant: TenantId,
                parked: ParkedDespatch,
            ) = true

            override fun parkedFor(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
            ): List<ParkedDespatch> = emptyList()
        }
    private val quarantine =
        object : PayloadQuarantineStore {
            override fun quarantine(
                tenant: TenantId,
                causedByEventId: String,
                held: HeldPayload,
                origin: QuarantineOrigin,
                recordedAt: Instant,
            ) = Unit
        }
    private val sink =
        object : SealedPayloadSink {
            override fun append(
                tenant: TenantId,
                docUuid: UUID,
                version: Int,
                eventId: String,
                content: ByteArray,
                arrivedAt: Instant,
            ) = Unit
        }
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val sealer =
        TransmittedPayloadSealer(held, parked, quarantine, sink, LoggingSealSignals(), clock)
    private val store =
        ReproductionVersionStore { tenant, eventId, docUuid, version, kind, packVersion, payloadSha256, recordedAt ->
            calls += Call(tenant, eventId, docUuid, version, kind, packVersion, payloadSha256, recordedAt)
        }
    private val handler = PayloadReadyHandler(sealer, store, clock)

    private val payload = "<Invoice>one</Invoice>"
    private val digest = sha(payload)

    private fun sha(text: String) =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    private fun event(
        id: String = "P-1",
        bytes: String = payload,
        sha: String = sha(bytes),
        key: String? = ""","regenerationKey":{"packVersions":[{"packRef":"schematron","version":"SCH-1"}]}""",
    ): Envelope {
        val b64 = Base64.getEncoder().encodeToString(bytes.toByteArray())
        return Envelope(
            id = EventId(id),
            source = "/gst/test",
            type = "com.dynokore.gst.payload.PayloadReady.v1",
            subject = "s",
            time = now,
            tenant = tenant,
            entity = EventEntityRef("ENT-3F2A9C"),
            docUuid = DocUuid(doc),
            transactionDate = LocalDate.of(2026, 1, 15),
            docSequence = 1,
            instanceId = "i-0",
            correlation = CorrelationId("corr-1"),
            causation = CausationId("cause-1"),
            dataJson =
                """{"docUuid":"$doc","version":2,"payloadBytes":"$b64","payloadSha256":"$sha"${key.orEmpty()}}""",
        )
    }

    private fun items(vararg items: String) = ""","regenerationKey":{"packVersions":[${items.joinToString(",")}]}"""

    private fun item(
        ref: String,
        version: String,
    ) = """{"packRef":"$ref","version":$version}"""

    private fun call(
        id: String,
        sha: String,
    ) = Call(tenant, id, doc, 2, ReproductionVersionKind.SCHEMATRON, "SCH-1", sha, now)

    private fun recordsNothing(key: String?) {
        handler.handle(event(key = key)) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29348 a stored payload records the version and its digest`() {
        handler.handle(event()) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call("P-1", digest))
    }

    @Test
    fun `INV-AC-29348 a duplicate payload records the version and its digest`() {
        handler.handle(event())
        calls.clear()
        handler.handle(event(id = "P-2")) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call("P-2", digest))
    }

    @Test
    fun `INV-AC-29348 a conflicting payload records the version under its own digest`() {
        handler.handle(event())
        calls.clear()
        val other = sha("<Invoice>two</Invoice>")
        handler.handle(event(id = "P-3", bytes = "<Invoice>two</Invoice>")) shouldBe HandleOutcome.APPLIED
        calls shouldBe listOf(call("P-3", other))
        (other == digest) shouldBe false
    }

    @Test
    fun `INV-AC-29348 a rejected payload records nothing`() {
        handler.handle(event(sha = sha("another"))) shouldBe HandleOutcome.APPLIED
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-29348 no regenerationKey records nothing`() = recordsNothing(null)

    @Test
    fun `INV-AC-29348 a malformed regenerationKey records nothing`() {
        recordsNothing(""","regenerationKey":"x"""")
        recordsNothing(""","regenerationKey":{"packVersions":{"packRef":"schematron"}}""")
    }

    @Test
    fun `INV-AC-29348 no packVersions records nothing`() = recordsNothing(""","regenerationKey":{}""")

    @Test
    fun `INV-AC-29348 only an MDE item records nothing`() = recordsNothing(items(item("MDE", """"SCH-1"""")))

    @Test
    fun `INV-AC-29348 the look-alike Schematron records nothing`() =
        recordsNothing(items(item("Schematron", """"SCH-1"""")))

    @Test
    fun `INV-AC-29348 the look-alike schematron-rules records nothing`() =
        recordsNothing(items(item("schematron-rules", """"SCH-1"""")))

    @Test
    fun `INV-AC-29348 two schematron items record nothing`() =
        recordsNothing(items(item("schematron", """"SCH-1""""), item("schematron", """"SCH-2"""")))

    @Test
    fun `INV-AC-29348 a blank version records nothing`() = recordsNothing(items(item("schematron", """"  """")))

    @Test
    fun `INV-AC-29348 a numeric version records nothing`() = recordsNothing(items(item("schematron", "7")))

    @Test
    fun `INV-AC-29348 a 65-character version records nothing`() =
        recordsNothing(items(item("schematron", """"${"v".repeat(65)}"""")))

    @Test
    fun `INV-AC-29348 a 64-character version is recorded whole`() {
        val v = "v".repeat(64)
        handler.handle(event(key = items(item("schematron", """"$v"""")))) shouldBe HandleOutcome.APPLIED
        calls.map { it.packVersion } shouldBe listOf(v)
    }
}
