package com.dynokore.gst.payload.adapters.events

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.SignedBindings
import com.dynokore.gst.payload.adapters.persistence.JooqEntityConnections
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
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** INV-AC-31573: the route replica over real PostgreSQL as `payload_runtime` with a signed binding. */
class AccessPointRouteReplicaTest {
    private val tenant = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val c1 = "c1-" + UUID.randomUUID().toString().take(8)
    private val c2 = "c2-" + UUID.randomUUID().toString().take(8)
    private val e1 = "E1-" + UUID.randomUUID().toString().take(8)
    private val e2 = "E2-" + UUID.randomUUID().toString().take(8)
    private val e3 = "E3-" + UUID.randomUUID().toString().take(8)

    private class Replica(
        val handler: AccessPointRouteChangedHandler,
        val reader: JooqEntityConnections,
    )

    private fun <T> inTx(
        who: UUID = tenant,
        block: (Replica) -> T,
    ): T =
        PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, who)
            try {
                val store = JooqEntityConnections(DSL.using(c, SQLDialect.POSTGRES)) { who }
                block(Replica(AccessPointRouteChangedHandler(store), store))
            } finally {
                c.commit()
            }
        }

    private fun event(
        data: String,
        who: UUID = tenant,
    ) = Envelope(
        id = EventId("ev-1"),
        source = "/gst/test",
        type = "com.dynokore.gst.accesspoint.AccessPointRouteChanged.v1",
        subject = c1,
        time = Instant.parse("2026-12-02T10:00:00Z"),
        tenant = TenantId(who),
        entity = EntityRef("E-1"),
        docUuid = DocUuid(UUID.randomUUID()),
        transactionDate = LocalDate.of(2026, 12, 2),
        docSequence = 1,
        instanceId = "test-0",
        correlation = CorrelationId("corr-1"),
        causation = CausationId("cause-1"),
        dataJson = data,
    )

    private fun payload(
        connection: String,
        version: Int?,
        vararg entities: String,
        extra: String = "",
    ): String {
        val v = version?.let { ""","version":$it""" }.orEmpty()
        return """{"connectionRef":"$connection","entityRefs":[${entities.joinToString(",") { "\"$it\"" }}]$v$extra}"""
    }

    private fun apply(
        data: String,
        who: UUID = tenant,
    ) = inTx(who) { it.handler.handle(event(data, who)) }

    private fun of(
        entity: String,
        who: UUID = tenant,
    ) = inTx(who) { it.reader.connectionsOf(entity) }

    @Test
    fun `INV-AC-31573 a higher version replaces the whole list of its connection`() {
        apply(payload(c1, 1, e1, e2)) shouldBe HandleOutcome.APPLIED
        of(e1) shouldBe setOf(c1)
        of(e2) shouldBe setOf(c1)
        apply(payload(c1, 2, e2, e3)) shouldBe HandleOutcome.APPLIED
        of(e1) shouldBe emptySet()
        of(e2) shouldBe setOf(c1)
        of(e3) shouldBe setOf(c1)
    }

    @Test
    fun `INV-AC-31573 an equal or lower version changes nothing and answers IGNORED`() {
        apply(payload(c1, 2, e1)) shouldBe HandleOutcome.APPLIED
        apply(payload(c1, 2, e2, e3)) shouldBe HandleOutcome.IGNORED
        apply(payload(c1, 1, e2, e3)) shouldBe HandleOutcome.IGNORED
        of(e1) shouldBe setOf(c1)
        of(e2) shouldBe emptySet()
        of(e3) shouldBe emptySet()
    }

    @Test
    fun `INV-AC-31573 connectionsOf answers every connection that names the entity, empty for an unknown one`() {
        apply(payload(c1, 1, e1)) shouldBe HandleOutcome.APPLIED
        apply(payload(c2, 1, e1, e2)) shouldBe HandleOutcome.APPLIED
        of(e1) shouldBe setOf(c1, c2)
        of(e2) shouldBe setOf(c2)
        of(e3) shouldBe emptySet()
    }

    @Test
    fun `INV-AC-31573 an empty list is a higher version that clears the connection`() {
        apply(payload(c1, 1, e1)) shouldBe HandleOutcome.APPLIED
        apply(payload(c1, 2)) shouldBe HandleOutcome.APPLIED
        of(e1) shouldBe emptySet()
    }

    @Test
    fun `INV-AC-31573 another tenant's rows are never read or overwritten`() {
        apply(payload(c1, 5, e1)) shouldBe HandleOutcome.APPLIED
        of(e1, other) shouldBe emptySet()
        apply(payload(c1, 1, e2), other) shouldBe HandleOutcome.APPLIED
        of(e2, other) shouldBe setOf(c1)
        of(e2) shouldBe emptySet()
        of(e1) shouldBe setOf(c1)
    }

    @Test
    fun `INV-AC-31573 the acknowledgementRoute and additional properties are ignored`() {
        apply(payload(c1, 1, e1, extra = ""","acknowledgementRoute":"R-1","other":{"x":1}""")) shouldBe
            HandleOutcome.APPLIED
        of(e1) shouldBe setOf(c1)
    }

    @Test
    fun `INV-AC-31573 a malformed payload is a ContractViolation and stores nothing`() {
        val long = "x".repeat(41)
        listOf(
            "not json",
            "[]",
            """{"entityRefs":["$e1"],"version":1}""",
            """{"connectionRef":"$c1","version":1}""",
            payload(c1, null, e1),
            payload(c1, 0, e1),
            payload(c1, -1, e1),
            """{"connectionRef":"$c1","entityRefs":["$e1"],"version":"1"}""",
            """{"connectionRef":"$c1","entityRefs":["$e1"],"version":1.5}""",
            """{"connectionRef":"$c1","entityRefs":"$e1","version":1}""",
            payload("", 1, e1),
            payload("  ", 1, e1),
            payload(long, 1, e1),
            payload(c1, 1, ""),
            payload(c1, 1, " "),
            payload(c1, 1, e1, long),
            """{"connectionRef":"$c1","entityRefs":[1],"version":1}""",
        ).forEach { bad -> shouldThrow<ContractViolation> { apply(bad) } }
        of(e1) shouldBe emptySet()
        // a refused payload left no version row: version 1 is still accepted
        apply(payload(c1, 1, e1)) shouldBe HandleOutcome.APPLIED
    }

    @Test
    fun `INV-AC-31573 connectionsOf throws when the replica cannot be read`() {
        val closed = PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD)
        closed.close()
        val reader = JooqEntityConnections(DSL.using(closed, SQLDialect.POSTGRES)) { tenant }
        shouldThrow<Exception> { reader.connectionsOf(e1) }
    }

    @Test
    fun `INV-AC-31573 the reader filters by tenant itself without relying on row security`() {
        apply(payload(c1, 1, e1)) shouldBe HandleOutcome.APPLIED
        apply(payload(c2, 1, e1), other) shouldBe HandleOutcome.APPLIED
        // a superuser connection bypasses row security, so only the query's own tenant equality separates the rows
        PayloadDb.superuser().use { c ->
            val reader = JooqEntityConnections(DSL.using(c, SQLDialect.POSTGRES)) { tenant }
            reader.connectionsOf(e1) shouldBe setOf(c1)
            JooqEntityConnections(DSL.using(c, SQLDialect.POSTGRES)) { other }.connectionsOf(e1) shouldBe setOf(c2)
        }
    }
}
