package com.dynokore.gst.evidence.adapters

import com.dynokore.gst.evidence.adapters.persistence.ChainWiring
import com.dynokore.gst.evidence.adapters.persistence.JooqReproductionVersionStore
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.DocUuid
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import com.dynokore.platform.outboxandqueue.EntityRef as EventEntityRef

/** INV-AC-29346: the rows of `evidence.reproduction_version`. */
class ReproductionVersionDbTest {
    private val t1 = UUID.randomUUID()
    private val t2 = UUID.randomUUID()
    private val doc = UUID.randomUUID()

    /** One transaction as [user], bound to [tenant]; it commits unless [commit] is false. */
    private fun <T> tx(
        tenant: UUID,
        user: String = EvidenceDb.RUNTIME,
        password: String = EvidenceDb.RUNTIME_PASSWORD,
        commit: Boolean = true,
        block: (Connection, DSLContext) -> T,
    ): T =
        EvidenceDb.connect(user, password).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, tenant)
            val result = block(c, DSL.using(c, SQLDialect.POSTGRES))
            if (commit) c.commit() else c.rollback()
            result
        }

    private fun DSLContext.handle(eventId: String): HandleOutcome {
        val data =
            """{"docUuid":"$doc","version":1,"prescribedPeriodRef":"2026-Q1","transactionDate":"2026-01-15",""" +
                """"traceReference":"tr","appliedPackVersions":[""" +
                """{"packIdentifier":"sg-mapping","version":"m-7","packType":"MAPPING"},""" +
                """{"packIdentifier":"sg-scope","version":"s-3","packType":"SCOPE"}]}"""
        return ChainWiring.locatorHandler(this).handle(
            Envelope(
                id = EventId(eventId),
                source = "/gst/canonical-svc",
                type = "com.dynokore.gst.canonical.CanonicalVersionCreated.v1",
                subject = "s",
                time = Instant.parse("2026-01-15T00:00:00Z"),
                tenant = TenantId(t1),
                entity = EventEntityRef("ENT-1"),
                docUuid = DocUuid(doc),
                transactionDate = LocalDate.of(2026, 1, 15),
                docSequence = 1,
                instanceId = "i-0",
                correlation = CorrelationId("c"),
                causation = CausationId("c"),
                dataJson = data,
            ),
        )
    }

    /** (tenant, kind, pack version, digest, event) of every row of the document that the connection can read. */
    private fun DSLContext.versionRows(): List<List<Any?>> =
        resultQuery(
            "select tenant_id, kind, pack_version, payload_sha256, source_event_id " +
                "from evidence.reproduction_version where doc_uuid = ? order by kind, payload_sha256",
            doc,
        ).fetch()
            .map { it.intoList() }

    private fun DSLContext.locatorCount(): Int =
        resultQuery("select count(*) from evidence.document_locator where doc_uuid = ?", doc)
            .fetchSingle()
            .get(0, Int::class.java)

    private val handled =
        listOf(
            listOf<Any?>(t1, "MAPPING", "m-7", "", "e1"),
            listOf<Any?>(t1, "SCOPE", "s-3", "", "e1"),
        )

    private fun DSLContext.insert(
        eventId: String,
        packVersion: String,
    ) = JooqReproductionVersionStore(this).insert(
        TenantId(t1),
        eventId,
        doc,
        1,
        ReproductionVersionKind.MAPPING,
        packVersion,
        "",
        Instant.parse("2026-01-15T00:00:00Z"),
    )

    private fun insertSql(
        tenant: UUID = t1,
        version: Int = 1,
        kind: String = "MAPPING",
        packVersion: String = "v",
        digest: String = "",
    ) = "insert into evidence.reproduction_version (tenant_id, doc_uuid, version, kind, pack_version, " +
        "payload_sha256, source_event_id, recorded_at) values ('$tenant', '${UUID.randomUUID()}', $version, " +
        "'$kind', '$packVersion', '$digest', 'e', now())"

    private fun failure(
        c: Connection,
        sql: String,
    ): SQLException =
        runCatching { c.createStatement().use { it.execute(sql) } }.exceptionOrNull() as? SQLException
            ?: error("not refused: $sql")

    private fun refusedAsRuntime(
        tenant: UUID,
        sql: String,
    ): SQLException = tx(tenant, commit = false) { c, _ -> failure(c, sql) }

    @Test
    fun `INV-AC-29346 the handler of ChainWiring stores the locator and the two rows in its transaction`() {
        tx(t1) { _, dsl -> dsl.handle("e1") } shouldBe HandleOutcome.APPLIED
        tx(t1) { _, dsl -> dsl.locatorCount() to dsl.versionRows() } shouldBe (1 to handled)
    }

    @Test
    fun `INV-AC-29346 a rolled back transaction leaves neither locator nor row`() {
        tx(t1, commit = false) { _, dsl ->
            dsl.handle("e1")
            dsl.locatorCount() to dsl.versionRows()
        } shouldBe (1 to handled)
        tx(t1) { _, dsl -> dsl.locatorCount() to dsl.versionRows() } shouldBe (0 to emptyList<List<Any?>>())
    }

    @Test
    fun `INV-AC-29346 a repeat insert leaves one row with the first value`() {
        tx(t1) { _, dsl -> dsl.insert("e1", "m-1") }
        tx(t1) { _, dsl -> dsl.insert("e2", "m-2") }
        tx(t1) { _, dsl -> dsl.versionRows() } shouldBe listOf(listOf<Any?>(t1, "MAPPING", "m-1", "", "e1"))
    }

    @Test
    fun `INV-AC-29346 evidence_runtime is refused update delete and truncate`() {
        tx(t1) { _, dsl -> dsl.insert("e1", "m-1") }
        MUTATIONS.forEach { sql -> withClue(sql) { refusedAsRuntime(t1, sql).sqlState shouldBe "42501" } }
        tx(t1) { _, dsl -> dsl.versionRows() } shouldBe listOf(listOf<Any?>(t1, "MAPPING", "m-1", "", "e1"))
    }

    @Test
    fun `INV-AC-29346 the immutability trigger raises CS-22 for update delete and truncate`() {
        tx(t1) { _, dsl -> dsl.insert("e1", "m-1") }
        MUTATIONS.forEach { sql ->
            EvidenceDb.superuser().use { c ->
                c.autoCommit = false
                withClue(sql) { failure(c, sql).message.orEmpty() shouldContain "CS-22" }
                c.rollback()
            }
        }
    }

    @Test
    fun `INV-AC-29346 a connection bound to another tenant reads no row and cannot insert for the first`() {
        tx(t1) { _, dsl -> dsl.handle("e1") }
        tx(t2) { _, dsl -> dsl.versionRows() } shouldBe emptyList<List<Any?>>()
        refusedAsRuntime(t2, insertSql(tenant = t1)).sqlState shouldBe "42501"
    }

    @Test
    fun `INV-AC-29346 row level security also binds the owner of the table`() {
        tx(t1) { _, dsl -> dsl.handle("e1") }
        tx(t2, EvidenceDb.MIGRATE, EvidenceDb.MIGRATE_PASSWORD) { _, dsl -> dsl.versionRows() } shouldBe
            emptyList<List<Any?>>()
    }

    @Test
    fun `INV-AC-29346 a MAPPING or SCOPE row with a digest and a SCHEMATRON row without one are refused`() {
        listOf(
            insertSql(kind = "MAPPING", digest = "d"),
            insertSql(kind = "SCOPE", digest = "d"),
            insertSql(kind = "SCHEMATRON"),
        ).forEach { sql -> withClue(sql) { refusedAsRuntime(t1, sql).sqlState shouldBe "23514" } }
        tx(t1, commit = false) { c, _ ->
            c.createStatement().use { it.execute(insertSql(kind = "SCHEMATRON", digest = "d")) }
        }
    }

    @Test
    fun `INV-AC-29346 an unknown kind a version below 1 and an empty or 65 character pack version are refused`() {
        listOf(
            insertSql(kind = "mapping"),
            insertSql(version = 0),
            insertSql(packVersion = ""),
            insertSql(packVersion = "v".repeat(65)),
        ).forEach { sql -> withClue(sql) { refusedAsRuntime(t1, sql).sqlState shouldBe "23514" } }
        tx(t1, commit = false) { c, _ ->
            c.createStatement().use { it.execute(insertSql(packVersion = "v".repeat(64))) }
        }
    }

    private companion object {
        val MUTATIONS =
            listOf(
                "update evidence.reproduction_version set pack_version = 'x'",
                "delete from evidence.reproduction_version",
                "truncate evidence.reproduction_version",
            )
    }
}
