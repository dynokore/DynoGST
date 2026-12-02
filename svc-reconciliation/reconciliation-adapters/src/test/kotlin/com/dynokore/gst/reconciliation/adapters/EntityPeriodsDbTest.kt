package com.dynokore.gst.reconciliation.adapters

import com.dynokore.gst.reconciliation.adapters.events.PeriodRecordsChangedHandler
import com.dynokore.gst.reconciliation.adapters.persistence.JooqEntityPeriods
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * INV-AC-27451 at the database (INV-T-27456): the period records of an entity from `PeriodRecordsChanged` over a real
 * PostgreSQL schema with the runtime login and the tenant bound; no fakes.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class EntityPeriodsDbTest {
    private val t1 = UUID.randomUUID()
    private val t2 = UUID.randomUUID()
    private val fixedNow = Instant.parse("2026-12-02T03:04:05Z")
    private val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    private fun <T> inTenant(
        tenant: UUID,
        block: (JooqEntityPeriods) -> T,
    ): T =
        ReconciliationDb.connect(ReconciliationDb.RUNTIME, ReconciliationDb.RUNTIME_PASSWORD).use { connection ->
            connection.autoCommit = false
            SignedBindings.bind(connection, tenant)
            try {
                block(JooqEntityPeriods(DSL.using(connection, SQLDialect.POSTGRES), clock)).also { connection.commit() }
            } catch (e: Exception) {
                connection.rollback()
                throw e
            }
        }

    private fun handle(
        data: String,
        tenant: UUID = t1,
    ): HandleOutcome = inTenant(tenant) { PeriodRecordsChangedHandler(it).handle(envelope(tenant, data)) }

    private fun payload(
        entity: String,
        version: String,
        vararg periods: String,
    ) = """{"entityRef":"$entity","version":$version,"periods":[${periods.joinToString(",")}]}"""

    private fun period(
        ref: String,
        start: String = "2026-01-01",
        end: String = "2026-03-31",
    ) = """{"periodRef":"$ref","periodStart":"$start","periodEnd":"$end"}"""

    private fun end(
        entity: String,
        ref: String,
        tenant: UUID = t1,
    ): LocalDate? = inTenant(tenant) { it.periodEnd(tenant.toString(), entity, ref) }

    private fun envelope(
        tenant: UUID,
        data: String,
    ) = Envelope(
        id = EventId(UUID.randomUUID().toString()),
        source = "/gst/tenancy-svc",
        type = "com.dynokore.gst.tenancy.PeriodRecordsChanged.v1",
        subject = "E1",
        time = Instant.parse("2026-12-02T01:00:00Z"),
        tenant = TenantId(tenant),
        entity = EntityRef("E1"),
        docUuid = DocUuid(UUID.randomUUID()),
        transactionDate = LocalDate.of(2026, 12, 2),
        docSequence = 1,
        instanceId = "tenancy-svc-0",
        correlation = CorrelationId("corr-1"),
        causation = CausationId("cause-1"),
        dataJson = data,
    )

    private fun count(sql: String): Long =
        ReconciliationDb.superuser().use { c: Connection ->
            c.createStatement().use { s ->
                s.executeQuery(sql).use {
                    it.next()
                    it.getLong(1)
                }
            }
        }

    private fun rejected(
        data: String,
        entity: String = "E-REJ",
    ) {
        shouldThrow<ContractViolation> { handle(data) }
        count("select count(*) from reconciliation.entity_period_set where entity_ref = '$entity'") shouldBe 0L
    }

    @Test
    fun `INV-AC-27451 a valid event is readable by its tenant only and an unknown periodRef answers none`() {
        handle(payload("E-A", "1", period("2026-Q1"), period("2026-Q2", "2026-04-01", "2026-06-30"))) shouldBe
            HandleOutcome.APPLIED
        end("E-A", "2026-Q1") shouldBe LocalDate.parse("2026-03-31")
        end("E-A", "2026-Q2") shouldBe LocalDate.parse("2026-06-30")
        end("E-A", "2026-Q9") shouldBe null
        end("E-other", "2026-Q1") shouldBe null
        end("E-A", "2026-Q1", t2) shouldBe null
    }

    @Test
    fun `INV-AC-27451 a higher version replaces the whole set and a superseded period is gone`() {
        handle(payload("E-B", "1", period("P1"), period("P2", "2026-04-01", "2026-06-30"))) shouldBe
            HandleOutcome.APPLIED
        handle(
            payload("E-B", "2", period("P1", "2026-01-01", "2026-02-28"), period("P3", "2026-07-01", "2026-09-30")),
        ) shouldBe
            HandleOutcome.APPLIED
        end("E-B", "P1") shouldBe LocalDate.parse("2026-02-28")
        end("E-B", "P2") shouldBe null
        end("E-B", "P3") shouldBe LocalDate.parse("2026-09-30")
    }

    @Test
    fun `INV-AC-27451 equal and lower versions change nothing`() {
        handle(payload("E-C", "5", period("P1"))) shouldBe HandleOutcome.APPLIED
        handle(payload("E-C", "5", period("P1", "2026-01-01", "2026-01-31"), period("P2"))) shouldBe
            HandleOutcome.IGNORED
        handle(payload("E-C", "4", period("P1", "2026-01-01", "2026-01-15"))) shouldBe HandleOutcome.IGNORED
        end("E-C", "P1") shouldBe LocalDate.parse("2026-03-31")
        end("E-C", "P2") shouldBe null
    }

    @Test
    fun `INV-AC-27451 the same entity of another tenant is a separate set`() {
        handle(payload("E-D", "3", period("P1"))) shouldBe HandleOutcome.APPLIED
        handle(payload("E-D", "1", period("P1", "2026-01-01", "2026-02-01")), t2) shouldBe HandleOutcome.APPLIED
        end("E-D", "P1") shouldBe LocalDate.parse("2026-03-31")
        end("E-D", "P1", t2) shouldBe LocalDate.parse("2026-02-01")
    }

    @Test
    fun `INV-AC-27451 received_at is the injected clock instant`() {
        handle(payload("E-T", "1", period("P1"))) shouldBe HandleOutcome.APPLIED
        ReconciliationDb.superuser().use { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "select received_at from reconciliation.entity_period_set where entity_ref = 'E-T'",
                    ).use {
                        it.next()
                        it.getObject(1, java.time.OffsetDateTime::class.java).toInstant() shouldBe fixedNow
                    }
            }
        }
    }

    @Test
    fun `INV-AC-27451 handling writes no outbox row`() {
        val before = count("select count(*) from reconciliation.outbox")
        handle(payload("E-O", "1", period("P1"))) shouldBe HandleOutcome.APPLIED
        handle(payload("E-O", "1", period("P1"))) shouldBe HandleOutcome.IGNORED
        count("select count(*) from reconciliation.outbox") shouldBe before
    }

    @Test
    fun `INV-AC-27451 a non-JSON payload is a contract violation and stores nothing`() = rejected("not json")

    @Test
    fun `INV-AC-27451 a blank entityRef is a contract violation`() = rejected(payload("  ", "1", period("P1")), "  ")

    @Test
    fun `INV-AC-27451 an entityRef of 65 characters is a contract violation and 64 is stored`() {
        val long = "e".repeat(65)
        rejected(payload(long, "1", period("P1")), long)
        handle(payload("e".repeat(64), "1", period("P1"))) shouldBe HandleOutcome.APPLIED
    }

    @Test
    fun `INV-AC-27451 a version that is not an integer or is below 1 is a contract violation`() {
        rejected(payload("E-V", "0", period("P1")))
        rejected(payload("E-V", "-3", period("P1")))
        rejected(payload("E-V", "1.5", period("P1")))
        rejected(payload("E-V", "\"2\"", period("P1")))
        rejected("""{"entityRef":"E-V","periods":[${period("P1")}]}""")
    }

    @Test
    fun `INV-AC-27451 periods that are not an array of 1 to 600 items are a contract violation`() {
        rejected("""{"entityRef":"E-P","version":1,"periods":{}}""")
        rejected(payload("E-P", "1"))
        rejected(payload("E-P", "1", *Array(601) { period("P$it") }))
        handle(payload("E-P600", "1", *Array(600) { period("P$it") })) shouldBe HandleOutcome.APPLIED
    }

    @Test
    fun `INV-AC-27451 a period without periodRef or with a non-ISO date is a contract violation`() {
        rejected(payload("E-I", "1", """{"periodStart":"2026-01-01","periodEnd":"2026-03-31"}"""))
        rejected(payload("E-I", "1", """{"periodRef":"","periodStart":"2026-01-01","periodEnd":"2026-03-31"}"""))
        rejected(payload("E-I", "1", period("P1", "01/01/2026", "2026-03-31")))
        rejected(payload("E-I", "1", period("P1", "2026-01-01", "2026-02-30")))
        rejected(payload("E-I", "1", """{"periodRef":"P1","periodStart":"2026-01-01"}"""))
    }

    @Test
    fun `INV-AC-27451 a periodEnd before periodStart is a contract violation`() =
        rejected(payload("E-R", "1", period("P1", "2026-03-31", "2026-01-01")))

    @Test
    fun `INV-AC-27451 a repeated periodRef is a contract violation`() =
        rejected(payload("E-X", "1", period("P1"), period("P1", "2026-04-01", "2026-06-30")))

    @Test
    fun `INV-AC-27451 unknown members are ignored`() {
        handle(
            """{"entityRef":"E-U","version":1,"extra":1,"periods":[""" +
                """{"periodRef":"P1","periodStart":"2026-01-01","periodEnd":"2026-03-31","note":"x"}]}""",
        ) shouldBe HandleOutcome.APPLIED
        end("E-U", "P1") shouldBe LocalDate.parse("2026-03-31")
    }
}
