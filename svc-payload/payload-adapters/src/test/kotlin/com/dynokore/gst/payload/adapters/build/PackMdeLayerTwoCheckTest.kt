package com.dynokore.gst.payload.adapters.build

import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.application.build.BuildInput
import com.dynokore.gst.payload.application.build.Projection
import com.dynokore.gst.payload.domain.MdeResult
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test

/** INV-AC-29976: Layer two judges each required MDE from the built bytes under the selected release; no database. */
class PackMdeLayerTwoCheckTest {
    private val check = PackMdeLayerTwoCheck()
    private val missingNote = MdeResult.Missing(listOf("IBT-022"))

    private fun entry(
        release: String = "SYNTH-A",
        path: String = "/CreditNote/cbc:Note",
    ) = """{"specificationVersion":"$release","syntaxPath":"$path"}"""

    private fun row(
        term: String = "IBT-022",
        types: String = """["381"]""",
        submissionTypes: String = """["TYPE_1A","TYPE_1B","TYPE_2","TYPE_3"]""",
        status: String = "MANDATORY",
        specifications: String = "[${entry()}]",
    ) = """{"businessTermId":"$term","documentTypeCodes":$types,"submissionTypes":$submissionTypes,""" +
        """"irasStatus":"$status","specifications":$specifications}"""

    private fun pack(vararg rows: String) = """{"rows":[${rows.joinToString(",")}]}"""

    /** A valid row with one more, unknown, member whose value is [extra]. */
    private fun rowWithExtra(extra: String) = row().dropLast(1) + ""","extra":$extra}"""

    /** The bytes of a payload the projector builds, with [note] as the invoice note when it is not null. */
    private fun built(
        typeCode: String = "381",
        note: String? = "Thanks",
        contents: String = "{}",
    ): Projection.Built {
        val noteMember = note?.let { """"invoiceNote":{"value":"$it","classification":"NONE"},""" }.orEmpty()
        val document =
            """
            {"documentTypeCode":{"value":"$typeCode","classification":"NONE"},
             "parties":{"value":{
               "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A","name":"Acme"},
               "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A","name":"Buyer"}},"classification":"IDENTIFYING"},
             "documentNumber":{"value":"INV-2026-000123","classification":"NONE"},
             "documentDate":{"value":"2026-03-20","classification":"NONE"},
             $noteMember
             "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A","supplierGstn":"M2-1234567-8"},
               "classification":"IDENTIFYING"}}
            """.trimIndent()
        val read = ActivePackRead("mde-core", "TEST", MdePackOffNetworkPrefix("{}"), contents)
        return PintSgPayloadProjector({ "PINT_SG" }, { read })
            .project(BuildInput("E-001", document, null, "SALE", true), "TYPE_2")
            .shouldBeInstanceOf<Projection.Built>()
    }

    private fun xml(
        root: String,
        namespace: String,
        body: String = "<cbc:Note>Thanks</cbc:Note>",
    ) = (
        """<$root xmlns="$namespace" """ +
            """xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2">$body</$root>"""
    ).toByteArray()

    private val creditNoteNamespace = "urn:oasis:names:specification:ubl:schema:xsd:CreditNote-2"

    private fun judge(
        contents: String,
        bytes: ByteArray = built().bytes,
        release: String = "SYNTH-A",
        submissionType: String = "TYPE_2",
    ) = check.check(bytes, contents, release, submissionType)

    private fun refuses(
        contents: String,
        reason: String,
        bytes: ByteArray = built().bytes,
    ) {
        shouldThrow<IllegalArgumentException> { judge(contents, bytes) }.message shouldContain reason
    }

    @Test
    fun `INV-AC-29976 a 381 payload with a non-blank note is complete`() {
        judge(pack(row()), built(note = "Thanks").bytes) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a 381 payload without a note misses IBT-022`() {
        judge(pack(row()), built(note = null).bytes) shouldBe missingNote
    }

    @Test
    fun `INV-AC-29976 a release without a specifications entry misses IBT-022`() {
        judge(pack(row()), release = "SYNTH-B") shouldBe missingNote
    }

    @Test
    fun `INV-AC-29976 only the entry of the selected release is read`() {
        val specifications = "[${entry("SYNTH-B")},${entry("SYNTH-A", "/CreditNote/cbc:AccountingCost")}]"
        judge(pack(row(specifications = specifications))) shouldBe missingNote
        judge(pack(row(specifications = specifications)), release = "SYNTH-B") shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a look-alike release misses IBT-022`() {
        judge(pack(row()), release = "SYNTH-A ") shouldBe missingNote
        judge(pack(row()), release = "synth-a") shouldBe missingNote
    }

    @Test
    fun `INV-AC-29976 a blank note is no value and one populated instance of a repeating term is enough`() {
        val blank = xml("CreditNote", creditNoteNamespace, "<cbc:Note> \n\t </cbc:Note>")
        val second = xml("CreditNote", creditNoteNamespace, "<cbc:Note> </cbc:Note><cbc:Note>b</cbc:Note>")
        judge(pack(row()), blank) shouldBe missingNote
        judge(pack(row()), second) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a row for 381 only is not required of a 380 payload`() {
        judge(pack(row()), built("380", note = null).bytes) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a NOT_MDE row is not required`() {
        judge(pack(row(status = "NOT_MDE")), built(note = null).bytes) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a scenario row is not enforced and unknown members are ignored`() {
        val scenarioRow =
            row(status = "MANDATORY_IN_SCENARIOS").dropLast(1) + ""","requiredInScenarios":["SYNTH"],"extra":{}}"""
        val contents = pack(scenarioRow).dropLast(1) + ""","unknown":1}"""
        judge(contents, built(note = null).bytes) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 the submission type selects the rows that apply`() {
        val contents = pack(row(submissionTypes = """["TYPE_2"]"""))
        val bytes = built(note = null).bytes
        judge(contents, bytes, submissionType = "TYPE_1A") shouldBe MdeResult.Complete
        judge(contents, bytes, submissionType = "TYPE_2") shouldBe missingNote
    }

    @Test
    fun `INV-AC-29976 a first path step Invoice is read as CreditNote for 381`() {
        val contents = pack(row(specifications = "[${entry(path = "/Invoice/cbc:Note")}]"))
        judge(contents, built(note = "Thanks").bytes) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a built projection carries the contents of its pack read`() {
        val contents = pack(row())
        val projection = built(contents = contents)
        projection.packContents shouldBeSameInstanceAs contents
        projection.packVersion shouldBe "TEST"
    }

    @Test
    fun `INV-AC-29976 empty rows give no result`() {
        refuses("""{"rows":[]}""", "rows must not be empty")
    }

    @Test
    fun `INV-AC-29976 absent rows give no result`() {
        refuses("{}", "rows must be an array")
    }

    @Test
    fun `INV-AC-29976 a document type declaration is refused`() {
        val bytes = "<!DOCTYPE CreditNote>".toByteArray() + xml("CreditNote", creditNoteNamespace)
        shouldThrowAny { judge(pack(row()), bytes) }.message shouldContain "DOCTYPE"
    }

    @Test
    fun `INV-AC-29976 pack text that is a JSON array is refused`() {
        refuses("[${pack(row())}]", "must be a JSON object")
    }

    @Test
    fun `INV-AC-29976 pack text that is empty or has trailing text is refused`() {
        refuses("", "must be a JSON object")
        shouldThrowAny { judge(pack(row()) + " {}") }
    }

    @Test
    fun `INV-AC-29976 a repeated JSON member is refused`() {
        shouldThrowAny { judge("""{"rows":[${row()}],"rows":[${row(term = "IBT-001")}]}""") }
            .message shouldContain "Duplicate"
    }

    @Test
    fun `INV-AC-29976 a repeated JSON member inside an unknown member of a row is refused`() {
        shouldThrowAny { judge(pack(rowWithExtra("""{"a":1,"a":2}"""))) }.message shouldContain "Duplicate"
    }

    @Test
    fun `INV-AC-29976 member names that differ only in letter case are not a repeat`() {
        judge(pack(rowWithExtra("""{"a":1,"A":2}"""))) shouldBe MdeResult.Complete
    }

    @Test
    fun `INV-AC-29976 a second row without irasStatus is refused`() {
        val broken = row(term = "IBT-001").replace(""""irasStatus":"MANDATORY",""", "")
        refuses(pack(row(), broken), "irasStatus must be a string")
    }

    @Test
    fun `INV-AC-29976 a row without a required member or with an empty list is refused`() {
        val complete = row()
        listOf("businessTermId", "documentTypeCodes", "submissionTypes", "irasStatus", "specifications").forEach {
            refuses(pack(complete.replace(""""$it":""", """"x$it":""")), "$it must be")
        }
        refuses(pack(row(types = "[]")), "documentTypeCodes must not be empty")
        refuses(pack(row(submissionTypes = "[]")), "submissionTypes must not be empty")
        refuses(pack(row(specifications = "[]")), "specifications must not be empty")
        listOf("specificationVersion", "syntaxPath").forEach {
            refuses(pack(row(specifications = "[${entry().replace(it, "x$it")}]")), "$it must be a string")
        }
    }

    @Test
    fun `INV-AC-29976 a present member of the wrong JSON type is refused`() {
        refuses("""{"rows":{}}""", "rows must be an array")
        refuses(pack(row(), "1"), "a row must be a JSON object")
        refuses(pack(row().replace("\"IBT-022\"", "22")), "businessTermId must be a string")
        refuses(pack(row(types = "[381]")), "documentTypeCodes must be a string")
        refuses(pack(row(types = "\"381\"")), "documentTypeCodes must be an array")
        refuses(pack(row(submissionTypes = "[null]")), "submissionTypes must be a string")
        refuses(pack(row().replace("\"MANDATORY\"", "true")), "irasStatus must be a string")
        refuses(pack(row(specifications = "{}")), "specifications must be an array")
        refuses(pack(row(specifications = "[1]")), "a specifications entry must be a JSON object")
        refuses(pack(row(specifications = "[${entry().replace("\"SYNTH-A\"", "1")}]")), "specificationVersion must")
        listOf("null", "\"S\"", "[1]").forEach {
            refuses(pack(row().dropLast(1) + ""","requiredInScenarios":$it}"""), "requiredInScenarios must be")
        }
    }

    @Test
    fun `INV-AC-29976 an irasStatus with a trailing space is refused`() {
        refuses(pack(row(status = "MANDATORY ")), "irasStatus is not a known value")
    }

    @Test
    fun `INV-AC-29976 an unknown submission type is refused`() {
        refuses(pack(row(submissionTypes = """["TYPE_2","TYPE_5"]""")), "submissionTypes is not a known value")
        shouldThrow<IllegalArgumentException> { judge(pack(row()), submissionType = "type_2") }
    }

    @Test
    fun `INV-AC-29976 a document type code with a trailing space is refused`() {
        refuses(pack(row(types = """["381","381 "]""")), "documentTypeCodes must be 380 or 381")
    }

    @Test
    fun `INV-AC-29976 a root that is neither UBL element is refused`() {
        listOf(
            xml("Order", "urn:oasis:names:specification:ubl:schema:xsd:Order-2"),
            xml("CreditNote", "urn:example:CreditNote-2"),
            xml("CreditNote", "urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"),
        ).forEach { refuses(pack(row()), "neither a UBL Invoice nor a UBL CreditNote", it) }
    }

    @Test
    fun `INV-AC-29976 a syntax path that does not compile is refused`() {
        listOf("/CreditNote/[", "/CreditNote/x:Note", "count(/CreditNote)").forEach {
            refuses(pack(row(specifications = "[${entry(path = it)}]")), "syntaxPath does not compile")
        }
    }

    @Test
    fun `INV-AC-29976 two rows with the same businessTermId are refused`() {
        refuses(pack(row(), row(status = "NOT_MDE")), "businessTermId must be unique")
    }

    @Test
    fun `INV-AC-29976 two entries of one row with the same specificationVersion are refused`() {
        val specifications = "[${entry()},${entry(path = "/CreditNote/cbc:ID")}]"
        refuses(pack(row(specifications = specifications)), "specificationVersion must be unique")
    }
}
