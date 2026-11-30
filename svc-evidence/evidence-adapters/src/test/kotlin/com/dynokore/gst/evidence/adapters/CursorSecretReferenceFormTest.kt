package com.dynokore.gst.evidence.adapters

import com.dynokore.gst.evidence.adapters.http.ChainPageCursor
import com.dynokore.gst.evidence.adapters.http.SampleCheckCursor
import com.dynokore.gst.evidence.application.artefact.SampleCheckPosition
import com.dynokore.gst.evidence.application.lookup.ChainCursor
import com.dynokore.gst.evidence.application.lookup.ChainItemKind
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/** INV-AC-30458: each cursor key is a plain file in one directory of the mount root, as the chart mounts a secret. */
class CursorSecretReferenceFormTest {
    @TempDir
    lateinit var root: Path

    private val currentKey = "c".repeat(32)
    private val previousKey = "p".repeat(32)
    private val at = Instant.parse("2026-11-10T02:00:00Z")

    /** The two references of one cursor class, written here as literals. */
    private class Refs(
        val current: String,
        val previous: String,
    )

    /** One cursor class over the real store: how it makes a cursor and whether it accepts one. */
    private class Subject(
        val name: String,
        val refs: Refs,
        val old: Refs,
        val make: (Path) -> String,
        val accepts: (Path, String) -> Boolean,
    )

    private fun chain(): Subject {
        val tenant = TenantId(UUID.fromString("00000000-0000-0000-0000-000000000001"))
        val last = ChainCursor(Instant.parse("2026-03-20T03:10:00Z"), ChainItemKind.ACKNOWLEDGEMENT, 7)

        fun cursor(mount: Path) = ChainPageCursor(MountedFileSecretStore(mount))
        return Subject(
            "chain",
            Refs("evidence/chain-cursor-key", "evidence/chain-cursor-key-previous"),
            Refs("evidence.chain-cursor-key", "evidence.chain-cursor-key-previous"),
            { cursor(it).issue(tenant, "U1", "A1", last, at) },
            { mount, token -> cursor(mount).open(token, tenant, "U1", "A1", at) == last },
        )
    }

    private fun sampleCheck(): Subject {
        val last = SampleCheckPosition(Instant.parse("2026-11-01T00:00:00Z"), "ref-1", "a".repeat(64))

        fun cursor(mount: Path) = SampleCheckCursor(MountedFileSecretStore(mount))
        return Subject(
            "sample check",
            Refs("evidence/sample-check-cursor-key", "evidence/sample-check-cursor-key-previous"),
            Refs("evidence.sample-check-cursor-key", "evidence.sample-check-cursor-key-previous"),
            { cursor(it).issue("E1", "U1", last, at) },
            { mount, token -> cursor(mount).open(token, "E1", "U1", at) == last },
        )
    }

    private fun mount(
        name: String,
        files: Map<String, String>,
    ): Path {
        val mount = Files.createDirectories(root.resolve(name))
        files.forEach { (reference, value) ->
            val file = mount.resolve(reference)
            Files.createDirectories(file.parent)
            Files.writeString(file, value)
        }
        return mount
    }

    private fun filesOf(mount: Path): List<Path> =
        Files.walk(mount).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map { mount.relativize(it) }.toList()
        }

    @Test
    fun `INV-AC-30458 reads each secret from a flat mount directory`() {
        ChainPageCursor.CURRENT_SECRET shouldBe "evidence/chain-cursor-key"
        ChainPageCursor.PREVIOUS_SECRET shouldBe "evidence/chain-cursor-key-previous"
        SampleCheckCursor.CURRENT_SECRET shouldBe "evidence/sample-check-cursor-key"
        SampleCheckCursor.PREVIOUS_SECRET shouldBe "evidence/sample-check-cursor-key-previous"

        listOf(chain(), sampleCheck()).forEach { subject ->
            withClue(subject.name) {
                val first =
                    mount(
                        "${subject.name} new",
                        mapOf(subject.refs.current to currentKey, subject.refs.previous to previousKey),
                    )
                filesOf(first).map { it.nameCount } shouldBe listOf(2, 2)
                val onlyCurrent = mount("${subject.name} only current", mapOf(subject.refs.current to currentKey))
                val onlyPrevious = mount("${subject.name} only previous", mapOf(subject.refs.current to previousKey))

                val made = subject.make(first)
                subject.accepts(first, made) shouldBe true
                subject.accepts(onlyCurrent, made) shouldBe true
                subject.accepts(onlyPrevious, made) shouldBe false
                subject.accepts(first, subject.make(onlyPrevious)) shouldBe true
            }
        }
    }

    @Test
    fun `INV-AC-30458 does not read an old reference`() {
        listOf(chain(), sampleCheck()).forEach { subject ->
            withClue(subject.name) {
                val signsCurrent = mount("${subject.name} signs current", mapOf(subject.refs.current to currentKey))
                val signsPrevious = mount("${subject.name} signs previous", mapOf(subject.refs.current to previousKey))
                val madeWithCurrent = subject.make(signsCurrent)
                val madeWithPrevious = subject.make(signsPrevious)

                val second =
                    mount(
                        "${subject.name} old",
                        mapOf(subject.old.current to currentKey, subject.old.previous to previousKey),
                    )
                shouldThrow<IllegalStateException> { subject.make(second) }
                shouldThrow<IllegalStateException> { subject.accepts(second, madeWithCurrent) }
                shouldThrow<IllegalStateException> { subject.accepts(second, madeWithPrevious) }

                // The current key is readable here, so a fallback for the previous key alone would show.
                val oldPrevious =
                    mount(
                        "${subject.name} old previous",
                        mapOf(subject.refs.current to currentKey, subject.old.previous to previousKey),
                    )
                subject.accepts(oldPrevious, madeWithCurrent) shouldBe true
                subject.accepts(oldPrevious, madeWithPrevious) shouldBe false
            }
        }
    }
}
