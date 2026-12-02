package com.dynokore.gst.rules.adapters.web

import com.dynokore.gst.rules.application.ArmRegulatoryPackResult
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

class FirstVersionArmingMappingTest {
    @Test
    fun `INV-AC-31384 NoBaselineReview maps to 409 SRT-008 with a detail that names no person`() {
        val refusal = RegulatoryPackArmingMapping.refusalOf(ArmRegulatoryPackResult.NoBaselineReview)
        refusal shouldNotBe null
        refusal!!.status shouldBe 409
        refusal.code shouldBe "SRT-008"
        refusal.detail shouldBe "the first-version pack is not armed while another version is in force"
    }

    @Test
    fun `INV-AC-31384 an Armed result still maps to no refusal`() {
        RegulatoryPackArmingMapping.refusalOf(ArmRegulatoryPackResult.Armed) shouldBe null
    }
}
