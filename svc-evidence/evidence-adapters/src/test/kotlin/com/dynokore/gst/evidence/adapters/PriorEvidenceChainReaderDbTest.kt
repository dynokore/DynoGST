package com.dynokore.gst.evidence.adapters

import com.dynokore.gst.evidence.adapters.persistence.JooqPriorEvidenceChainReader
import com.dynokore.gst.evidence.adapters.persistence.JooqPriorEvidenceStore
import com.dynokore.gst.evidence.application.migration.PriorEvidenceRow
import com.dynokore.gst.evidence.domain.retention.PriorEvidencePeriodRef
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** INV-AC-28463: [JooqPriorEvidenceChainReader] reads one imported record by its acknowledgement reference. */
class PriorEvidenceChainReaderDbTest {
    private val importedAt = Instant.parse("2026-02-27T03:15:21.123456Z")
    private val date = LocalDate.of(2026, 2, 27)

    private fun <T> runtime(
        tenant: UUID,
        block: (DSLContext) -> T,
    ): T =
        EvidenceDb.connect(EvidenceDb.RUNTIME, EvidenceDb.RUNTIME_PASSWORD).use { c ->
            c.autoCommit = false
            SignedBindings.bind(c, tenant)
            try {
                block(DSL.using(c, SQLDialect.POSTGRES)).also { c.commit() }
            } catch (e: Exception) {
                c.rollback()
                throw e
            }
        }

    private fun store(
        tenant: UUID,
        ack: String,
        document: String,
        uuid: UUID?,
    ) = runtime(tenant) {
        JooqPriorEvidenceStore(it).insert(
            TenantId(tenant),
            PriorEvidenceRow(
                UUID.randomUUID(),
                "E1",
                PriorEvidencePeriodRef.of(date),
                document,
                date,
                ack,
                "LEGACY",
                uuid,
                importedAt,
                "u-importer",
            ),
        )
    }

    private fun read(
        tenant: UUID,
        ack: String,
        asTenant: UUID = tenant,
    ) = runtime(tenant) { JooqPriorEvidenceChainReader(it).read(TenantId(asTenant), ack) }

    @Test
    fun `INV-AC-28463 a stored imported record is read by its reference with every stored value`() {
        val t = UUID.randomUUID()
        val prior = UUID.randomUUID()
        store(t, "ACK-Ab-1", "INV-100", prior)
        store(t, "ACK-NONE", "INV-101", null)
        val given = read(t, "ACK-Ab-1")!!
        given.entityRef shouldBe "E1"
        given.periodRef shouldBe "2026-Q1"
        given.documentNumber shouldBe "INV-100"
        given.acknowledgementRef shouldBe "ACK-Ab-1"
        given.priorDocUuid shouldBe prior
        given.importedAt shouldBe importedAt
        val absent = read(t, "ACK-NONE")!!
        absent.priorDocUuid shouldBe null
        absent.documentNumber shouldBe "INV-101"
    }

    @Test
    fun `INV-AC-28463 a reference differing by one character, by case or by a trailing space reads null`() {
        val t = UUID.randomUUID()
        store(t, "ACK-Ab-1", "INV-100", null)
        read(t, "ACK-Ab-2") shouldBe null
        read(t, "ack-ab-1") shouldBe null
        read(t, "ACK-Ab-1 ") shouldBe null
    }

    @Test
    fun `INV-AC-28463 a record of another tenant is never read as the first tenant`() {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        store(t2, "ACK-T2", "INV-200", null)
        read(t1, "ACK-T2") shouldBe null
        // bound as tenant 1 while naming tenant 2: row level security hides it as well
        read(t1, "ACK-T2", asTenant = t2) shouldBe null
        read(t2, "ACK-T2")?.documentNumber shouldBe "INV-200"
    }
}
