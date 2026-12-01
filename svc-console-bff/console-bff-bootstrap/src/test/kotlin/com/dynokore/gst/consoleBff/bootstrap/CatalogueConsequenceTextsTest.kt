package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.catalogue.Disposition
import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.consoleBff.application.override.ConsequenceText
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** INV-AC-26980: the adapter over the generated catalogue. */
class CatalogueConsequenceTextsTest {
    private val texts = CatalogueConsequenceTexts()

    @Test
    fun `INV-AC-26980 every catalogue entry gives its texts when OVERRIDABLE with both texts, else null`() {
        var offered = 0
        for (entry in ErrorCode.entries) {
            val willTransmit = entry.willTransmit
            val residualRisk = entry.residualRisk
            val expected =
                if (entry.disposition == Disposition.OVERRIDABLE && willTransmit != null && residualRisk != null) {
                    offered++
                    ConsequenceText(willTransmit, residualRisk)
                } else {
                    null
                }
            texts.of(entry.code) shouldBe expected
        }
        (offered > 0) shouldBe true
    }

    @Test
    fun `INV-AC-26980 the three routed document codes return the generated texts unchanged`() {
        for (entry in listOf(ErrorCode.PAY_006, ErrorCode.PAY_011, ErrorCode.MDM_003)) {
            texts.of(entry.code) shouldBe ConsequenceText(entry.willTransmit!!, entry.residualRisk!!)
        }
    }

    @Test
    fun `INV-AC-26980 an unknown, empty or look-alike code gives null`() {
        for (code in listOf("MDM-0030", "mdm-003", "", " MDM-003", "MDM-003 ", "ZZZ-999", "MDM_003")) {
            texts.of(code) shouldBe null
        }
    }
}
