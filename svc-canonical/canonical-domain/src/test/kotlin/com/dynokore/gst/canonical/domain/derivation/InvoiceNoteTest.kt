package com.dynokore.gst.canonical.domain.derivation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class InvoiceNoteTest {
    private fun note(text: String) = InvoiceNoteAnswer.Note(text)

    @Test
    fun `INV-AC-31437 distinct remarks in first-line order then the request note joined by one line feed`() {
        InvoiceNote.build(listOf("B", null, "A", "B", "  ", "A"), "N") shouldBe note("B\nA\nN")
    }

    @Test
    fun `INV-AC-31437 request note equal to a remark or blank is not appended`() {
        InvoiceNote.build(listOf("A"), "A") shouldBe note("A")
        InvoiceNote.build(listOf("A"), " ") shouldBe note("A")
        InvoiceNote.build(listOf("A"), null) shouldBe note("A")
        InvoiceNote.build(listOf("A"), "A ") shouldBe note("A\nA ")
    }

    @Test
    fun `INV-AC-31437 nothing is trimmed`() {
        InvoiceNote.build(listOf(" A ", "A"), " N\n") shouldBe note(" A \nA\n N\n")
    }

    @Test
    fun `INV-AC-31437 no remark returns the request note unchanged or no note`() {
        InvoiceNote.build(listOf(null, " "), " N ") shouldBe note(" N ")
        InvoiceNote.build(emptyList(), "N") shouldBe note("N")
        InvoiceNote.build(listOf(null, ""), null) shouldBe InvoiceNoteAnswer.Absent
        InvoiceNote.build(emptyList(), null) shouldBe InvoiceNoteAnswer.Absent
    }

    @Test
    fun `INV-AC-31437 1024 code points is a note and 1025 is over length`() {
        InvoiceNote.build(emptyList(), "a".repeat(1024)) shouldBe note("a".repeat(1024))
        InvoiceNote.build(emptyList(), "a".repeat(1025)) shouldBe InvoiceNoteAnswer.OverLength
        InvoiceNote.build(listOf("a".repeat(1000)), "b".repeat(23)) shouldBe
            note("a".repeat(1000) + "\n" + "b".repeat(23))
        InvoiceNote.build(listOf("a".repeat(1000)), "b".repeat(24)) shouldBe InvoiceNoteAnswer.OverLength
    }

    @Test
    fun `INV-AC-31437 a supplementary-plane character counts once`() {
        val smile = "😀"
        InvoiceNote.build(emptyList(), smile.repeat(1024)) shouldBe note(smile.repeat(1024))
        InvoiceNote.build(emptyList(), smile.repeat(1025)) shouldBe InvoiceNoteAnswer.OverLength
    }

    @Test
    fun `INV-AC-31437 hold reasons answer no change when neither list holds ING-029`() {
        InvoiceNote.holdReasons(listOf("ING-024"), listOf("PER-012")) shouldBe HoldReasonsAnswer.NoChange
        InvoiceNote.holdReasons(emptyList(), emptyList()) shouldBe HoldReasonsAnswer.NoChange
        InvoiceNote.holdReasons(listOf("ING-0290"), emptyList()) shouldBe HoldReasonsAnswer.NoChange
    }

    @Test
    fun `INV-AC-31437 hold reasons drop stored ING-029 then append new each code once`() {
        InvoiceNote.holdReasons(listOf("ING-029", "A", "B"), listOf("B", "C")) shouldBe
            HoldReasonsAnswer.Replace(listOf("A", "B", "C"))
        InvoiceNote.holdReasons(listOf("A", "A"), listOf("ING-029", "A", "ING-029")) shouldBe
            HoldReasonsAnswer.Replace(listOf("A", "ING-029"))
    }

    @Test
    fun `INV-AC-31437 an empty hold-reason answer means release`() {
        val answer = InvoiceNote.holdReasons(listOf("ING-029"), emptyList())
        answer shouldBe HoldReasonsAnswer.Replace(emptyList())
        (answer as HoldReasonsAnswer.Replace).release shouldBe true
    }
}
