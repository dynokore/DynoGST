package com.dynokore.gst.reconciliation.adapters.export

import org.apache.pdfbox.pdmodel.PDDocument
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class ExportFontsTest {
    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path
    }

    private val latin = "fonts/NotoSans-Regular.ttf"
    private val tamil = "fonts/NotoSansTamil-Regular.ttf"
    private val simplifiedChinese = "fonts/NotoSansSC-Regular.ttf"
    private val notices = listOf("NotoSans-OFL.txt", "NotoSansTamil-OFL.txt", "NotoSansSC-OFL.txt")
    private val licenceText = "SIL OPEN FONT LICENSE Version 1.1"

    /** The classpath resources under `fonts`, materialised once (they sit in a jar on the test classpath). */
    private fun resourceDir(): Path {
        val dir = shared.resolve("real")
        if (Files.exists(dir)) return dir
        Files.createDirectories(dir)
        val uri =
            ExportFonts::class.java.classLoader
                .getResource(ExportFonts.RECORD)!!
                .toURI()
        val opened = if (uri.scheme == "jar") FileSystems.newFileSystem(uri, emptyMap<String, Any>()) else null
        try {
            val source = Path.of(uri).parent
            Files.list(source).use { s -> s.forEach { Files.copy(it, dir.resolve(it.fileName.toString())) } }
        } finally {
            opened?.close()
        }
        return dir
    }

    private fun copy(into: Path): Path {
        val target = into.resolve("fonts")
        Files.createDirectories(target)
        Files.list(resourceDir()).use { s -> s.forEach { Files.copy(it, target.resolve(it.fileName.toString())) } }
        return target
    }

    private fun sha(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun flipByte(file: Path) {
        val b = Files.readAllBytes(file)
        b[b.size / 2] = (b[b.size / 2] + 1).toByte()
        Files.write(file, b)
    }

    private fun rewriteRecord(
        dir: Path,
        f: (List<String>) -> List<String>,
    ) {
        val tsv = dir.resolve("fonts.tsv")
        Files.writeString(tsv, f(Files.readAllLines(tsv)).joinToString("\n", postfix = "\n"))
    }

    /** The table tags of an sfnt file with the offset of each table. */
    private fun tablesOf(font: ByteArray): Map<String, Int> {
        val b = ByteBuffer.wrap(font)
        return (0 until b.getShort(4).toInt())
            .map { 12 + 16 * it }
            .associate { String(font, it, 4, Charsets.US_ASCII) to b.getInt(it + 8) }
    }

    /** The family name (name ID 1) of an sfnt file. */
    private fun familyOf(font: ByteArray): String = nameOf(font, 1)

    /** The Windows Unicode record of name [id], read from the `name` table of an sfnt file. */
    private fun nameOf(
        font: ByteArray,
        id: Int,
    ): String {
        val b = ByteBuffer.wrap(font)
        val nameAt = tablesOf(font).getValue("name")
        val count = b.getShort(nameAt + 2).toInt()
        val strings = nameAt + (b.getShort(nameAt + 4).toInt() and 0xFFFF)
        for (i in 0 until count) {
            val r = nameAt + 6 + 12 * i
            if (b.getShort(r).toInt() == 3 && b.getShort(r + 6).toInt() == id) {
                val len = b.getShort(r + 8).toInt() and 0xFFFF
                val off = b.getShort(r + 10).toInt() and 0xFFFF
                return String(font, strings + off, len, Charsets.UTF_16BE)
            }
        }
        error("no name $id")
    }

    /** Every problem of a fonts directory, each naming its file; empty means the record is complete. */
    private fun problems(dir: Path): List<String> {
        val out = mutableListOf<String>()
        val fonts = ExportFonts(dir)
        val rows =
            try {
                fonts.records()
            } catch (e: IllegalStateException) {
                return listOf(e.message!!)
            }
        rows.forEach { r ->
            try {
                val bytes = fonts.fontBytes(r.file)
                val family = familyOf(bytes)
                if (family != r.family) out += "${r.file}: name table family $family differs from ${r.family}"
            } catch (e: IllegalStateException) {
                out += e.message!!
            }
        }
        val known = rows.map { it.file.removePrefix("fonts/") } + notices + "fonts.tsv"
        Files.list(dir).use { s ->
            s.map { it.fileName.toString() }.filter { it !in known }.forEach {
                out +=
                    "$it: not listed in fonts.tsv"
            }
        }
        notices.forEach { n ->
            val text = Files.readString(dir.resolve(n))
            if (text.isBlank() || !text.contains(licenceText)) out += "$n: blank or without the licence text"
        }
        return out
    }

    @Test
    fun `INV-AC-24553 the committed resources are complete`() {
        assertEquals(emptyList<String>(), problems(resourceDir()))
    }

    @Test
    fun `INV-AC-24553 exactly three fonts are listed in the order Latin, Tamil, Noto Sans SC`() {
        val rows = ExportFonts().records()
        assertEquals(listOf(latin, tamil, simplifiedChinese), rows.map { it.file })
        assertEquals(listOf("Noto Sans", "Noto Sans Tamil", "Noto Sans SC"), rows.map { it.family })
        assertEquals(listOf(latin, tamil, simplifiedChinese), ExportFonts.FILES)
    }

    @Test
    fun `INV-AC-24553 fonts tsv has the header and non-blank columns with OFL-1-1 and the digest of each file`() {
        val lines = Files.readAllLines(resourceDir().resolve("fonts.tsv")).filter { it.isNotBlank() }
        assertEquals(ExportFonts.HEADER, lines.first().split('\t'))
        assertEquals(
            listOf("file", "family", "version", "upstream_url", "sha256", "licence", "copyright", "derivation"),
            lines.first().split('\t'),
        )
        assertEquals(4, lines.size)
        lines.drop(1).forEach { row -> assertTrue(row.split('\t').none { it.isBlank() }, row) }
        ExportFonts().records().forEach { r ->
            assertEquals("OFL-1.1", r.licence)
            assertTrue(listOf(r.family, r.version, r.upstreamUrl, r.copyright).none { it.isBlank() })
            assertEquals(
                sha(
                    ExportFonts::class.java.classLoader
                        .getResourceAsStream(r.file)!!
                        .use { it.readAllBytes() },
                ),
                r.sha256,
            )
        }
    }

    @Test
    fun `INV-AC-24553 the notice files hold the licence text as a substring`() {
        notices.forEach { n ->
            val text = Files.readString(resourceDir().resolve(n))
            assertFalse(text.isBlank())
            assertTrue(text.contains(licenceText), n)
        }
    }

    @Test
    fun `INV-AC-24553 no file other than the seven is under fonts`() {
        val names = Files.list(resourceDir()).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(
            listOf(
                "NotoSans-OFL.txt",
                "NotoSans-Regular.ttf",
                "NotoSansSC-OFL.txt",
                "NotoSansSC-Regular.ttf",
                "NotoSansTamil-OFL.txt",
                "NotoSansTamil-Regular.ttf",
                "fonts.tsv",
            ).sorted(),
            names,
        )
    }

    @Test
    fun `INV-AC-24553 a changed byte is found and names the file`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        flipByte(dir.resolve("NotoSansTamil-Regular.ttf"))
        assertTrue(problems(dir).any { it.startsWith(tamil) })
    }

    @Test
    fun `INV-AC-24553 a renamed font file is found and names the file`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        Files.move(dir.resolve("NotoSans-Regular.ttf"), dir.resolve("NotoSans-Regular2.ttf"))
        val found = problems(dir)
        assertTrue(found.any { it.startsWith(latin) }, found.toString())
        assertTrue(found.any { it.startsWith("NotoSans-Regular2.ttf") }, found.toString())
    }

    @Test
    fun `INV-AC-24553 a row with licence OFL-1-1-RFN is found`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        rewriteRecord(dir) { l -> l.map { it.replace("\tOFL-1.1\t", "\tOFL-1.1-RFN\t") } }
        assertTrue(problems(dir).any { it.startsWith("fonts/NotoSans-Regular.ttf") && it.contains("licence") })
    }

    @Test
    fun `INV-AC-24553 a row with an empty sha256 is found`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        rewriteRecord(dir) { l ->
            l.map { row ->
                row
                    .split('\t')
                    .mapIndexed { i, c ->
                        if (i == 4 &&
                            c.length == 64
                        ) {
                            ""
                        } else {
                            c
                        }
                    }.joinToString("\t")
            }
        }
        assertTrue(problems(dir).any { it.startsWith(latin) && it.contains("blank") })
    }

    @Test
    fun `INV-AC-24553 a fourth font file is found and named`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        Files.copy(dir.resolve("NotoSans-Regular.ttf"), dir.resolve("NotoSansTC-Regular.ttf"))
        assertEquals(listOf("NotoSansTC-Regular.ttf: not listed in fonts.tsv"), problems(dir))
    }

    @Test
    fun `INV-AC-24553 an empty notice file is found and a longer line holding the text passes`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        Files.writeString(dir.resolve("NotoSans-OFL.txt"), "")
        assertEquals(listOf("NotoSans-OFL.txt: blank or without the licence text"), problems(dir))
        Files.writeString(dir.resolve("NotoSans-OFL.txt"), "xx $licenceText - 26 February 2007 yy\n")
        assertEquals(emptyList<String>(), problems(dir))
    }

    @Test
    fun `INV-AC-24553 swapped rows are refused`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        rewriteRecord(dir) { l -> listOf(l[0], l[2], l[1], l[3]) }
        val e = assertThrows<IllegalStateException> { ExportFonts(dir).records() }
        assertTrue(e.message!!.contains("order"))
    }

    @Test
    fun `INV-AC-24553 a byte changed after one successful load makes the next load fail naming the file`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        val fonts = ExportFonts(dir)
        PDDocument().use { assertEquals(3, fonts.load(it).size) }
        flipByte(dir.resolve("NotoSans-Regular.ttf"))
        val e = assertThrows<IllegalStateException> { PDDocument().use { d -> fonts.load(d) } }
        assertTrue(e.message!!.contains(latin))
    }

    @Test
    fun `INV-AC-24553 load embeds each font as a subset`() {
        PDDocument().use { doc ->
            val loaded = ExportFonts().load(doc)
            assertEquals(3, loaded.size)
            assertTrue(loaded.all { it.isEmbedded })
        }
    }

    @Test
    fun `INV-AC-24553 fontBytes of each name equals the resource and the digest of its row`() {
        val fonts = ExportFonts()
        fonts.records().forEach { r ->
            val bytes = fonts.fontBytes(r.file)
            assertArrayEquals(
                ExportFonts::class.java.classLoader
                    .getResourceAsStream(r.file)!!
                    .use { it.readAllBytes() },
                bytes,
            )
            assertEquals(r.sha256, sha(bytes))
        }
    }

    @Test
    fun `INV-AC-24553 fontBytes after a changed byte throws naming the file`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        val fonts = ExportFonts(dir)
        fonts.fontBytes(latin)
        flipByte(dir.resolve("NotoSans-Regular.ttf"))
        assertTrue(assertThrows<IllegalStateException> { fonts.fontBytes(latin) }.message!!.contains(latin))
    }

    @Test
    fun `INV-AC-24553 fontBytes of any other name throws IllegalArgumentException naming it`() {
        listOf(
            "fonts/NotoSans-Regular.TTF",
            "fonts/OFL.txt",
            "fonts/NotoSans-OFL.txt",
            "fonts/NotoSansSC-Regular.TTF",
            "fonts/NotoSansSC-OFL.txt",
            "",
            "fonts/../fonts/NotoSans-Regular.ttf",
        ).forEach { name ->
            val e = assertThrows<IllegalArgumentException> { ExportFonts().fontBytes(name) }
            assertTrue(e.message!!.contains(name))
        }
    }

    @Test
    fun `INV-AC-24553 writing into the returned array does not change the next result`() {
        val fonts = ExportFonts()
        val first = fonts.fontBytes(latin)
        val expected = first.copyOf()
        first.fill(0)
        val second = fonts.fontBytes(latin)
        assertNotEquals(first.toList(), second.toList())
        assertArrayEquals(expected, second)
    }

    private fun resourceBytes(name: String): ByteArray =
        ExportFonts::class.java.classLoader
            .getResourceAsStream(name)!!
            .use { it.readAllBytes() }

    @Test
    fun `INV-AC-24553 the derivation cells are none for the unmodified fonts and the recorded instancer run`() {
        val recorded =
            "source_sha256=d68bafcb48a2707749396aa12bbbd833cb70401f3a9a689fd2902c7e0d295964;" +
                "tool=fonttools==4.69.1;" +
                "wheel_sha256=20e9dfac71694d9eeae48bb53c877bdf43b914794d69a769940728a1929cc835;" +
                "command=fonttools varLib.instancer NotoSansSC-VF.ttf wght=400 --update-name-table " +
                "--no-recalc-timestamp -o NotoSansSC-Regular.ttf"
        assertEquals(listOf("none", "none", recorded), ExportFonts().records().map { it.derivation })
    }

    @Test
    fun `INV-AC-24553 a row with a blank derivation is refused naming the file`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        rewriteRecord(dir) { l -> l.map { if (it.startsWith(latin)) it.removeSuffix("none") + " " else it } }
        val found = problems(dir)
        assertTrue(found.any { it.startsWith(latin) && it.contains("blank") }, found.toString())
    }

    @Test
    fun `INV-AC-24553 the Noto Sans SC row and resource have the pinned digest`() {
        val pinned = "ee0196181d143544016fdae98b4fa83db18536c249068fec361c5a60ef3d9fb7"
        assertEquals(pinned, ExportFonts().records().single { it.file == simplifiedChinese }.sha256)
        assertEquals(pinned, sha(resourceBytes(simplifiedChinese)))
    }

    @Test
    fun `INV-AC-24553 the Noto Sans SC notice has the pinned digest`() {
        assertEquals(
            "6a73f9541c2de74158c0e7cf6b0a58ef774f5a780bf191f2d7ec9cc53efe2bf2",
            sha(resourceBytes("fonts/NotoSansSC-OFL.txt")),
        )
    }

    @Test
    fun `INV-AC-24553 the Noto Sans SC file has glyf outlines and no variation tables`() {
        val tables = tablesOf(resourceBytes(simplifiedChinese)).keys
        assertTrue("glyf" in tables, tables.toString())
        assertFalse("fvar" in tables, tables.toString())
        assertFalse("gvar" in tables, tables.toString())
    }

    @Test
    fun `INV-AC-24553 the Noto Sans SC file has the weight class 400`() {
        val font = resourceBytes(simplifiedChinese)
        // OS/2: version (uint16), xAvgCharWidth (int16), usWeightClass (uint16)
        assertEquals(400, ByteBuffer.wrap(font).getShort(tablesOf(font).getValue("OS/2") + 4).toInt())
    }

    @Test
    fun `INV-AC-24553 the Noto Sans SC names are the Regular PostScript name and the copyright of its row`() {
        // the rows are read from the file itself, so this case judges the name table and not the digest
        val row =
            Files
                .readAllLines(resourceDir().resolve("fonts.tsv"))
                .single { it.startsWith(simplifiedChinese) }
                .split('\t')
        val font = resourceBytes(simplifiedChinese)
        assertEquals("NotoSansSC-Regular", nameOf(font, 6))
        assertEquals(row[6], nameOf(font, 0))
    }

    @Test
    fun `INV-AC-24553 a changed byte of the Noto Sans SC file makes fontBytes and load throw naming it`(
        @TempDir tmp: Path,
    ) {
        val dir = copy(tmp)
        val fonts = ExportFonts(dir)
        fonts.fontBytes(simplifiedChinese)
        PDDocument().use { fonts.load(it) }
        flipByte(dir.resolve("NotoSansSC-Regular.ttf"))
        val bytes = assertThrows<IllegalStateException> { fonts.fontBytes(simplifiedChinese) }
        assertTrue(bytes.message!!.contains(simplifiedChinese))
        val load = assertThrows<IllegalStateException> { PDDocument().use { d -> fonts.load(d) } }
        assertTrue(load.message!!.contains(simplifiedChinese))
    }
}
