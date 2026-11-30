package com.dynokore.platform.evidencestore.exportpackage

import com.dynokore.platform.evidencestore.EntityRef
import com.dynokore.platform.evidencestore.PeriodRef
import com.dynokore.platform.tenancykernel.TenantId
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

@Suppress("LargeClass") // one test per case of the package criteria, each on its own written package
class AuditPackWriterTest {
    private val tenant = TenantId(UUID.fromString("11111111-2222-3333-4444-555555555555"))
    private val entity = PackageScope.EntityPeriod(tenant, EntityRef("entity-1"), PeriodRef("2026-Q3"))
    private val at = Instant.parse("2026-10-30T23:59:58.123Z")
    private val sig = byteArrayOf(0x30, 0x03, 1, 2, 3)
    private val pem = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----"
    private val tagNames =
        listOf(
            "bagit.txt",
            "bag-info.txt",
            "README.txt",
            "manifest-sha256.txt",
            "verification-report.txt",
            "verification-report.p7s",
            "verification-key.pem",
        )
    private val report = "Result: PASSED\nChain-Length: 12\n"

    private fun onePerClass() =
        PackageContentClass.entries.mapIndexed {
            i,
            c,
            ->
            PackageItem(c, "item$i.dat", ByteArray(i + 3) { (it + i).toByte() })
        }

    private fun disk(
        dir: Path,
        files: PackageFiles,
    ): Path {
        files.paths.forEach { p ->
            val f = dir.resolve(p)
            Files.createDirectories(f.parent)
            Files.write(f, files.bytes(p)!!)
        }
        return dir
    }

    private fun sha(b: ByteArray) =
        MessageDigest
            .getInstance(
                "SHA-256",
            ).digest(b)
            .joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }

    private fun lines(p: Path) = String(Files.readAllBytes(p), Charsets.UTF_8).removeSuffix("\n").split("\n")

    private fun info(root: Path) =
        lines(root.resolve("bag-info.txt")).associate {
            it.substringBefore(": ") to
                it.substringAfter(": ")
        }

    @Test
    fun `INV-AC-13401 one item of each class gives a valid bag`(
        @TempDir dir: Path,
    ) {
        val items = onePerClass()
        val root = disk(dir, AuditPackWriter.write(entity, items, at, report, sig, pem))
        (tagNames + "tagmanifest-sha256.txt").forEach { assertTrue(Files.isRegularFile(root.resolve(it)), it) }
        assertEquals(
            listOf("BagIt-Version: 1.0", "Tag-File-Character-Encoding: UTF-8"),
            lines(root.resolve("bagit.txt")),
        )
        val manifest = lines(root.resolve("manifest-sha256.txt"))
        assertEquals(6, manifest.size)
        assertEquals(manifest.sortedBy { it.substringAfter("  ") }, manifest)
        manifest.forEach { l ->
            val (digest, path) = l.split("  ", limit = 2)
            assertTrue(path.startsWith("data/"))
            assertEquals(sha(Files.readAllBytes(root.resolve(path))), digest)
        }
        val tags = lines(root.resolve("tagmanifest-sha256.txt"))
        assertEquals(
            tagNames,
            tags.map { it.substringAfter("  ") },
        )
        tags.forEach { l ->
            val (digest, path) = l.split("  ", limit = 2)
            assertEquals(sha(Files.readAllBytes(root.resolve(path))), digest)
        }
        val i = info(root)
        assertEquals("${items.sumOf { it.bytes().size }}.6", i["Payload-Oxum"])
        PackageContentClass.entries.forEach { assertEquals("1", i["Item-Count-${it.directory}"]) }
        assertEquals("2026-10-30T23:59:58.123Z", i["Generated-At"])
        assertEquals("2026-10-30", i["Bagging-Date"])
        val readme = String(Files.readAllBytes(root.resolve("README.txt")), Charsets.UTF_8)
        assertTrue(readme.contains("RFC 8493") && readme.contains("sha256sum -c manifest-sha256.txt"))
        PackageContentClass.entries.forEach { assertTrue(readme.contains(it.directory)) }
    }

    @Test
    fun `INV-AC-13401 scope decides kind and entity lines`(
        @TempDir a: Path,
        @TempDir b: Path,
    ) {
        val ep = info(disk(a, AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)))
        assertEquals("AUDIT_PACK", ep["Package-Kind"])
        assertEquals("entity-1", ep["Entity"])
        assertEquals("2026-Q3", ep["Period"])
        assertEquals(tenant.value.toString(), ep["Tenant"])
        val whole = AuditPackWriter.write(PackageScope.WholeTenant(tenant), onePerClass(), at, null, null, null)
        val wt = info(disk(b, whole))
        assertEquals("OFFBOARDING", wt["Package-Kind"])
        assertFalse(wt.containsKey("Entity") || wt.containsKey("Period"))
        assertEquals(tenant.value.toString(), wt["Tenant"])
    }

    @Test
    fun `INV-AC-13401 a class without item states 0`(
        @TempDir dir: Path,
    ) {
        val items =
            listOf(
                PackageItem(PackageContentClass.AUDIT_LOG, "a.log", byteArrayOf(1)),
                PackageItem(PackageContentClass.AUDIT_LOG, "b.log", byteArrayOf(2, 3)),
            )
        val i = info(disk(dir, AuditPackWriter.write(entity, items, at, report, sig, pem)))
        PackageContentClass.entries.forEach {
            assertEquals(if (it == PackageContentClass.AUDIT_LOG) "2" else "0", i["Item-Count-${it.directory}"])
        }
        assertEquals("3.2", i["Payload-Oxum"])
    }

    @Test
    fun `INV-AC-13401 zero items`(
        @TempDir dir: Path,
    ) {
        val files = AuditPackWriter.write(entity, emptyList(), at, report, sig, pem)
        val root = disk(dir, files)
        val i = info(root)
        assertEquals("0.0", i["Payload-Oxum"])
        PackageContentClass.entries.forEach { assertEquals("0", i["Item-Count-${it.directory}"]) }
        assertEquals(0, Files.size(root.resolve("manifest-sha256.txt")))
        assertEquals(8, files.paths.size)
    }

    @Test
    fun `INV-AC-13401 bytes that are not UTF-8 are kept`(
        @TempDir dir: Path,
    ) {
        val bad = byteArrayOf(0xC3.toByte(), 0x28, 0xFF.toByte())
        val root =
            disk(
                dir,
                AuditPackWriter.write(
                    entity,
                    listOf(PackageItem(PackageContentClass.TRANSMITTED_XML, "x.xml", bad)),
                    at,
                    report,
                    sig,
                    pem,
                ),
            )
        assertArrayEquals(bad, Files.readAllBytes(root.resolve("data/transmitted-xml/x.xml")))
        assertTrue(lines(root.resolve("manifest-sha256.txt")).single().startsWith(sha(bad) + "  "))
    }

    @Test
    fun `INV-AC-13401 same input gives same bytes in any item order`() {
        val items = onePerClass()
        val a = AuditPackWriter.write(entity, items, at, report, sig, pem)
        val b = AuditPackWriter.write(entity, items, at, report, sig, pem)
        val c = AuditPackWriter.write(entity, items.reversed(), at, report, sig, pem)
        assertEquals(a.paths, b.paths)
        assertEquals(a.paths, c.paths)
        a.paths.forEach {
            assertArrayEquals(a.bytes(it), b.bytes(it), it)
            assertArrayEquals(a.bytes(it), c.bytes(it), it)
        }
        assertEquals(a.paths.sorted(), a.paths)
    }

    @Test
    fun `INV-AC-13401 names with a slash, two dots or a percent sign are refused`() {
        listOf("a/b", "..", ".hidden", "a b", "x%25", "", "a\\b", "a".repeat(129)).forEach {
            assertThrows(IllegalArgumentException::class.java, {
                PackageItem(PackageContentClass.AUDIT_LOG, it, byteArrayOf())
            }, "'$it'")
        }
        PackageItem(PackageContentClass.AUDIT_LOG, "a".repeat(128), byteArrayOf())
    }

    @Test
    fun `duplicate class and name is refused and names the item`() {
        val items =
            listOf(
                PackageItem(PackageContentClass.AUDIT_LOG, "a.log", byteArrayOf(1)),
                PackageItem(PackageContentClass.AUDIT_LOG, "a.log", byteArrayOf(2)),
            )
        val e =
            assertThrows(IllegalArgumentException::class.java) {
                AuditPackWriter.write(entity, items, at, report, sig, pem)
            }
        assertTrue(e.message!!.contains("a.log"))
        AuditPackWriter.write(
            entity,
            listOf(items[0], PackageItem(PackageContentClass.TRANSMITTED_XML, "a.log", byteArrayOf())),
            at,
            report,
            sig,
            pem,
        )
    }

    @Test
    fun `a line feed in a bag-info value is refused`() {
        val s = PackageScope.EntityPeriod(tenant, EntityRef("a\nb"), PeriodRef("p"))
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(s, emptyList(), at, report, sig, pem)
        }
        val r = PackageScope.EntityPeriod(tenant, EntityRef("a"), PeriodRef("p\rq"))
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(r, emptyList(), at, report, sig, pem)
        }
    }

    @Test
    fun `the item holds its own copy of the bytes`() {
        val src = byteArrayOf(1, 2, 3)
        val item = PackageItem(PackageContentClass.AUDIT_LOG, "a.log", src)
        src[0] = 9
        val out = item.bytes()
        assertArrayEquals(byteArrayOf(1, 2, 3), out)
        out[1] = 9
        assertArrayEquals(byteArrayOf(1, 2, 3), item.bytes())
        val files = AuditPackWriter.write(entity, listOf(item), at, report, sig, pem)
        files.bytes("data/audit-log/a.log")!![0] = 7
        assertArrayEquals(byteArrayOf(1, 2, 3), files.bytes("data/audit-log/a.log"))
    }

    private fun tagLines(f: PackageFiles) =
        String(f.bytes("tagmanifest-sha256.txt")!!, Charsets.UTF_8).trimEnd('\n').split("\n")

    @Test
    fun `INV-AC-24773 report is a root tag file with its bytes and its checksum in the tag manifest`() {
        val f = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        assertArrayEquals(report.toByteArray(Charsets.UTF_8), f.bytes("verification-report.txt"))
        assertTrue(tagLines(f).contains("${sha(report.toByteArray(Charsets.UTF_8))}  verification-report.txt"))
        val readme = String(f.bytes("README.txt")!!, Charsets.UTF_8)
        assertTrue(readme.contains("verification-report.txt"))
    }

    @Test
    fun `INV-AC-24773 report is exactly at the root and not under data`() {
        val f = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        assertEquals(listOf("verification-report.txt"), f.paths.filter { it.endsWith("verification-report.txt") })
        assertTrue(f.paths.none { it.startsWith("data/") && it.contains("verification") })
        assertNull(f.bytes("Verification-Report.txt"))
        assertEquals(6, f.paths.count { it.startsWith("data/") })
    }

    @Test
    fun `INV-AC-24773 a final newline is added when missing and kept when present`() {
        val a = AuditPackWriter.write(entity, emptyList(), at, "Result: PASSED", sig, pem)
        val b = AuditPackWriter.write(entity, emptyList(), at, "Result: PASSED\n", sig, pem)
        assertArrayEquals("Result: PASSED\n".toByteArray(), a.bytes("verification-report.txt"))
        assertArrayEquals("Result: PASSED\n".toByteArray(), b.bytes("verification-report.txt"))
    }

    @Test
    fun `INV-AC-24773 report text is written in UTF-8`() {
        val f = AuditPackWriter.write(entity, emptyList(), at, "Digest: caf\u00e9\n", sig, pem)
        assertArrayEquals("Digest: caf\u00e9\n".toByteArray(Charsets.UTF_8), f.bytes("verification-report.txt"))
    }

    @Test
    fun `INV-AC-24773 the report leaves bag-info and the six directories as before`() {
        val a = AuditPackWriter.write(entity, onePerClass(), at, "one\n", sig, pem)
        val b = AuditPackWriter.write(entity, onePerClass(), at, "two two\n", sig, pem)
        assertArrayEquals(a.bytes("bag-info.txt"), b.bytes("bag-info.txt"))
        assertEquals(PackageContentClass.entries.size, 6)
        assertEquals(
            listOf(
                "transmitted-xml",
                "acknowledgements",
                "decision-traces",
                "reconciliation-work-papers",
                "source-document-references",
                "audit-log",
            ),
            PackageContentClass.entries.map { it.directory },
        )
    }

    @Test
    fun `INV-AC-24773 the written package passes the verifier`() {
        val f = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        val src =
            object : PackageSource {
                override fun paths(): Set<String> = f.paths.toSet()

                override fun read(path: String): ByteArray = f.bytes(path)!!
            }
        assertTrue(PackageVerifier.verify(src) is PackageVerification.Valid)
    }

    @Test
    fun `INV-AC-24773 a whole-tenant package has no report and refuses one`() {
        val w = PackageScope.WholeTenant(tenant)
        assertNull(AuditPackWriter.write(w, onePerClass(), at, null, null, null).bytes("verification-report.txt"))
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(w, onePerClass(), at, report, null, null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(w, onePerClass(), at, "", null, null)
        }
    }

    @Test
    fun `INV-AC-24773 an entity-and-period package refuses a null and a blank report`() {
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(entity, onePerClass(), at, null, sig, pem)
        }
        listOf("", " ", "\n", " \t\r\n").forEach {
            assertThrows(
                IllegalArgumentException::class.java,
                { AuditPackWriter.write(entity, onePerClass(), at, it, sig, pem) },
                "'$it'",
            )
        }
    }

    @Test
    fun `INV-AC-24773 same input gives byte-identical output`() {
        val a = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        val b = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        assertEquals(a.paths, b.paths)
        a.paths.forEach { assertArrayEquals(a.bytes(it), b.bytes(it), it) }
    }

    @Test
    fun `INV-AC-24773 one changed byte of the report is a tag digest mismatch`() {
        val f = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        val m = f.paths.associateWith { f.bytes(it)!! }.toMutableMap()
        m["verification-report.txt"]!![0] = (m["verification-report.txt"]!![0] + 1).toByte()
        val src =
            object : PackageSource {
                override fun paths(): Set<String> = m.keys.toSet()

                override fun read(path: String): ByteArray = m[path]!!
            }
        val v = PackageVerifier.verify(src)
        assertTrue(v is PackageVerification.Invalid)
        assertTrue(
            (v as PackageVerification.Invalid).problems.any {
                it.code == PackageProblemCode.TAG_DIGEST_MISMATCH && it.path == "verification-report.txt"
            },
        )
    }

    private fun src(f: Map<String, ByteArray>) =
        object : PackageSource {
            override fun paths(): Set<String> = f.keys.toSet()

            override fun read(path: String): ByteArray = f.getValue(path)
        }

    @Test
    fun `INV-AC-27739 both tag files are written and listed`() {
        val f = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem)
        assertArrayEquals(sig, f.bytes("verification-report.p7s"))
        val keyBytes = (pem + "\n").toByteArray(Charsets.UTF_8)
        assertArrayEquals(keyBytes, f.bytes("verification-key.pem"))
        assertFalse(String(f.bytes("verification-key.pem")!!, Charsets.UTF_8).contains("\r"))
        assertTrue(tagLines(f).contains("${sha(sig)}  verification-report.p7s"))
        assertTrue(tagLines(f).contains("${sha(keyBytes)}  verification-key.pem"))
        val readme = String(f.bytes("README.txt")!!, Charsets.UTF_8)
        assertTrue(readme.contains("verification-report.p7s") && readme.contains("verification-key.pem"))
        assertTrue(PackageVerifier.verify(src(f.paths.associateWith { f.bytes(it)!! })) is PackageVerification.Valid)
        val twice = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem + "\n")
        assertArrayEquals(keyBytes, twice.bytes("verification-key.pem"))
        listOf("\r\n", "\n\n").forEach {
            val g = AuditPackWriter.write(entity, onePerClass(), at, report, sig, pem + it)
            assertArrayEquals(keyBytes, g.bytes("verification-key.pem"))
        }
    }

    @Test
    fun `INV-AC-27739 one file alone is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(entity, onePerClass(), at, report, sig, null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(entity, onePerClass(), at, report, null, pem)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(entity, onePerClass(), at, null, sig, pem)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(entity, onePerClass(), at, " ", sig, pem)
        }
    }

    @Test
    fun `INV-AC-27739 a whole-tenant scope refuses a signature`() {
        val w = PackageScope.WholeTenant(tenant)
        assertThrows(
            IllegalArgumentException::class.java,
        ) { AuditPackWriter.write(w, onePerClass(), at, null, sig, pem) }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { AuditPackWriter.write(w, onePerClass(), at, report, sig, pem) }
    }

    @Test
    fun `INV-AC-27739 a blank key or an empty signature is refused`() {
        listOf("", " ", "\n").forEach {
            assertThrows(IllegalArgumentException::class.java) {
                AuditPackWriter.write(entity, onePerClass(), at, report, sig, it)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(entity, onePerClass(), at, report, ByteArray(0), pem)
        }
    }

    private fun refusal(
        scope: PackageScope,
        verificationReport: String?,
        reportSignature: ByteArray?,
        verificationKeyPem: String?,
    ): String =
        assertThrows(IllegalArgumentException::class.java) {
            AuditPackWriter.write(scope, onePerClass(), at, verificationReport, reportSignature, verificationKeyPem)
        }.message!!

    private fun assertNames(
        message: String,
        argument: String,
    ) = assertTrue(message.startsWith("$argument: "), message)

    @Test
    fun `INV-AC-27779 an entity-and-period package without a signature is refused`() {
        assertNames(refusal(entity, report, null, pem), "reportSignature")
    }

    @Test
    fun `INV-AC-27779 an empty signature is refused`() {
        assertNames(refusal(entity, report, ByteArray(0), pem), "reportSignature")
    }

    @Test
    fun `INV-AC-27779 a package without a key is refused`() {
        assertNames(refusal(entity, report, sig, null), "verificationKeyPem")
    }

    @Test
    fun `INV-AC-27779 a blank key is refused`() {
        listOf("", " ", "\n", " \t\r\n").forEach {
            assertNames(refusal(entity, report, sig, it), "verificationKeyPem")
        }
    }

    @Test
    fun `INV-AC-27779 a whole-tenant package with a signature, a key or a report is refused`() {
        val w = PackageScope.WholeTenant(tenant)
        listOf(report, "").forEach { assertNames(refusal(w, it, null, null), "verificationReport") }
        listOf(sig, ByteArray(0)).forEach { assertNames(refusal(w, null, it, null), "reportSignature") }
        listOf(pem, "").forEach { assertNames(refusal(w, null, null, it), "verificationKeyPem") }
        refusal(w, report, sig, pem)
    }

    @Test
    fun `INV-AC-27779 a whole-tenant package with three nulls is written`() {
        val f = AuditPackWriter.write(PackageScope.WholeTenant(tenant), onePerClass(), at, null, null, null)
        assertEquals(
            listOf("README.txt", "bag-info.txt", "bagit.txt", "manifest-sha256.txt", "tagmanifest-sha256.txt"),
            f.paths.filterNot { it.startsWith("data/") },
        )
        assertTrue(PackageVerifier.verify(src(f.paths.associateWith { f.bytes(it)!! })) is PackageVerification.Valid)
    }

    @Test
    fun `INV-AC-27779 write and assemble have exactly one six-parameter form`() {
        listOf(
            AuditPackWriter::class.java to "write",
            AuditPackAssembler::class.java to "assemble",
        ).forEach { (type, name) ->
            val methods = type.declaredMethods
            assertEquals(listOf(6), methods.filter { it.name == name }.map { it.parameterCount }, name)
            assertEquals(emptyList<String>(), methods.map { it.name }.filter { it.startsWith("$name$") }, name)
        }
    }

    // The package of INV-AC-30093: a 36-character entity reference, one item of each content class and a
    // report whose lines are at most 80 characters, one of them with a 64-character period digest.
    private val printEntityRef = "6f1c2a9e-4b7d-4e3a-9c15-8d2f0a6b7e41"
    private val printReport = "Result: PASSED\nperiodDigest: ${"0123456789abcdef".repeat(4)}\nChain-Length: 12\n"

    private fun printPackage() =
        AuditPackWriter.write(
            PackageScope.EntityPeriod(tenant, EntityRef(printEntityRef), PeriodRef("2026-Q3")),
            onePerClass(),
            at,
            printReport,
            sig,
            pem,
        )

    private fun textLines(
        f: PackageFiles,
        path: String,
    ) = String(f.bytes(path)!!, Charsets.UTF_8).removeSuffix("\n").split("\n")

    @Test
    fun `INV-AC-30093 every line of the three description files has at most 80 code points`() {
        assertEquals(36, printEntityRef.length)
        val f = printPackage()
        listOf("README.txt", "bag-info.txt", "verification-report.txt").forEach { path ->
            textLines(f, path).forEach { line ->
                assertTrue(line.codePointCount(0, line.length) <= 80, "$path: '$line'")
            }
        }
        assertTrue(textLines(f, "bag-info.txt").contains("Entity: $printEntityRef"))
        assertTrue(
            textLines(f, "verification-report.txt").any { it.matches(Regex("periodDigest: [0-9a-f]{64}")) },
        )
        assertArrayEquals(printReport.toByteArray(Charsets.UTF_8), f.bytes("verification-report.txt"))
    }

    @Test
    fun `INV-AC-30093 the README text is only re-broken`() {
        val collapsed = textLines(printPackage(), "README.txt").joinToString(" ").replace(Regex("\\s+"), " ")
        assertEquals(
            "This directory is a BagIt 1.0 package (RFC 8493) of evidence items. " +
                "Content is under data/, one directory per content class: " +
                "data/transmitted-xml/ data/acknowledgements/ data/decision-traces/ " +
                "data/reconciliation-work-papers/ data/source-document-references/ data/audit-log/ " +
                "bag-info.txt states the scope, the time, the total size (Payload-Oxum) " +
                "and the item count of each class. " +
                "manifest-sha256.txt lists the SHA-256 of every file under data/; " +
                "tagmanifest-sha256.txt lists the SHA-256 of the other description files. " +
                "verification-report.txt, when present, states the integrity status of the period at export time " +
                "and is listed in tagmanifest-sha256.txt. " +
                "verification-report.p7s, when present, is the detached CMS signature (RFC 5652) over that report " +
                "and verification-key.pem is the certificate to verify it; " +
                "both are listed in tagmanifest-sha256.txt. " +
                "To check the content, run this from the package root: sha256sum -c manifest-sha256.txt",
            collapsed,
        )
    }

    @Test
    fun `INV-AC-30093 the README keeps the sha256sum command on one line`() {
        assertTrue(textLines(printPackage(), "README.txt").contains("  sha256sum -c manifest-sha256.txt"))
    }
}
