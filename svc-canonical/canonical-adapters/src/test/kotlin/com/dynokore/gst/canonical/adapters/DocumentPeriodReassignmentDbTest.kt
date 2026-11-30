package com.dynokore.gst.canonical.adapters

import com.dynokore.gst.canonical.adapters.events.OutboxPeriodReassignedPublisher
import com.dynokore.gst.canonical.adapters.persistence.JooqDocumentPeriodRows
import com.dynokore.gst.canonical.application.document.DocumentPeriodAssignment
import com.dynokore.gst.canonical.application.document.DocumentPeriodReassignment
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.tenancyjooq.TableClass
import com.dynokore.platform.tenancyjooq.TenancyJooq
import com.dynokore.platform.tenancyjooq.TenancyTables
import com.dynokore.platform.tenancykernel.BindingKeySource
import com.dynokore.platform.tenancykernel.TenantContextImpl
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunnerImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DefaultConfiguration
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * The period move of a document row against a real database (INV-AC-30955): the use case over the jOOQ rows and the
 * outbox publisher, as the `canonical_runtime` login bound to a tenant. `period_span` is not declared to the tenancy
 * layer here, so a read of it would fail.
 */
class DocumentPeriodReassignmentDbTest {
    private val tenants = TenantContextImpl()
    private val transaction =
        TransactionRunnerImpl(
            PGSimpleDataSource().apply {
                setUrl(CanonicalDb.jdbcUrl)
                user = CanonicalDb.RUNTIME
                password = CanonicalDb.RUNTIME_PASSWORD
            },
            tenants,
            null,
            object : BindingKeySource {
                override fun currentKey(): ByteArray = CanonicalDb.bindingKey.copyOf()

                override fun previousKey(): ByteArray? = null
            },
        )
    private val dsl =
        TenancyJooq
            .configure(
                DefaultConfiguration().set(SQLDialect.POSTGRES),
                TenancyTables.declared(
                    listOf("document", "outbox", "outbox_sequence")
                        .associate { DSL.name("canonical", it) to TableClass.TENANT },
                ),
                tenants,
                transaction,
            ).dsl()
    private val outbox =
        JdbcOutboxWriter(
            dsl,
            "canonical",
            SERVICE,
            "canonical-svc-0",
            EventCatalogue(listOf(CatalogueEntry(TYPE, TOPIC, setOf(SERVICE), false, false))),
            Clock.systemUTC(),
        )
    private val rows = JooqDocumentPeriodRows(dsl, tenants)
    private val useCase =
        DocumentPeriodReassignment(
            rows,
            OutboxPeriodReassignedPublisher(outbox, tenants, { CorrelationId("corr-1") }, { CausationId("cause-1") }),
        )
    private val tenant = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val idA = UUID.randomUUID()
    private val idB = UUID.randomUUID()

    private fun <T> asTenant(
        id: UUID,
        block: () -> T,
    ): T = tenants.bind(TenantId(id), SignedBindings.ACTOR) { transaction.inTransaction(block) }

    private fun insert(
        periodRef: String?,
        periodId: UUID?,
    ): UUID {
        val doc = UUID.randomUUID()

        fun lit(value: Any?) = value?.let { "'$it'" } ?: "null"
        DocumentSql.execute(
            "insert into canonical.document (doc_uuid, tenant_id, entity_id, direction, document_type_code, " +
                "document_number, issuer_party_key, fiscal_year, partition_date, transaction_date, current_version, " +
                "state, entity_ref, prescribed_period_ref, prescribed_period_id) values ('$doc', '$tenant', " +
                "'${UUID.randomUUID()}', 'SALE', 380, 'N-$doc', 'issuer', 2026, '2026-03-25', '2026-03-25', 1, " +
                "'INGESTED', 'E-001', ${lit(periodRef)}, ${lit(periodId)})",
        )
        return doc
    }

    private fun move(
        doc: UUID,
        ref: String,
        id: UUID?,
        by: UUID = tenant,
    ) = asTenant(by) { useCase.record(DocumentPeriodAssignment(doc, "E-001", ref, id, DAY)) }

    private fun period(doc: UUID): Pair<String?, String?> =
        DocumentSql.documentColumn("prescribed_period_ref", doc) to
            DocumentSql.documentColumn("prescribed_period_id", doc)

    /** Type, docsequence column and payload of each outbox row of [doc]. */
    private fun staged(doc: UUID): List<Triple<String, Long, JsonNode>> =
        DocumentSql
            .rows(
                "select type, docsequence::text, data::text from canonical.outbox where doc_uuid = ? order by seq",
                doc,
            ).map { Triple(it[0]!!, it[1]!!.toLong(), NetContractSchemas.mapper.readTree(it[2]!!)) }

    private fun assertPayload(
        row: Triple<String, Long, JsonNode>,
        doc: UUID,
        oldRef: String,
        newRef: String,
    ) {
        val (type, reserved, data) = row
        type shouldBe TYPE
        val schemaText = NetContractSchemas.canonicalSchemaText(SCHEMA)
        NetContractSchemas.errors(schemaText, data.toString()).shouldBeEmpty()
        val schema = NetContractSchemas.mapper.readTree(schemaText)
        val members = data.propertyNames().toSet()
        members shouldBe schema.get("properties").propertyNames().toSet()
        members shouldBe
            schema
                .get("required")
                .toList()
                .map { it.asString() }
                .toSet()
        data.get("docUuid").asString() shouldBe doc.toString()
        data.get("docsequence").asLong() shouldBe reserved
        data.get("oldPrescribedPeriodRef").asString() shouldBe oldRef
        data.get("newPrescribedPeriodRef").asString() shouldBe newRef
        data.get("cause").asString() shouldBe "DOCUMENT_VERSION"
    }

    @Test
    fun `INV-AC-30955 a new reference moves that row only and stages one event of the published shape`() {
        val doc = insert("2026-Q1", idA)
        val neighbour = insert("2026-Q1", idA)

        move(doc, "2026-Q2", idB)

        period(doc) shouldBe ("2026-Q2" to idB.toString())
        period(neighbour) shouldBe ("2026-Q1" to idA.toString())
        assertPayload(staged(doc).single(), doc, "2026-Q1", "2026-Q2")
        staged(neighbour).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a new reference with no id leaves no id and each event carries its reserved docsequence`() {
        val doc = insert("2026-Q1", idA)

        move(doc, "2026-Q2", null)
        period(doc) shouldBe ("2026-Q2" to null)
        move(doc, "2026-\"Q3\"\\", null)

        val events = staged(doc)
        events.size shouldBe 2
        assertPayload(events[0], doc, "2026-Q1", "2026-Q2")
        assertPayload(events[1], doc, "2026-Q2", "2026-\"Q3\"\\")
        (events[1].second > events[0].second) shouldBe true
    }

    @Test
    fun `INV-AC-30955 the same reference stages nothing, takes a different id and keeps the id when none is given`() {
        val doc = insert("2026-Q1", idA)

        move(doc, "2026-Q1", null)
        period(doc) shouldBe ("2026-Q1" to idA.toString())
        move(doc, "2026-Q1", idB)
        period(doc) shouldBe ("2026-Q1" to idB.toString())

        staged(doc).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a row with neither reference nor id takes the new values, with or without an id`() {
        val withId = insert(null, null)
        val withoutId = insert(null, null)

        move(withId, "2026-Q2", idB)
        move(withoutId, "2026-Q2", null)

        period(withId) shouldBe ("2026-Q2" to idB.toString())
        period(withoutId) shouldBe ("2026-Q2" to null)
        staged(withId).shouldBeEmpty()
        staged(withoutId).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a stored id with no stored reference throws and the transaction writes nothing`() {
        val doc = insert(null, idA)

        shouldThrow<IllegalStateException> { move(doc, "2026-Q2", idB) }

        period(doc) shouldBe (null to idA.toString())
        staged(doc).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a failure after the move rolls the row and the event back together`() {
        val doc = insert("2026-Q1", idA)

        shouldThrow<IllegalArgumentException> {
            asTenant(tenant) {
                useCase.record(DocumentPeriodAssignment(doc, "E-001", "2026-Q2", idB, DAY))
                require(false) { "the caller fails" }
            }
        }

        period(doc) shouldBe ("2026-Q1" to idA.toString())
        staged(doc).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30955 a second tenant cannot read or move the row`() {
        val doc = insert("2026-Q1", idA)

        asTenant(other) { rows.lockPeriod(doc) } shouldBe null
        shouldThrow<IllegalStateException> { move(doc, "2026-Q2", idB, by = other) }
        shouldThrow<IllegalStateException> { asTenant(other) { rows.movePeriod(doc, "2026-Q2", idB) } }
        // without the tenant condition of the adapter, row security still hides the row from the other tenant
        DocumentSql.runtimeRefusal(other, updateOfRef(doc)) shouldBe null

        period(doc) shouldBe ("2026-Q1" to idA.toString())
        staged(doc).shouldBeEmpty()
        runtimeUpdateCount(other, doc) shouldBe 0
        runtimeUpdateCount(tenant, doc) shouldBe 1
    }

    @Test
    fun `INV-AC-30955 the read holds a row lock until the transaction ends`() {
        val doc = insert("2026-Q1", idA)
        val probe = "select 1 from canonical.document where doc_uuid = '$doc' for update nowait"

        asTenant(tenant) {
            rows.lockPeriod(doc)
            val refusal = shouldThrow<java.sql.SQLException> { DocumentSql.rows(probe) }
            refusal.sqlState shouldBe LOCK_NOT_AVAILABLE
        }

        DocumentSql.rows(probe).size shouldBe 1
    }

    @Test
    fun `INV-AC-30955 the runtime role updates exactly these columns of document`() {
        DocumentSql
            .rows(
                "select a.attname from pg_attribute a where a.attrelid = 'canonical.document'::regclass " +
                    "and a.attnum > 0 and not a.attisdropped " +
                    "and has_column_privilege('canonical_runtime', a.attrelid, a.attnum, 'UPDATE')",
            ).map { it[0]!! }
            .toSet() shouldBe
            setOf(
                "current_version",
                "state",
                "transaction_date",
                "prescribed_period_id",
                "prescribed_period_ref",
                "hold_reasons",
                "aggregate_id",
            )
    }

    private fun updateOfRef(doc: UUID) =
        "update canonical.document set prescribed_period_ref = 'X' where doc_uuid = '$doc'"

    /** The rows an update by the runtime login bound to [by] touches; rolled back. */
    private fun runtimeUpdateCount(
        by: UUID,
        doc: UUID,
    ): Int =
        CanonicalDb.connect(CanonicalDb.RUNTIME, CanonicalDb.RUNTIME_PASSWORD).use { connection ->
            connection.autoCommit = false
            SignedBindings.bind(connection, by)
            try {
                connection.prepareStatement(updateOfRef(doc)).use { it.executeUpdate() }
            } finally {
                connection.rollback()
            }
        }

    private companion object {
        const val SERVICE = "canonical-svc"
        const val TYPE = "com.dynokore.gst.canonical.PeriodReassigned.v1"
        const val TOPIC = "gst.canonical.period-reassigned.v1"
        const val SCHEMA = "period-reassigned-payload.schema.json"
        const val LOCK_NOT_AVAILABLE = "55P03"
        val DAY: LocalDate = LocalDate.of(2026, 4, 2)
    }
}
