package com.dynokore.gst.canonical.adapters.events

import com.dynokore.gst.canonical.adapters.NetContractSchemas
import com.dynokore.gst.canonical.domain.document.Direction
import com.dynokore.gst.canonical.domain.document.NewVersion
import com.dynokore.gst.canonical.domain.document.ScopeVerdict
import com.dynokore.gst.canonical.domain.document.SpecificationVersion
import com.dynokore.gst.canonical.domain.netting.Derived
import com.dynokore.gst.canonical.domain.netting.DocumentFunction
import com.dynokore.gst.canonical.domain.netting.NetCreditNote
import com.dynokore.gst.canonical.domain.netting.NetLine
import com.dynokore.gst.canonical.domain.netting.NetSubtotal
import com.dynokore.gst.canonical.domain.netting.NetTotals
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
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

    // ---- INV-AC-30186: tax rates on a net-derived version, only where the stored inputs determine them ----

    private class L(
        val num: Int,
        val code: String,
        val rate: String?,
    )

    private class S(
        val code: String,
        val rate: String?,
    )

    private class Doc(
        val lines: List<L>,
        val subs: List<S>,
    )

    /** [netCode] is the tax code the net derivation gives the adjustment lines of the note, where it differs from the stored one. */
    private class Note(
        val uuid: UUID,
        val version: Int,
        val doc: Doc,
        val netCode: String? = null,
    )

    private val original = UUID.fromString("00000000-0000-0000-0000-0000000000a0")

    private fun uuid(n: Int) = UUID.fromString("00000000-0000-0000-0000-0000000000b$n")

    private fun rate(r: String?) = r?.let { ""","taxRate":"$it"""" } ?: ""

    private fun text(d: Doc): String =
        """{"documentTypeCode":{"value":"380","classification":"NONE"},"currency":""" +
            """{"value":"SGD","classification":"NONE"},""" +
            """"parties":{"value":{"supplier":{},"buyer":{}},"classification":"IDENTIFYING"},"lines":{"value":[""" +
            d.lines.joinToString(",") {
                """{"lineNumber":${it.num},"description":"x","quantity":1,"unitPrice":"1.00","lineAmount":"1.00",""" +
                    """"taxCode":"${it.code}","taxAmount":"0.09"${rate(it.rate)}}"""
            } + """],"classification":"NONE"},"taxSubtotals":{"value":[""" +
            d.subs.joinToString(",") {
                """{"taxCode":"${it.code}","taxableAmount":"1.00","taxAmount":"0.09"${rate(it.rate)}}"""
            } + """],"classification":"NONE"},"totals":{"value":{"totalExcludingTax":"1.00","totalTax":"0.09",""" +
            """"totalIncludingTax":"1.09"},"classification":"NONE"}}"""

    private fun newVersion(canonical: String) =
        NewVersion(
            canonical,
            ScopeVerdict.IN_SCOPE,
            null,
            null,
            null,
            SpecificationVersion.PINT_SG,
            LocalDate.of(2026, 1, 1),
            "t",
        )

    private fun netLine(
        num: Int,
        code: String,
    ) = NetLine(num, BigDecimal.ONE, BigDecimal("1.00"), BigDecimal("1.00"), code, BigDecimal("0.09"))

    /**
     * Builds the version of [orig] (at [baseVersion]) netted with [notes] and returns its validated canonical document.
     * The lookup stub knows only the exact pairs of the original and of each note and throws [AssertionError] otherwise.
     */
    private fun build(
        orig: Doc,
        notes: List<Note>,
        baseVersion: Int = 1,
        stored: Map<Pair<UUID, Int>, String> =
            mapOf(
                (original to baseVersion) to text(orig),
            ) + notes.associate { (it.uuid to it.version) to text(it.doc) },
    ): JsonNode {
        val adjustments =
            notes.flatMap { n ->
                n.doc.lines.sortedBy { it.num }.map {
                    netLine(
                        1000 + it.num + n.version * 10,
                        n.netCode ?: it.code,
                    )
                }
            }
        val numbered =
            adjustments.mapIndexed {
                i,
                l,
                ->
                NetLine(2000 + i, l.quantity, l.unitPrice, l.lineAmount, l.taxCode, l.taxAmount)
            }
        val codes = (orig.subs + notes.flatMap { it.doc.subs }).map { it.code }.distinct()
        val derived =
            Derived(
                orig.lines.map { netLine(it.num, it.code) } + numbered,
                codes.map { NetSubtotal(it, BigDecimal("1.00"), BigDecimal("0.09")) },
                NetTotals(BigDecimal("1.00"), BigDecimal("0.09"), BigDecimal("1.09")),
                notes.map { n ->
                    NetCreditNote(
                        n.uuid,
                        n.version,
                        null,
                        UUID(0, 1),
                        Direction.SALE,
                        DocumentFunction.CREDIT_NOTE,
                        "SGD",
                        null,
                        n.doc.lines.map { netLine(it.num, n.netCode ?: it.code) },
                        emptyList(),
                        NetTotals(BigDecimal("1.00"), BigDecimal("0.09"), BigDecimal("1.09")),
                    )
                },
            )
        val out =
            JacksonNetDerivedVersions { id, v ->
                newVersion(stored[id to v] ?: throw AssertionError("unexpected lookup $id $v"))
            }.build(original, baseVersion, derived)
        NetContractSchemas.errors(NetContractSchemas.canonicalDocumentSchema(), out.canonical).shouldBeEmpty()
        return mapper.readTree(out.canonical)
    }

    private fun JsonNode.sub(code: String) = this["taxSubtotals"]["value"].single { it["taxCode"].asString() == code }

    private fun JsonNode.rateOrNull(): String? = if (has("taxRate")) get("taxRate").asString() else null

    private fun JsonNode.adjustments(): List<JsonNode> =
        this["lines"]["value"].filter {
            it["lineNumber"].asInt() >=
                2000
        }

    private fun one(
        o: String?,
        os: String?,
        n: String?,
        ns: String?,
    ) = build(
        Doc(listOf(L(1, "SR", o)), listOf(S("SR", os))),
        listOf(Note(uuid(1), 1, Doc(listOf(L(1, "SR", n)), listOf(S("SR", ns))))),
    )

    @Test
    fun `INV-AC-30186 case a equal rates written differently keep the original rate and the note rate`() {
        val out = one("9.00", "9.00", "9", "9")
        out.sub("SR").rateOrNull() shouldBe "9.00"
        out["lines"]["value"][1].rateOrNull() shouldBe "9"
        out["lines"]["value"][0].toString() shouldBe
            mapper.readTree(text(Doc(listOf(L(1, "SR", "9.00")), emptyList())))["lines"]["value"][0].toString()
    }

    @Test
    fun `INV-AC-30186 case b differing rates leave the subtotal without a rate and keep each line rate`() {
        val out = one("9.00", "9.00", "8.00", "8.00")
        out.sub("SR").has("taxRate") shouldBe false
        out["lines"]["value"][1].rateOrNull() shouldBe "8.00"
        out["lines"]["value"][0].rateOrNull() shouldBe "9.00"
    }

    @Test
    fun `INV-AC-30186 case c a note line and subtotal without a rate leave both without a rate`() {
        val out = one("9.00", "9.00", null, null)
        out.sub("SR").has("taxRate") shouldBe false
        out["lines"]["value"][1].has("taxRate") shouldBe false
    }

    @Test
    fun `INV-AC-30186 case d only the agreeing tax code subtotal has a rate`() {
        val orig = Doc(listOf(L(1, "SR", "9.00"), L(2, "ZR", "0.00")), listOf(S("SR", "9.00"), S("ZR", "0.00")))
        val note =
            Note(uuid(1), 1, Doc(listOf(L(1, "SR", "9.00"), L(2, "ZR", "1.00")), listOf(S("SR", "9"), S("ZR", "1.00"))))
        val out = build(orig, listOf(note))
        out.sub("SR").rateOrNull() shouldBe "9.00"
        out.sub("ZR").has("taxRate") shouldBe false
    }

    @Test
    fun `INV-AC-30186 case e each adjustment line carries the rate of its own note whatever the stored line order`() {
        val orig = Doc(listOf(L(1, "SR", "9.00")), listOf(S("SR", "9.00")))
        val first = Note(uuid(1), 1, Doc(listOf(L(2, "SR", "5.00"), L(1, "SR", "6.00")), listOf(S("SR", "5.00"))))
        val second = Note(uuid(2), 1, Doc(listOf(L(1, "SR", "7.00")), listOf(S("SR", "7.00"))))
        val out = build(orig, listOf(first, second))
        out.adjustments().map { it.rateOrNull() } shouldBe listOf("6.00", "5.00", "7.00")
        out.sub("SR").has("taxRate") shouldBe false
    }

    @Test
    fun `INV-AC-30186 case f one deviating item of four leaves the subtotal without a rate`() {
        listOf(null, "8.00").forEach { variant ->
            (0..3).forEach { pos ->
                val r = MutableList<String?>(4) { "9.00" }.also { it[pos] = variant }
                one(r[0], r[1], r[2], r[3]).sub("SR").has("taxRate") shouldBe false
            }
        }
        one("9.00", "9.00", "9.00", "9.00").sub("SR").rateOrNull() shouldBe "9.00"
    }

    @Test
    fun `INV-AC-30186 case g an original without a subtotal of the code gives the derived subtotal no rate`() {
        val out =
            build(
                Doc(listOf(L(1, "SR", "9.00")), emptyList()),
                listOf(Note(uuid(1), 1, Doc(listOf(L(1, "SR", "9.00")), listOf(S("SR", "9.00"))))),
            )
        out.sub("SR").has("taxRate") shouldBe false
    }

    @Test
    fun `INV-AC-30186 case h a stored note line of another tax code gives the adjustment line no rate`() {
        val out =
            build(
                Doc(listOf(L(1, "SR", "9.00")), listOf(S("SR", "9.00"))),
                listOf(Note(uuid(1), 1, Doc(listOf(L(1, "ZR", "9.00")), listOf(S("ZR", "9.00"))), netCode = "SR")),
            )
        out.adjustments().single().has("taxRate") shouldBe false
    }

    @Test
    fun `INV-AC-30186 case i a failing lookup of a credit note propagates the same exception`() {
        val failure = IllegalStateException("no such version")
        val orig = Doc(listOf(L(1, "SR", "9.00")), listOf(S("SR", "9.00")))
        val derived =
            Derived(
                listOf(netLine(1, "SR"), netLine(2000, "SR")),
                listOf(NetSubtotal("SR", BigDecimal("1.00"), BigDecimal("0.09"))),
                NetTotals(BigDecimal("1.00"), BigDecimal("0.09"), BigDecimal("1.09")),
                listOf(
                    NetCreditNote(
                        uuid(1),
                        1,
                        null,
                        UUID(0, 1),
                        Direction.SALE,
                        DocumentFunction.CREDIT_NOTE,
                        "SGD",
                        null,
                        listOf(netLine(1, "SR")),
                        emptyList(),
                        NetTotals(BigDecimal("1.00"), BigDecimal("0.09"), BigDecimal("1.09")),
                    ),
                ),
            )
        val thrown =
            assertThrows<IllegalStateException> {
                JacksonNetDerivedVersions { id, _ -> if (id == original) newVersion(text(orig)) else throw failure }
                    .build(original, 1, derived)
            }
        thrown shouldBeSameInstanceAs failure
    }

    @Test
    fun `INV-AC-30186 case j the note is read at its own version and the original at the base version`() {
        val orig = Doc(listOf(L(1, "SR", "9.00")), listOf(S("SR", "9.00")))
        val note = Note(uuid(1), 3, Doc(listOf(L(1, "SR", "7.00")), listOf(S("SR", "7.00"))))
        val out = build(orig, listOf(note), baseVersion = 1)
        out.adjustments().single().rateOrNull() shouldBe "7.00"
    }

    @Test
    fun `INV-AC-30186 case k one deviating item of three notes leaves the subtotal without a rate`() {
        fun run(
            deviating: Int,
            item: Int,
            variant: String?,
        ): JsonNode {
            val notes =
                (0..2).map { n ->
                    val dev = n == deviating
                    Note(
                        uuid(n + 1),
                        1,
                        Doc(
                            listOf(L(1, "SR", if (dev && item == 0) variant else "9.00")),
                            listOf(S("SR", if (dev && item == 1) variant else "9.00")),
                        ),
                    )
                }
            return build(Doc(listOf(L(1, "SR", "9.00")), listOf(S("SR", "9.00"))), notes)
        }
        listOf(null, "8.00").forEach { v ->
            (0..2).forEach { n -> (0..1).forEach { i -> run(n, i, v).sub("SR").has("taxRate") shouldBe false } }
        }
        run(-1, 0, null).sub("SR").rateOrNull() shouldBe "9.00"
    }

    @Test
    fun `INV-AC-30186 case l one deviating line of six leaves the subtotal without a rate`() {
        fun lines(
            dev: Int,
            variant: String?,
        ) = (0..2).map { L(10 + it, "SR", if (it == dev) variant else "9.00") }

        fun run(
            inNote: Boolean,
            dev: Int,
            variant: String?,
        ) = build(
            Doc(lines(if (inNote) -1 else dev, variant), listOf(S("SR", "9.00"))),
            listOf(Note(uuid(1), 1, Doc(lines(if (inNote) dev else -1, variant), listOf(S("SR", "9.00"))))),
        )
        listOf(null, "8.00").forEach { v ->
            listOf(false, true).forEach { n ->
                (0..2).forEach { p ->
                    run(n, p, v).sub("SR").has("taxRate") shouldBe
                        false
                }
            }
        }
        run(false, -1, null).sub("SR").rateOrNull() shouldBe "9.00"
    }
}
