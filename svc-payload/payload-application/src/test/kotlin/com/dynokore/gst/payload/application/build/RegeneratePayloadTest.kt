package com.dynokore.gst.payload.application.build

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** INV-AC-26170 (use case half): one case per result of [RegeneratePayload]. */
class RegeneratePayloadTest {
    private val doc = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val bytes = "<Invoice/>".toByteArray()
    private val input = BuildInput("ENT-1", "{}", null, "SALE", true)

    private fun sha(b: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b))

    private fun record(sha: String = sha(bytes)) =
        BuiltPayloadRecord(doc, 1, "PINT_SG", "REL-1", "mde-core", "1", null, sha)

    private val calls = ArrayList<Pair<BuildInput, String>>()

    private fun use(
        projection: () -> Projection = { Projection.Built(bytes) },
        stored: BuildInput? = input,
        decision: String? = "TYPE_2",
        record: BuiltPayloadRecord? = record(),
        hasProjector: Boolean = true,
    ) = RegeneratePayload(
        inputs = { _, _ -> stored },
        types = { _, _ -> decision },
        records = { _, _ -> record },
        projectors =
            RecordedProjectorSource {
                if (!hasProjector) {
                    null
                } else {
                    PayloadProjector { i, d ->
                        calls += i to d
                        projection()
                    }
                }
            },
    )

    @Test
    fun `INV-AC-26170 identical bytes give identicalToBuilt true and one call with the stored arguments`() {
        val result = use().run(doc, 1).shouldBeInstanceOf<Regeneration.Regenerated>()
        result.bytes.contentEquals(bytes) shouldBe true
        result.record shouldBe record()
        result.identicalToBuilt shouldBe true
        calls shouldBe listOf(input to "TYPE_2")
    }

    @Test
    fun `INV-AC-26170 a different recorded SHA-256 gives identicalToBuilt false`() {
        val result =
            use(
                record = record(sha = "0".repeat(64)),
            ).run(doc, 1).shouldBeInstanceOf<Regeneration.Regenerated>()
        result.identicalToBuilt shouldBe false
    }

    @Test
    fun `INV-AC-26170 a blocked projection gives the blocked trace`() {
        use({ Projection.Blocked("{\"reason\":\"X\"}", "1") }).run(doc, 1) shouldBe
            Regeneration.Blocked("{\"reason\":\"X\"}")
    }

    @Test
    fun `INV-AC-26170 an absent input decision record or projector is not available and projects nothing`() {
        use(stored = null).run(doc, 1) shouldBe Regeneration.NotAvailable
        use(decision = null).run(doc, 1) shouldBe Regeneration.NotAvailable
        use(record = null).run(doc, 1) shouldBe Regeneration.NotAvailable
        use(hasProjector = false).run(doc, 1) shouldBe Regeneration.NotAvailable
        calls shouldBe emptyList()
    }

    @Test
    fun `INV-AC-26170 a BuildNotReady of the projector propagates`() {
        shouldThrow<BuildNotReady> { use({ throw BuildNotReady("no pack") }).run(doc, 1) }
    }
}
