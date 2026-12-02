package com.dynokore.gst.payload.application.build

import com.dynokore.gst.payload.application.payload.PayloadReadyFacts
import com.dynokore.gst.payload.application.payload.PublishPayloadReady
import com.dynokore.gst.payload.domain.ClassifiedFinding
import com.dynokore.gst.payload.domain.MdeResult
import com.dynokore.gst.payload.domain.Severity
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

class BuildPayloadTest {
    private val d1 = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val d2 = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val d3 = UUID.fromString("00000000-0000-0000-0000-000000000003")
    private val d4 = UUID.fromString("00000000-0000-0000-0000-000000000004")
    private val d5 = UUID.fromString("00000000-0000-0000-0000-000000000005")
    private val small = "<Invoice/>".toByteArray()
    private val big = ByteArray(10_485_761)

    private fun input(aggregate: String? = "AGG-2026-0001") =
        BuildInput("ENT-1", "{}", aggregate, null, null, transactionDate = LocalDate.parse("2000-02-01"))

    private val ready = ArrayList<PayloadReadyFacts>()
    private val rejected = ArrayList<PayloadRejectedFacts>()
    private val seen = HashSet<Pair<UUID, Int>>()
    private var decisionText: String? = "TYPE_2"
    private val firstTimeCheck = true

    private val readerMap = mapOf(d1 to input(), d2 to input(), d3 to input(), d5 to input())

    private fun build(
        types: Map<UUID, String> = emptyMap(),
        projections: Map<UUID, Projection> =
            mapOf(
                d1 to Projection.Built(small, "MDE-7", "{}", "mde-core"),
                d2 to Projection.Built(big),
                d3 to Projection.Blocked("{\"finding\":\"BLOCK\"}"),
                d5 to Projection.Blocked("{\"finding\":\"BLOCK\"}", packVersion = "MDE-7"),
            ),
        layerOne: LayerOneCheck = NOT_WIRED,
        layerTwo: MdeLayerTwoCheck = MdeLayerTwoCheck { _, _, _, _ -> MdeResult.Complete },
    ): BuildPayload {
        val byDoc = readerMap
        var current: UUID? = null
        return BuildPayload(
            inputs = { doc, _ ->
                current = doc
                byDoc[doc]
            },
            decisions = { _, _ -> types[current] ?: decisionText },
            projector = { _, _ -> projections.getValue(current!!) },
            families = { "PINT_SG" },
            ready = PublishPayloadReady { ready += it },
            rejected = { rejected += it },
            outcomes = { doc, v -> !firstTimeCheck || seen.add(doc to v) },
            layerOne = layerOne,
            releases = acceptingSelector(),
            layerTwo = layerTwo,
            recorder = { },
        )
    }

    private fun sha(b: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b))

    @Test
    fun `INV-AC-22863 built version stages one payload ready`() {
        build().run(d1, 1)
        ready.size shouldBe 1
        rejected.size shouldBe 0
        val f = ready.single()
        f.submissionType shouldBe "2"
        f.aggregateId shouldBe "AGG-2026-0001"
        f.payloadBytes.contentEquals(small) shouldBe true
        f.payloadSha256 shouldBe sha(small)
        f.entityRef shouldBe "ENT-1"
        f.specificationVersion shouldBe "PINT_SG"
    }

    @Test
    fun `INV-AC-22863 rerun stages nothing`() {
        val uc = build()
        uc.run(d1, 1)
        uc.run(d1, 1)
        ready.size shouldBe 1
        rejected.size shouldBe 0
    }

    @Test
    fun `INV-AC-22863 oversized payload is rejected with PAY-010`() {
        build().run(d2, 1)
        ready.size shouldBe 0
        rejected.single().code shouldBe "PAY-010"
    }

    @Test
    fun `INV-AC-22863 blocked projection is rejected with its trace`() {
        build().run(d3, 1)
        ready.size shouldBe 0
        rejected.single().validationTrace shouldBe "{\"finding\":\"BLOCK\"}"
    }

    @Test
    fun `INV-AC-22863 missing input is not ready`() {
        assertThrows(BuildNotReady::class.java) { build().run(d4, 1) }
        ready.size shouldBe 0
        rejected.size shouldBe 0
    }

    @Test
    fun `INV-AC-22863 absent decision is not ready`() {
        decisionText = null
        assertThrows(BuildNotReady::class.java) { build().run(d1, 1) }
        ready.size shouldBe 0
    }

    @Test
    fun `INV-AC-22863 type is mapped to the payload spelling`() {
        val expected = mapOf("TYPE_1A" to "1A", "TYPE_1B" to "1B", "TYPE_2" to "2", "TYPE_3" to "3")
        expected.forEach { (decision, spelling) ->
            ready.clear()
            seen.clear()
            build(types = mapOf(d1 to decision)).run(d1, 1)
            ready.single().submissionType shouldBe spelling
        }
        assertThrows(IllegalStateException::class.java) { build(types = mapOf(d1 to "2")).run(d1, 2) }
    }

    @Test
    fun `INV-AC-23594 packVersions of a blocked projection`() {
        build().run(d5, 1)
        rejected.single().packVersions shouldBe listOf(PackVersionFact("MDE", "MDE-7"))
    }

    @Test
    fun `INV-AC-23594 no packVersions without a pack`() {
        build().run(d3, 1)
        rejected.single().packVersions shouldBe null
    }

    @Test
    fun `INV-AC-23594 PAY-010 has no packVersions`() {
        build(projections = mapOf(d2 to Projection.Built(big))).run(d2, 1)
        rejected.single().code shouldBe "PAY-010"
        rejected.single().packVersions shouldBe null
    }

    private fun assertNothingStaged(
        projection: Projection.Built,
        layerTwo: MdeLayerTwoCheck,
    ): Throwable {
        val useCase = build(projections = mapOf(d1 to projection), layerTwo = layerTwo)
        val error = assertThrows(Throwable::class.java) { useCase.run(d1, 1) }
        ready.size shouldBe 0
        rejected.size shouldBe 0
        return error
    }

    private val complete = MdeLayerTwoCheck { _, _, _, _ -> MdeResult.Complete }

    @Test
    fun `INV-AC-26067 a projection without pack contents throws and stages nothing`() {
        val error = assertNothingStaged(Projection.Built(small, "MDE-7", null, "mde-core"), complete)
        error.message shouldBe "the projection has no MDE pack contents"
    }

    @Test
    fun `INV-AC-26067 a projection without a pack version throws and stages nothing`() {
        val error = assertNothingStaged(Projection.Built(small, packContents = "{}"), complete)
        error.message shouldBe "the projection has no MDE pack version"
    }

    @Test
    fun `INV-AC-26067 an error of the layer-two check propagates and nothing is staged`() {
        val failure = IllegalArgumentException("pack contents cannot be judged")
        val error =
            assertNothingStaged(Projection.Built(small, "MDE-7", "{}", "mde-core")) { _, _, _, _ -> throw failure }
        error shouldBeSameInstanceAs failure
    }

    @Test
    fun `INV-AC-26067 layer two is called once with the built bytes, the contents, the release and the type`() {
        val bytes = "<Invoice>checked</Invoice>".toByteArray()
        val contents = "{\"rows\":\"CONTENTS-OF-CASE-F\"}"
        val calls = ArrayList<List<Any>>()
        build(
            projections = mapOf(d1 to Projection.Built(bytes, "MDE-7", contents, "mde-core")),
            layerTwo = { checked, packContents, release, submissionType ->
                calls += listOf(checked.toList(), packContents, release, submissionType)
                MdeResult.Complete
            },
        ).run(d1, 1)
        calls shouldBe listOf(listOf(bytes.toList(), contents, "SYNTH-A", "TYPE_2"))
        ready.size shouldBe 1
    }

    @Test
    fun `INV-AC-26067 both layers block and the one rejection names both packs and every decision`() {
        val decision =
            RejectionDecision("PAY-002", "R-1", listOf(DecisionPackVersion("SCH", "1")), emptyList())
        val schematron = PackVersionFact(BuildPayload.SCHEMATRON_PACK_TYPE, "SCH-4")
        build(
            layerOne = { _, _ ->
                LayerOneResult(
                    listOf(ClassifiedFinding("R-1", Severity.BLOCK, "PAY-002")),
                    listOf(decision),
                    listOf(schematron),
                )
            },
            layerTwo = { _, _, _, _ -> MdeResult.Missing(listOf("IBT-022")) },
        ).run(d1, 1)
        ready.size shouldBe 0
        val r = rejected.single()
        r.code shouldBe "PAY-002"
        r.packVersions shouldBe listOf(PackVersionFact("MDE", "MDE-7"), schematron)
        r.decisions shouldBe
            listOf(
                decision,
                RejectionDecision("PAY-001", "IBT-022", listOf(DecisionPackVersion("MDE", "MDE-7")), emptyList()),
            )
    }
}
