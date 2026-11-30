package com.dynokore.gst.tenancy.adapters.http

import com.dynokore.gst.tenancy.application.certification.CertificationHistoryPosition
import com.dynokore.gst.tenancy.application.period.PagePosition
import com.dynokore.gst.tenancy.application.rendition.RenditionHistoryPosition
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import com.dynokore.platform.serviceruntime.binding.SecretStore
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * INV-AC-30460: a cursor key reference is `<directory>/<file>`, a plain file in a directory that only this service
 * mounts. The mounts are written with literal paths, never with the constants under test, and read through the real
 * [MountedFileSecretStore].
 */
class CursorSecretReferenceFormTest {
    @TempDir
    lateinit var temp: Path

    // made per run: no key text lives in the source
    private val current = randomKey()
    private val previous = randomKey()
    private val now = Instant.parse("2026-11-30T02:00:00Z")

    private fun randomKey() = UUID.randomUUID().toString() + UUID.randomUUID()

    private class Cursor(
        val name: String,
        val issue: (SecretStore) -> String,
        val accepts: (SecretStore, String) -> Unit,
    )

    private fun cursors(): List<Cursor> {
        val period = PagePosition(LocalDate.parse("2026-06-01"), "2026M06")
        val rendition = RenditionHistoryPosition(Instant.parse("2026-11-05T01:02:03.123456Z"), 7L)
        val certification = CertificationHistoryPosition(Instant.parse("2026-11-05T01:02:03.123456Z"), 7L)
        val scope = PackDeltaScope("ENT-1", "USR-1", "SG-CAL", "2026.2")
        return listOf(
            Cursor(
                "PeriodListCursor",
                { PeriodListCursor(it).issue("ENT-1", "USR-1", period, now) },
                { s, t -> PeriodListCursor(s).open(t, "ENT-1", "USR-1", now) shouldBe period },
            ),
            Cursor(
                "PackDeltaCursor",
                { PackDeltaCursor(it).issue(scope, "2026-06", now) },
                { s, t -> PackDeltaCursor(s).open(t, scope, now) shouldBe "2026-06" },
            ),
            Cursor(
                "RenditionAttestationCursor",
                { RenditionAttestationCursor(it).issue("ENT-1", "USR-1", rendition, now) },
                { s, t -> RenditionAttestationCursor(s).open(t, "ENT-1", "USR-1", now) shouldBe rendition },
            ),
            Cursor(
                "SandboxCertificationCursor",
                { SandboxCertificationCursor(it).issue("ENT-1", "USR-1", certification, now) },
                { s, t -> SandboxCertificationCursor(s).open(t, "ENT-1", "USR-1", now) shouldBe certification },
            ),
        )
    }

    private fun mount(
        name: String,
        vararg files: Pair<String, String>,
    ): Path {
        val root = Files.createDirectory(temp.resolve(name))
        files.forEach { (path, value) ->
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, value)
        }
        return root
    }

    /** A mount that signs and verifies with [key] alone. */
    private fun onlyCurrent(
        name: String,
        key: String,
    ) = MountedFileSecretStore(mount(name, "tenancy-svc/period-list-cursor-key" to key))

    /** The chart layout: one directory per mounted object, holding only plain files and no deeper directory. */
    private fun assertFlat(root: Path) {
        val entries = Files.walk(root).use { walk -> walk.filter { it != root }.toList() }
        entries.any { it.isRegularFile() } shouldBe true
        entries.forEach {
            val depth = root.relativize(it).nameCount
            withClue(root.relativize(it)) {
                ((depth == 1 && it.isDirectory()) || (depth == 2 && it.isRegularFile())) shouldBe true
            }
        }
    }

    private fun refusalOf(block: () -> Unit): ClosedErrorCode? =
        try {
            block()
            null
        } catch (e: ApiRefusal) {
            e.code
        }

    @Test
    fun `INV-AC-30460 reads each secret from a flat mount directory`() {
        PeriodListCursor.CURRENT_SECRET shouldBe "tenancy-svc/period-list-cursor-key"
        PeriodListCursor.PREVIOUS_SECRET shouldBe "tenancy-svc/period-list-cursor-key-previous"
        RenditionAttestationCursor.CURRENT_SECRET shouldBe "tenancy-svc/period-list-cursor-key"
        RenditionAttestationCursor.PREVIOUS_SECRET shouldBe "tenancy-svc/period-list-cursor-key-previous"
        SandboxCertificationCursor.CURRENT_SECRET shouldBe "tenancy-svc/period-list-cursor-key"
        SandboxCertificationCursor.PREVIOUS_SECRET shouldBe "tenancy-svc/period-list-cursor-key-previous"
        val root =
            mount(
                "new-references",
                "tenancy-svc/period-list-cursor-key" to current,
                "tenancy-svc/period-list-cursor-key-previous" to previous,
            )
        assertFlat(root)
        val store = MountedFileSecretStore(root)
        val currentOnly = onlyCurrent("current-only", current)
        val earlier = onlyCurrent("before-rotation", previous)

        cursors().forEach { cursor ->
            withClue(cursor.name) {
                cursor.accepts(currentOnly, cursor.issue(store))
                cursor.accepts(store, cursor.issue(earlier))
            }
        }
    }

    @Test
    fun `INV-AC-30460 does not read an old reference`() {
        val root =
            mount(
                "old-references",
                "tenancy/period-list-cursor-key" to current,
                "tenancy/period-list-cursor-key-previous" to previous,
            )
        assertFlat(root)
        val store = MountedFileSecretStore(root)
        val signedWithCurrent = onlyCurrent("signer-current", current)
        val signedWithPrevious = onlyCurrent("signer-previous", previous)

        cursors().forEach { cursor ->
            withClue(cursor.name) {
                refusalOf { cursor.issue(store) } shouldBe ClosedErrorCode.INTERNAL_ERROR
                listOf(signedWithCurrent, signedWithPrevious).forEach { signer ->
                    val token = cursor.issue(signer)
                    refusalOf { cursor.accepts(store, token) } shouldBe ClosedErrorCode.INTERNAL_ERROR
                }
            }
        }
    }

    /** With a usable current key, so that the previous key is really looked up. */
    @Test
    fun `INV-AC-30460 does not read an old reference for the previous key`() {
        val root =
            mount(
                "old-previous-reference",
                "tenancy-svc/period-list-cursor-key" to current,
                "tenancy/period-list-cursor-key-previous" to previous,
            )
        assertFlat(root)
        val store = MountedFileSecretStore(root)
        val earlier = onlyCurrent("signer-previous", previous)

        cursors().forEach { cursor ->
            withClue(cursor.name) {
                val token = cursor.issue(earlier)
                refusalOf { cursor.accepts(store, token) } shouldBe ClosedErrorCode.CONTRACT_VIOLATION
            }
        }
    }
}
