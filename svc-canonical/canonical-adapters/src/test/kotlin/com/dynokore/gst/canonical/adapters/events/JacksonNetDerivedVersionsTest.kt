package com.dynokore.gst.canonical.adapters.events

import com.dynokore.gst.canonical.domain.document.NewVersion
import com.dynokore.gst.canonical.domain.document.ScopeVerdict
import com.dynokore.gst.canonical.domain.document.SpecificationVersion
import com.dynokore.gst.canonical.domain.netting.Derived
import com.dynokore.gst.canonical.domain.netting.NetLine
import com.dynokore.gst.canonical.domain.netting.NetSubtotal
import com.dynokore.gst.canonical.domain.netting.NetTotals
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class JacksonNetDerivedVersionsTest {
    private val mapper = JsonMapper.builder().build()

    private val baseCanonical =
        """{"lines":{"value":[{"lineNumber":1,"description":"x","quantity":1,"unitPrice":"60.00",""" +
            """"lineAmount":"60.00","taxCode":"SR","taxAmount":"5.40"}],"classification":"NONE"},""" +
            """"taxSubtotals":{"value":[],"classification":"NONE"},""" +
            """"totals":{"value":{"totalExcludingTax":"60.00","totalTax":"5.40","totalIncludingTax":"65.40",""" +
            """"amountDue":"50.00","paidAmount":"10.00","roundingAmount":"0.01"},"classification":"NONE"}}"""

    @Test
    fun `INV-AC-30560 net-derived version states the derived total as amount due and no paid or rounding`() {
        val base =
            NewVersion(
                baseCanonical,
                ScopeVerdict.IN_SCOPE,
                null,
                null,
                null,
                SpecificationVersion.PINT_SG,
                LocalDate.of(2026, 1, 1),
                "t",
            )
        val line = NetLine(1, BigDecimal.ONE, BigDecimal("60.00"), BigDecimal("60.00"), "SR", BigDecimal("5.40"))
        val derived =
            Derived(
                listOf(line),
                listOf(NetSubtotal("SR", BigDecimal("60.00"), BigDecimal("5.40"))),
                NetTotals(BigDecimal("40.00"), BigDecimal("3.60"), BigDecimal("43.60")),
                emptyList(),
            )
        val out = JacksonNetDerivedVersions { _, _ -> base }.build(UUID.randomUUID(), 1, derived)
        val t = mapper.readTree(out.canonical)["totals"]["value"]
        t["totalIncludingTax"].asString() shouldBe "43.60"
        t["amountDue"].asString() shouldBe t["totalIncludingTax"].asString()
        t.has("paidAmount") shouldBe false
        t.has("roundingAmount") shouldBe false
    }
}
