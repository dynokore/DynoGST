package com.dynokore.platform.outboxandqueue

import com.dynokore.platform.tenancykernel.TenantId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The envelope accepts the tenant-wide entity for a sixth exact domain type, UnreviewedActivationRecorded of the
 * rules package (owner ruling, chat 2026-12-01, option A; INV-REQ-1162, INV-AC-31271), still under a real tenant.
 */
class TenantWideUnreviewedActivationRecordedEventTest {
    private val json = EnvelopeJson()
    private val tenant = TenantId(UUID.randomUUID())

    private fun envelope(
        type: String,
        source: String = SOURCE,
        tenant: TenantId = this.tenant,
        entity: EntityRef = EntityRef.TENANT_WIDE,
    ) = Envelope(
        id = EventId(UuidV7().next(Instant.parse("2026-10-01T00:00:00Z")).toString()),
        source = source,
        type = type,
        subject = "pack-1",
        time = Instant.parse("2026-10-01T00:00:00Z"),
        tenant = tenant,
        entity = entity,
        docUuid = null,
        transactionDate = LocalDate.of(2026, 9, 30),
        docSequence = null,
        instanceId = "rules-svc-1",
        correlation = CorrelationId("c"),
        causation = CausationId("k"),
        dataJson = """{"version":1}""",
    )

    /** The wire text of the accepted type, without entityref, with its type replaced. */
    private fun record(type: String) = json.write(envelope(ALLOWED)).replace("\"$ALLOWED\"", "\"$type\"")

    @Test
    fun `INV-AC-31271 the exact type with a real tenant round-trips tenant-wide without entityref`() {
        val written = envelope(ALLOWED)
        val text = json.write(written)
        assertFalse(text.contains("entityref") || text.contains("00000000-0000"), text)
        assertEquals(written, json.read(text))
        assertEquals(EntityRef.TENANT_WIDE, json.read(text).entity)
        assertEquals(tenant, json.read(text).tenant)
        assertTrue(Envelope.allowsTenantWide(ALLOWED))
        assertFalse(Envelope.isPlatformType(ALLOWED))
    }

    @Test
    fun `INV-AC-31271 the exact type is admitted from any source because the ruling names the type only`() {
        OTHER_SOURCES.forEach { source ->
            assertTrue(Envelope.allowsTenantWide(ALLOWED, source), source)
            val written = envelope(ALLOWED, source)
            assertEquals(written, json.read(json.write(written)), source)
        }
    }

    @Test
    fun `INV-AC-31271 the exact type keeps a registered entity and writes entityref`() {
        val written = envelope(ALLOWED, entity = EntityRef("entity-1"))
        val text = json.write(written)
        assertTrue(text.contains("\"entityref\":\"entity-1\""), text)
        assertEquals(written, json.read(text))
    }

    @Test
    fun `INV-AC-31271 the exact type is refused under the platform tenant`() {
        assertThrows(IllegalArgumentException::class.java) { envelope(ALLOWED, tenant = TenantId.PLATFORM) }
        assertThrows(IllegalArgumentException::class.java) {
            envelope(ALLOWED, tenant = TenantId.PLATFORM, entity = EntityRef.PLATFORM)
        }
        // On the wire a record without tenantid is a platform record: this type is not one.
        val tenantless = record(ALLOWED).replace("\"tenantid\":\"${tenant.value}\",", "")
        assertFalse(tenantless.contains("tenantid"), tenantless)
        assertThrows(ContractViolation::class.java) { json.read(tenantless) }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @MethodSource("refusedTypes")
    fun `INV-AC-31271 a look-alike is refused at construction with the tenant-wide entity`(type: String) {
        assertFalse(Envelope.allowsTenantWide(type), type)
        assertFalse(Envelope.allowsTenantWide(type, SOURCE), type)
        assertThrows(IllegalArgumentException::class.java, { envelope(type) }, type)
    }

    @Test
    fun `INV-AC-31271 a record of the exact type without entityref is read tenant-wide`() {
        val text = record(ALLOWED)
        assertFalse(text.contains("entityref"), text)
        assertEquals(EntityRef.TENANT_WIDE, json.read(text).entity)
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @MethodSource("refusedTypes")
    fun `INV-AC-31271 a record of a look-alike without entityref is refused`(type: String) {
        // Built from a record of a platform type, so this case does not depend on the sixth type being accepted.
        val text = json.write(envelope(PLATFORM_TYPE)).replace("\"$PLATFORM_TYPE\"", "\"$type\"")
        assertTrue(text.contains("\"$type\"") && !text.contains("entityref"), text)
        val refusal = assertThrows(ContractViolation::class.java, { json.read(text) }, type)
        assertTrue(refusal.message!!.contains("entityref is required"), "$type: ${refusal.message}")
    }

    @Test
    fun `INV-AC-31271 the five earlier types and the one pair behave as before`() {
        TenantWideEvidenceMessageRequestedEventTest.FIVE_TYPES.forEach { type ->
            assertTrue(Envelope.allowsTenantWide(type), type)
            val written = envelope(type)
            assertEquals(written, json.read(json.write(written)), type)
        }
        val pair = TenantWideEvidenceMessageRequestedEventTest.ALLOWED
        val written = envelope(pair, TenantWideEvidenceMessageRequestedEventTest.SOURCE)
        assertEquals(written, json.read(json.write(written)))
        assertFalse(Envelope.allowsTenantWide(pair, SOURCE))
        assertThrows(IllegalArgumentException::class.java) { envelope(pair, SOURCE) }
    }

    companion object {
        const val ALLOWED = "com.dynokore.gst.rules.UnreviewedActivationRecorded.v1"
        const val SOURCE = "/gst/rules-svc"
        private const val PLATFORM_TYPE = "com.dynokore.gst.platform.AuditEntryRecorded.v1"
        val OTHER_SOURCES = listOf("/gst/evidence-svc", "/gst/access-svc", "/gst/rules-svcx")

        /** Well-formed event types that are not the sixth exact type. */
        val REFUSED_TYPES =
            listOf(
                "com.dynokore.gst.rules.UnreviewedActivationRecordedX.v1",
                "com.dynokore.gst.rules.unreviewedActivationRecorded.v1",
                "com.dynokore.gst.rules.UnreviewedActivationRecorded.v2",
                "com.dynokore.gst.tenancy.UnreviewedActivationRecorded.v1",
                "com.dynokore.gst.platform.UnreviewedActivationRecorded.v1",
                "com.dynokore.gst.rules.MappingPackActivated.v1",
            )

        @JvmStatic
        fun refusedTypes() = REFUSED_TYPES
    }
}

/**
 * INV-AC-31271 on PostgreSQL: the outbox writer stores the sixth exact type tenant-wide under its real tenant and
 * writes no row for a look-alike or the platform tenant. The service is a catalogued producer of every type, so
 * each refusal is the writer's entity rule and not the producer list.
 */
@Tag("integration")
class TenantWideUnreviewedActivationRecordedEventIT {
    private val tenantWide = "00000000-0000-0000-0000-000000000000"

    private fun catalogue(): EventCatalogue {
        val types =
            listOf(TenantWideUnreviewedActivationRecordedEventTest.ALLOWED) +
                TenantWideUnreviewedActivationRecordedEventTest.REFUSED_TYPES
        val yaml =
            "topics:\n" +
                types
                    .mapIndexed { i, type ->
                        "  - topic: gst.rules.t$i.v1\n    event_type: $type\n    content_topic: true\n" +
                            "    retained_while_resolvable: false\n    record_topic: false\n" +
                            "    producers:\n      - rules-svc\n    subscribers:\n      - submission-svc\n"
                    }.joinToString("")
        return TopicsYamlCatalogue.parse(yaml)
    }

    private fun context(tenant: TenantId) =
        EventContext(
            tenant = tenant,
            entity = if (tenant.isPlatform) EntityRef.PLATFORM else EntityRef.TENANT_WIDE,
            docUuid = null,
            transactionDate = LocalDate.of(2026, 9, 30),
            aggregateKey = "pack-1",
            aggregateVersion = 1,
            correlation = CorrelationId("corr"),
            causation = CausationId("cmd"),
        )

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-31271 the writer stores the exact type tenant-wide and refuses every look-alike`(image: String) {
        OutboxHarness(image).use { harness ->
            val rules = ServiceKit(harness, "payload", "rules-svc", catalogue())
            val tenant = UUID.randomUUID()
            val allowed = TenantWideUnreviewedActivationRecordedEventTest.ALLOWED

            TenantWideUnreviewedActivationRecordedEventTest.REFUSED_TYPES.forEach { type ->
                val refusal =
                    assertThrows(EmissionNotPermitted::class.java, {
                        rules.inTx(tenant) {
                            rules.writer.append(listOf(OutboundEvent(type, "{}")), context(TenantId(tenant)))
                        }
                    }, type)
                assertTrue(refusal.message!!.contains("cannot carry the tenant-wide entity"), refusal.message)
                assertEquals(0, harness.count("select count(*) from payload.outbox"), type)
            }
            assertThrows(EmissionNotPermitted::class.java) {
                rules.inPlatformTx {
                    rules.writer.append(listOf(OutboundEvent(allowed, "{}")), context(TenantId.PLATFORM))
                }
            }
            assertEquals(0, harness.count("select count(*) from payload.outbox"))

            rules.inTx(tenant) {
                rules.writer.append(listOf(OutboundEvent(allowed, "{}")), context(TenantId(tenant)))
            }
            assertEquals(
                1,
                harness.count(
                    "select count(*) from payload.outbox where entity_ref = '$tenantWide' " +
                        "and tenant_id = '$tenant' and type = '$allowed'",
                ),
            )
            assertEquals(1, harness.count("select count(*) from payload.outbox"))
        }
    }
}
