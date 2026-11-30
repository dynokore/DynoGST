package com.dynokore.gst.canonical.adapters

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/** The store writes `document.prescribed_period_ref` of a new document, over the runtime login. */
class DocumentStorePeriodRefDbTest {
    private val kit = DocumentKit()
    private val tenant = UUID.randomUUID()
    private val entity = UUID.randomUUID()
    private val day = LocalDate.of(2026, 3, 15)

    @Test
    fun `INV-AC-30962 a document created with a period reference stores exactly that text and no period id`() {
        val document =
            DocumentKit
                .document(tenant, entity, day)
                .copy(prescribedPeriodId = null, prescribedPeriodRef = "2026-Q1")
        kit.insert(document)

        DocumentSql.documentColumn("prescribed_period_ref", document.docUuid) shouldBe "2026-Q1"
        DocumentSql.documentColumn("prescribed_period_id", document.docUuid) shouldBe null
    }

    @Test
    fun `INV-AC-30962 a document created without a period reference stores null`() {
        val document = DocumentKit.document(tenant, entity, day)
        kit.insert(document)

        DocumentSql.documentColumn("prescribed_period_ref", document.docUuid) shouldBe null
    }

    @Test
    fun `INV-AC-30962 a blank period reference is refused when the document is built and no row is written`() {
        val base = DocumentKit.document(tenant, entity, day)
        for (blank in listOf("", " ", "\t\n")) {
            shouldThrow<IllegalArgumentException> { base.copy(prescribedPeriodRef = blank) }
        }
        DocumentSql.rows("select 1 from canonical.document where doc_uuid = ?", base.docUuid).size shouldBe 0
    }
}
