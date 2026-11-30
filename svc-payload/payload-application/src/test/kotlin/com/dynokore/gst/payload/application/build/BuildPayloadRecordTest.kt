package com.dynokore.gst.payload.application.build

import com.dynokore.gst.payload.application.payload.PayloadReadyFacts
import com.dynokore.gst.payload.application.payload.PublishPayloadReady
import com.dynokore.gst.payload.domain.ClassifiedFinding
import com.dynokore.gst.payload.domain.MdeResult
import com.dynokore.gst.payload.domain.Severity
import com.dynokore.platform.integrationcanon.AcceptanceCalendar
import com.dynokore.platform.integrationcanon.AcceptanceEntry
import com.dynokore.platform.integrationcanon.ReleaseOrder
import com.dynokore.platform.integrationcanon.SpecVersion
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/** INV-AC-30262: what a build records, when, and that a failed record stages nothing. */
class BuildPayloadRecordTest {
    private val doc = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val small = "<Invoice/>".toByteArray()

    private val records = ArrayList<BuiltPayloadRecord>()
    private val ready = ArrayList<PayloadReadyFacts>()
    private val rejected = ArrayList<PayloadRejectedFacts>()
    private val seen = HashSet<Pair<UUID, Int>>()

    private val release = SpecVersion("SYNTH-A")

    /** Accepts the release on the submission date 2000-07-15, or accepts none when [refuse]. */
    private fun selector(refuse: Boolean): SpecificationReleaseSelector {
        val entry =
            AcceptanceEntry(release, LocalDate.parse("2000-01-01"), if (refuse) LocalDate.parse("2000-06-30") else null)
        val calendar = AcceptanceCalendar.of(ReleaseOrder.of(listOf(release)), listOf(entry))
        return SpecificationReleaseSelector({ calendar }, { LocalDate.parse("2000-07-15") })
    }

    private fun build(
        projection: Projection = Projection.Built(small, "MDE-7", "{}", "mde-core"),
        layerOne: LayerOneResult = LayerOneResult(emptyList(), emptyList(), emptyList()),
        refuse: Boolean = false,
        recorder: BuiltPayloadRecorder = BuiltPayloadRecorder { records += it },
    ) = BuildPayload(
        inputs = { _, _ ->
            BuildInput("ENT-1", "{}", "AGG-1", null, null, transactionDate = LocalDate.parse("2000-02-01"))
        },
        decisions = { _, _ -> "TYPE_2" },
        projector = { _, _ -> projection },
        families = { "PINT_SG" },
        ready = PublishPayloadReady { ready += it },
        rejected = { rejected += it },
        outcomes = { d, v -> seen.add(d to v) },
        layerOne = LayerOneCheck { _, _ -> layerOne },
        releases = selector(refuse),
        layerTwo = { _, _, _, _ -> MdeResult.Complete },
        recorder = recorder,
    )

    private fun schematron(
        type: String,
        version: String,
    ) = LayerOneResult(emptyList(), emptyList(), listOf(PackVersionFact(type, version)))

    @Test
    fun `INV-AC-30262 a staged build records family release pack version and hash without a Schematron version`() {
        build().run(doc, 1)
        val staged = ready.single()
        records.single() shouldBe
            BuiltPayloadRecord(doc, 1, "PINT_SG", "SYNTH-A", "mde-core", "MDE-7", null, staged.payloadSha256)
        staged.specificationVersion shouldBe records.single().specificationFamily
        staged.docUuid shouldBe records.single().docUuid
        staged.version shouldBe records.single().version
    }

    @Test
    fun `INV-AC-30262 a staged build records the Schematron version of layer one`() {
        build(layerOne = schematron(BuildPayload.SCHEMATRON_PACK_TYPE, "SCH-3")).run(doc, 1)
        records.single().schematronPackVersion shouldBe "SCH-3"
        records.single().builtSha256 shouldBe ready.single().payloadSha256
        records.single().specificationRelease shouldBe "SYNTH-A"
    }

    @Test
    fun `INV-AC-30262 a look-alike pack type is not the Schematron item`() {
        build(layerOne = schematron("schematron-severity", "SEV-1")).run(doc, 1)
        records.single().schematronPackVersion shouldBe null
    }

    @Test
    fun `INV-AC-30262 a projection that names no pack writes no record and stages nothing`() {
        assertThrows(IllegalStateException::class.java) { build(projection = Projection.Built(small)).run(doc, 1) }
        records.size shouldBe 0
        ready.size shouldBe 0
    }

    @Test
    fun `INV-AC-30262 a blocked projection writes no record`() {
        build(projection = Projection.Blocked("{}", "MDE-7")).run(doc, 1)
        rejected.size shouldBe 1
        records.size shouldBe 0
    }

    @Test
    fun `INV-AC-30262 a release refusal writes no record`() {
        build(refuse = true).run(doc, 1)
        rejected.single().code shouldBe ReleaseRefusal.CODE
        records.size shouldBe 0
    }

    @Test
    fun `INV-AC-30262 a PAY-010 rejection writes no record`() {
        build(projection = Projection.Built(ByteArray(10_485_761), "MDE-7", "{}", "mde-core")).run(doc, 1)
        rejected.single().code shouldBe "PAY-010"
        records.size shouldBe 0
    }

    @Test
    fun `INV-AC-30262 a layer-one block writes no record`() {
        val block =
            LayerOneResult(listOf(ClassifiedFinding("R-1", Severity.BLOCK, "PAY-002")), emptyList(), emptyList())
        build(layerOne = block).run(doc, 1)
        rejected.single().code shouldBe "PAY-002"
        records.size shouldBe 0
    }

    @Test
    fun `INV-AC-30262 a repeated build of a recorded version writes no second record`() {
        val build = build()
        build.run(doc, 1)
        build.run(doc, 1)
        records.size shouldBe 1
        ready.size shouldBe 1
    }

    @Test
    fun `INV-AC-30262 a recorder that fails propagates and no PayloadReady is staged`() {
        val boom = BuiltPayloadRecorder { throw IllegalStateException("record failed") }
        val e = assertThrows(IllegalStateException::class.java) { build(recorder = boom).run(doc, 1) }
        e.message shouldBe "record failed"
        ready.size shouldBe 0
        rejected.size shouldBe 0
    }
}
