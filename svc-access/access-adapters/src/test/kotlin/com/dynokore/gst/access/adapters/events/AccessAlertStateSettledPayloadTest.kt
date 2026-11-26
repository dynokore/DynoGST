package com.dynokore.gst.access.adapters.events

import com.dynokore.gst.access.application.alert.AlertState
import com.dynokore.gst.access.application.alert.OrphanAlertState
import com.dynokore.gst.access.application.alert.OrphanedApprovers
import com.dynokore.gst.access.application.grant.EntityDirectory
import com.dynokore.gst.access.domain.grant.EntityMembership
import com.dynokore.gst.access.domain.grant.EntityRef
import com.dynokore.gst.access.domain.grant.Scope
import com.dynokore.gst.access.domain.grant.TenantRef
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockDataProvider
import org.jooq.tools.jdbc.MockResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.platform.outboxandqueue.EntityRef as OutboxEntityRef

/**
 * AccessAlertStateSettled (INV-T-26786; INV-REQ-895): the check, the two alert publishers and the pinned payload
 * schema together. The version statement is answered by a stand-in that counts per bound key; the stored counter,
 * the rollback and the tenant isolation are properties of the database, not of this class.
 */
class AccessAlertStateSettledPayloadTest {
    private val e1 = EntityRef("E1")
    private val tenant = TenantId(UUID.randomUUID())
    private val mapper = JsonMapper.builder().build()
    private val events = CapturedEvents()
    private val statements = mutableListOf<Pair<String, List<Any?>>>()
    private val versions = mutableMapOf<List<Any?>, Long>()

    private val provider =
        MockDataProvider { context ->
            statements += context.sql() to context.bindings().toList()
            val key = context.bindings().filterIsInstance<String>()
            val next = versions.merge(key, 1L, Long::plus)!!
            val column = DSL.field(DSL.name("state_version"), SQLDataType.BIGINT)
            val create = DSL.using(SQLDialect.POSTGRES)
            val row = create.newRecord(column).also { it.value1(next) }
            arrayOf(MockResult(1, create.newResult(column).also { it.add(row) }))
        }

    private val tenants =
        object : TenantContext {
            override fun current() = tenant

            override fun currentActor() = "user:test"

            override fun <T> bind(
                tenant: TenantId,
                actor: String,
                block: () -> T,
            ): T = block()
        }

    private var approvers = 0
    private val open = mutableSetOf<EntityRef>()
    private val entityOf = AlertEntity { OutboxEntityRef(it.removePrefix("entity:")) }

    private val check =
        OrphanedApprovers(
            { _, _ -> approvers },
            { true },
            object : OrphanAlertState {
                override fun tryOpen(entity: EntityRef) = open.add(entity)

                override fun close(entity: EntityRef) = open.remove(entity)

                override fun openEntities(): Set<EntityRef> = open.toSet()
            },
            object : EntityDirectory {
                override fun membership(entity: EntityRef) = EntityMembership(TenantRef("T-1"), null)

                override fun entitiesCoveredBy(scope: Scope): Set<EntityRef> = setOf(e1)
            },
            AccessAlertOutbox(events, tenants, mapper, entityOf),
            Clock.fixed(Instant.parse("2026-11-21T08:30:00Z"), ZoneOffset.ofHours(8)),
            AccessAlertStateOutbox(
                DSL.using(MockConnection(provider), SQLDialect.POSTGRES),
                events,
                tenants,
                mapper,
                entityOf,
                Clock.fixed(Instant.parse("2026-11-21T08:30:00Z"), ZoneOffset.ofHours(8)),
            ),
        )

    private val schema =
        checkNotNull(
            javaClass.classLoader.getResourceAsStream(
                "gst/contracts/access/schemas/access-alert-state-settled-payload.schema.json",
            ),
        ).use { it.readBytes().toString(Charsets.UTF_8) }
            .let { SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(it) }

    private fun settledEvents() = events.appended.filter { it.event.type == AccessAlertStateOutbox.EVENT_TYPE }

    private fun evaluate(activeApprovers: Int) {
        approvers = activeApprovers
        check.afterChange(Scope.Entity(e1))
    }

    private fun data(appended: CapturedEvents.Appended): JsonNode = mapper.readTree(appended.event.dataJson)

    @Test
    fun `INV-AC-26782 expiry, new grant and expiry settle RAISED 1, CLEARED 2 and RAISED 3`() {
        evaluate(0)
        assertEquals(
            listOf(AccessAlertOutbox.EVENT_TYPE, AccessAlertStateOutbox.EVENT_TYPE),
            events.appended.map { it.event.type },
        )
        evaluate(1)
        evaluate(0)
        val settled = settledEvents().map { data(it) }
        assertEquals(
            listOf(AlertState.RAISED, AlertState.CLEARED, AlertState.RAISED).map { it.name },
            settled.map { it.get("state").stringValue() },
        )
        assertEquals(listOf(1L, 2L, 3L), settled.map { it.get("stateVersion").longValue() })
    }

    @Test
    fun `INV-AC-26782 each payload is the pinned schema's, with exactly its five members and no role member`() {
        evaluate(0)
        evaluate(1)
        settledEvents().forEach { appended ->
            assertTrue(schema.validate(appended.event.dataJson, InputFormat.JSON).isEmpty())
            val payload = data(appended)
            assertEquals(
                setOf("accCode", "entityRef", "state", "stateVersion", "settledAt"),
                payload.propertyNames().toSet(),
            )
            assertEquals("ACC-001", payload.get("accCode").stringValue())
            assertEquals("E1", payload.get("entityRef").stringValue())
            assertEquals("2026-11-21T08:30:00Z", payload.get("settledAt").stringValue())
            assertEquals(OutboxEntityRef("E1"), appended.context.entity)
            assertEquals("entity:E1", appended.context.aggregateKey)
        }
        assertEquals("com.dynokore.gst.access.AccessAlertStateSettled.v1", settledEvents().first().event.type)
    }

    @Test
    fun `INV-AC-26782 a payload with another code, state or version, or a member missing, does not validate`() {
        evaluate(0)
        val good = settledEvents().single().event.dataJson
        listOf(
            good.replace("ACC-001", "ACC-003"),
            good.replace("RAISED", "MAYBE"),
            good.replace("\"stateVersion\":1", "\"stateVersion\":0"),
            good.replace("\"entityRef\":\"E1\",", ""),
        ).forEach {
            assertTrue(it != good)
            assertTrue(schema.validate(it, InputFormat.JSON).isNotEmpty(), it)
        }
    }

    @Test
    fun `INV-AC-26782 nothing is appended and no version is taken when nothing opens or closes`() {
        evaluate(1)
        assertTrue(events.appended.isEmpty())
        assertTrue(statements.isEmpty())
        evaluate(0)
        val afterOpen = events.appended.size
        evaluate(0)
        assertEquals(afterOpen, events.appended.size)
        assertEquals(1, statements.size)
    }

    @Test
    fun `INV-AC-26782 settle appends CLEARED once for the state it closes`() {
        evaluate(0)
        check.settle(emptySet())
        check.settle(emptySet())
        assertEquals(
            listOf("RAISED", "CLEARED"),
            settledEvents().map { data(it).get("state").stringValue() },
        )
    }

    @Test
    fun `INV-AC-26782 the version is one upsert keyed by entity and code that returns the stored version`() {
        evaluate(0)
        val (sql, bindings) = statements.single()
        val normal = sql.lowercase().replace("\"", "")
        assertTrue(normal.startsWith("insert into access.orphan_alert_version"), sql)
        assertTrue(normal.contains("on conflict (tenant_id, entity_ref, acc_code) do update set state_version ="), sql)
        assertTrue(normal.contains("orphan_alert_version.state_version + ?"), sql)
        assertTrue(normal.contains("returning access.orphan_alert_version.state_version"), sql)
        assertEquals(listOf("E1", "ACC-001"), bindings.filterIsInstance<String>())
    }
}
