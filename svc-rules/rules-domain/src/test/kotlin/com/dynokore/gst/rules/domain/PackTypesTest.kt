package com.dynokore.gst.rules.domain

import com.dynokore.gst.rules.domain.resolution.PackTypes
import com.dynokore.platform.rulepackkernel.PackType
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

/**
 * INV-Q-7444 (A): the twelve pack types, upper snake case except `breach-terms` (INV-AC-29341) and
 * `acceptance-calendar`; another spelling is not a pack type.
 */
class PackTypesTest {
    @Test
    fun `INV-AC-7963 the pack types are exactly the listed wire values`() {
        setOf(
            PackTypes.SCOPE,
            PackTypes.CODE_CATALOGUE,
            PackTypes.MDE,
            PackTypes.SCHEMATRON,
            PackTypes.SEVERITY_OVERRIDE,
            PackTypes.SCENARIO,
            PackTypes.CALENDAR,
            PackTypes.MAPPING,
            PackTypes.RETURN_MAPPING,
            PackTypes.ENDPOINT_ACCEPTANCE,
            PackTypes.BREACH_TERMS,
            PackTypes.ACCEPTANCE_CALENDAR,
        ) shouldBe
            listOf("SCOPE", "CODE_CATALOGUE", "MDE", "SCHEMATRON", "SEVERITY_OVERRIDE")
                .plus(listOf("SCENARIO", "CALENDAR", "MAPPING", "RETURN_MAPPING"))
                .plus(listOf("ENDPOINT_ACCEPTANCE", "breach-terms", "acceptance-calendar"))
                .map { PackType(it) }
                .toSet()
    }

    @Test
    fun `INV-AC-7963 look-alike spellings are not the pack types`() {
        PackTypes.SCOPE shouldNotBe PackType("Scope")
        PackTypes.CODE_CATALOGUE shouldNotBe PackType("CODE CATALOGUE")
        PackTypes.CODE_CATALOGUE shouldNotBe PackType("code_catalogue")
        PackTypes.MAPPING shouldNotBe PackType("MAPPING ")
    }

    @Test
    fun `INV-AC-7963 the refused spellings equal no pack type`() {
        val members =
            listOf(
                PackTypes.SCOPE,
                PackTypes.CODE_CATALOGUE,
                PackTypes.MDE,
                PackTypes.SCHEMATRON,
                PackTypes.SEVERITY_OVERRIDE,
                PackTypes.SCENARIO,
                PackTypes.CALENDAR,
                PackTypes.MAPPING,
                PackTypes.RETURN_MAPPING,
                PackTypes.ENDPOINT_ACCEPTANCE,
                PackTypes.BREACH_TERMS,
                PackTypes.ACCEPTANCE_CALENDAR,
            )
        listOf(
            "Severity override",
            "SCHEMATRON_X",
            "RETURN-MAPPING",
            "endpoint_acceptance",
            "Return_Mapping",
            "ENDPOINT_ACCEPTANCE ",
            "ACCEPTANCE_CALENDAR",
            "acceptance_calendar",
            "acceptance-calendar ",
        ).forEach { spelling -> members.forEach { it shouldNotBe PackType(spelling) } }
    }

    @Test
    fun `INV-AC-30827 ALL equals the listed wire values`() {
        PackTypes.ALL shouldBe
            listOf("SCOPE", "CODE_CATALOGUE", "MDE", "SCHEMATRON", "SEVERITY_OVERRIDE")
                .plus(listOf("SCENARIO", "CALENDAR", "MAPPING", "RETURN_MAPPING"))
                .plus(listOf("ENDPOINT_ACCEPTANCE", "breach-terms", "acceptance-calendar"))
                .map { PackType(it) }
                .toSet()
    }

    @Test
    fun `INV-AC-30827 ALL equals the values of the single pack type constants`() {
        PackTypes.ALL shouldBe
            setOf(
                PackTypes.SCOPE,
                PackTypes.CODE_CATALOGUE,
                PackTypes.MDE,
                PackTypes.SCHEMATRON,
                PackTypes.SEVERITY_OVERRIDE,
                PackTypes.SCENARIO,
                PackTypes.CALENDAR,
                PackTypes.MAPPING,
                PackTypes.RETURN_MAPPING,
                PackTypes.ENDPOINT_ACCEPTANCE,
                PackTypes.BREACH_TERMS,
                PackTypes.ACCEPTANCE_CALENDAR,
            )
        PackTypes.ALL.size shouldBe 12
    }
}
