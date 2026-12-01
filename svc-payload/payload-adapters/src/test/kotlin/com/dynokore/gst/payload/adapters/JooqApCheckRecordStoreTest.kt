package com.dynokore.gst.payload.adapters

import com.dynokore.gst.payload.adapters.audit.OutboxApCheckAudit
import com.dynokore.gst.payload.adapters.persistence.JooqApCheckRecordStore
import com.dynokore.gst.payload.application.apcheck.ApCheckAudit
import com.dynokore.gst.payload.application.apcheck.ApCheckAuthority
import com.dynokore.gst.payload.application.apcheck.ApCheckResult
import com.dynokore.gst.payload.application.apcheck.ApCheckUnitOfWork
import com.dynokore.gst.payload.application.apcheck.RecordApCheck
import com.dynokore.gst.payload.application.apcheck.VP_50_SET
import com.dynokore.gst.payload.domain.ApCheckRecord
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.auditlog.OutboxAuditWriter
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** The AP-check record use case with the real store and audit against PostgreSQL as `payload_runtime` (INV-T-31536). */
class JooqApCheckRecordStoreTest {
    private companion object {
        val AUDIT_CATALOGUE =
            EventCatalogue(
                listOf(
                    CatalogueEntry(
                        "com.dynokore.gst.platform.AuditEntryRecorded.v1",
                        "gst.platform.audit-entry-recorded.v1",
                        setOf(CatalogueEntry.EVERY_SERVICE),
                        contentTopic = false,
                        recordTopic = true,
                        retainedWhileResolvable = false,
                    ),
                ),
            )
        val INSTANT: Instant = Instant.parse("2026-12-02T01:02:03.123456Z")
        const val ENTITY = "E-001"
        const val OTHER_ENTITY = "E-002"
        const val CONNECTION = "C-1"
    }

    private val tenant = UUID.randomUUID()
    private val otherTenant = UUID.randomUUID()
    private val clock = Clock.fixed(INSTANT, ZoneOffset.UTC)

    private class TenantFixture(
        val id: UUID,
    ) : TenantContext {
        override fun current() = TenantId(id)

        override fun currentActor(): String? = "test"

        override fun <T> bind(
            tenant: TenantId,
            actor: String,
            block: () -> T,
        ): T = block()
    }

    private class Denied : ApCheckAuthority {
        val asked = mutableListOf<Triple<String, String, String>>()

        override fun holds(
            userId: String,
            permission: String,
            entityRef: String,
        ): Boolean {
            asked += Triple(userId, permission, entityRef)
            return false
        }
    }

    /** One connection, one transaction per `run`: commit when the block returns, rollback when it throws. */
    private fun <T> session(
        forTenant: UUID = tenant,
        failAudit: Boolean = false,
        block: (RecordApCheck, JooqApCheckRecordStore) -> T,
    ): T =
        PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, forTenant)
            val dsl = DSL.using(c, SQLDialect.POSTGRES)
            val store = JooqApCheckRecordStore(dsl) { forTenant }
            val real = realAudit(dsl, forTenant)
            val audit = if (failAudit) ApCheckAudit { _, _ -> error("audit write failed") } else real
            val unit =
                object : ApCheckUnitOfWork {
                    override fun <T> run(block: () -> T): T =
                        try {
                            block().also { c.commit() }
                        } catch (e: Throwable) {
                            c.rollback()
                            throw e
                        }
                }
            block(RecordApCheck({ _, p, _ -> p == VP_50_SET }, store, audit, unit, clock), store)
        }

    private fun realAudit(
        dsl: DSLContext,
        forTenant: UUID,
    ): ApCheckAudit {
        val writer: AuditWriter =
            OutboxAuditWriter(JdbcOutboxWriter(dsl, "payload", "payload-svc", "test-1", AUDIT_CATALOGUE, clock))
        return OutboxApCheckAudit(writer, TenantFixture(forTenant))
    }

    private fun count(sql: String): Int =
        PayloadDb.superuser().use { c ->
            c.prepareStatement(sql).use { p ->
                p.setObject(1, tenant)
                p.executeQuery().use { r -> r.next().let { r.getInt(1) } }
            }
        }

    private fun rows() = count("select count(*) from payload.ap_check_record where tenant_id = ?")

    private fun audits() =
        count(
            "select count(*) from payload.outbox where tenant_id = ? " +
                "and type = 'com.dynokore.gst.platform.AuditEntryRecorded.v1'",
        )

    @Test
    fun `INV-AC-31532 an allowed first call stores one row with the actor and the clock instant and one audit entry`() {
        val result = session { use, _ -> use.execute("U-1", ENTITY, CONNECTION) }
        result shouldBe ApCheckResult.Stored(ApCheckRecord(CONNECTION, "U-1", INSTANT))
        rows() shouldBe 1
        audits() shouldBe 1
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select data->>'actor', data->>'scope' from payload.outbox where tenant_id = ? " +
                        "and type = 'com.dynokore.gst.platform.AuditEntryRecorded.v1'",
                ).use { p ->
                    p.setObject(1, tenant)
                    p.executeQuery().use { r ->
                        r.next() shouldBe true
                        r.getString(1) shouldBe "U-1"
                        r.getString(2) shouldBe "$ENTITY:$CONNECTION"
                    }
                }
        }
    }

    @Test
    fun `INV-AC-31532 a repeat by another user returns the first row unchanged and adds no row and no audit entry`() {
        session { use, _ -> use.execute("U-1", ENTITY, CONNECTION) }
        val repeat = session { use, _ -> use.execute("U-2", ENTITY, CONNECTION) }
        repeat shouldBe ApCheckResult.Stored(ApCheckRecord(CONNECTION, "U-1", INSTANT))
        rows() shouldBe 1
        audits() shouldBe 1
        session { _, store -> store.find(ENTITY, CONNECTION) } shouldBe ApCheckRecord(CONNECTION, "U-1", INSTANT)
    }

    @Test
    fun `INV-AC-31532 a denied call stores nothing and decides vp-50 set on the entity`() {
        val denied = Denied()
        val result =
            PayloadDb.connect(PayloadDb.RUNTIME, PayloadDb.RUNTIME_PASSWORD).use { c ->
                c.autoCommit = false
                SignedBindings.bind(c, tenant)
                val dsl = DSL.using(c, SQLDialect.POSTGRES)
                val unit =
                    object : ApCheckUnitOfWork {
                        override fun <T> run(block: () -> T): T = block().also { c.commit() }
                    }
                RecordApCheck(denied, JooqApCheckRecordStore(dsl) { tenant }, realAudit(dsl, tenant), unit, clock)
                    .execute("U-1", ENTITY, CONNECTION)
            }
        result shouldBe ApCheckResult.Forbidden
        denied.asked shouldBe listOf(Triple("U-1", "vp-50.set", ENTITY))
        rows() shouldBe 0
        audits() shouldBe 0
    }

    @Test
    fun `INV-AC-31532 a failing audit write stores nothing`() {
        shouldThrow<IllegalStateException> {
            session(failAudit = true) { use, _ -> use.execute("U-1", ENTITY, CONNECTION) }
        }
        rows() shouldBe 0
        audits() shouldBe 0
    }

    @Test
    fun `INV-AC-31532 find and existsForEntity answer nothing for another entity or another tenant`() {
        session { use, _ -> use.execute("U-1", ENTITY, CONNECTION) }
        session { _, store ->
            store.find(ENTITY, CONNECTION) shouldBe ApCheckRecord(CONNECTION, "U-1", INSTANT)
            store.existsForEntity(ENTITY) shouldBe true
            store.find(OTHER_ENTITY, CONNECTION) shouldBe null
            store.existsForEntity(OTHER_ENTITY) shouldBe false
            store.find(ENTITY, "C-2") shouldBe null
        }
        session(forTenant = otherTenant) { _, store ->
            store.find(ENTITY, CONNECTION) shouldBe null
            store.existsForEntity(ENTITY) shouldBe false
        }
    }

    @Test
    fun `the runtime role can neither update nor delete a record`() {
        session { use, _ -> use.execute("U-1", ENTITY, CONNECTION) }
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select has_table_privilege('payload_runtime', 'payload.ap_check_record', 'UPDATE'), " +
                        "has_table_privilege('payload_runtime', 'payload.ap_check_record', 'DELETE')",
                ).use { p ->
                    p.executeQuery().use { r ->
                        r.next() shouldBe true
                        r.getBoolean(1) shouldBe false
                        r.getBoolean(2) shouldBe false
                    }
                }
        }
    }
}
