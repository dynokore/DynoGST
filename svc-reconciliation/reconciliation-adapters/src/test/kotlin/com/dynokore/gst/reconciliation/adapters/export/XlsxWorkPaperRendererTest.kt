package com.dynokore.gst.reconciliation.adapters.export

import com.dynokore.gst.reconciliation.application.workpaper.WorkPaperVarianceShare
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportAttestation
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportBox
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportContentTypes
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportFormat
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportReconcilingItem
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportRelaxedControl
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportRows
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportUnmappedLine
import com.dynokore.gst.reconciliation.application.workpaper.export.WorkPaperExport
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.PageMargin
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.util.DefaultTempFileCreationStrategy
import org.apache.poi.util.TempFile
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

class XlsxWorkPaperRendererTest {
    private val renderer = XlsxWorkPaperRenderer()

    private fun fixture(attestation: ExportAttestation? = ExportAttestation("user-7", "2026-11-18T10:00:00Z")) =
        WorkPaperExport(
            runId = "run-1",
            entityRef = "entity-1",
            periodRef = "2026-Q3",
            preparedAt = "2026-11-18T09:00:00Z",
            returnVersion = 2,
            returnForm = "F5",
            boxes =
                listOf(
                    ExportBox(
                        "5",
                        "100.00",
                        "90.00",
                        "10.00",
                        listOf(WorkPaperVarianceShare("MATERIAL", "10.00")),
                        listOf("doc-b", "doc-a"),
                        listOf(
                            ExportReconcilingItem("doc-b", 1, 2, "4.50", listOf("ev-2", "=SUM(A1:A2)")),
                            ExportReconcilingItem("doc-a", 1, 1, "5.50", listOf("ev-1")),
                        ),
                    ),
                    ExportBox(
                        "6",
                        "20.00",
                        "20.00",
                        "0.00",
                        emptyList(),
                        listOf("doc-c"),
                        listOf(ExportReconcilingItem("doc-c", 3, 1, "-1.25", listOf("ev-3"))),
                    ),
                ),
            unexplainedResidual = "0.00",
            relaxedControls = listOf(ExportRelaxedControl("RC-1", "Relaxed control one")),
            attestation = attestation,
            unmappedLines = listOf(ExportUnmappedLine("doc-z", 1, 4, "XX")),
        )

    private fun read(bytes: ByteArray) = XSSFWorkbook(ByteArrayInputStream(bytes))

    private fun rows(sheet: Sheet): List<List<String>> =
        (0..sheet.lastRowNum).map { r -> sheet.getRow(r).map { it.stringCellValue } }

    private fun timing(classes: List<WorkPaperVarianceShare>) =
        fixture().copy(
            boxes =
                listOf(
                    ExportBox("B1", "90.00", "100.00", "10.00", classes, listOf("D8", "D9"), emptyList()),
                ),
        )

    private fun boxCells(export: WorkPaperExport): Pair<String, String> {
        read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { wb ->
            val sheet = wb.getSheet("Boxes")
            val rows = rows(sheet)
            val header = rows[0]
            return rows[1][header.indexOf("variance class")] to rows[1][header.indexOf("supporting documents")]
        }
    }

    @Test
    fun `INV-AC-27681 the boxes sheet shows TIMING_DIFFERENCE 10_00 and the references D8 and D9`() {
        val (cls, docs) = boxCells(timing(listOf(WorkPaperVarianceShare("TIMING_DIFFERENCE", "10.00"))))
        assertEquals("TIMING_DIFFERENCE 10.00", cls)
        assertEquals("D8\nD9", docs)
    }

    @Test
    fun `INV-AC-27681 with no class no cell of the workbook holds TIMING_DIFFERENCE`() {
        val bytes = renderer.render(timing(emptyList()), ExportFormat.SPREADSHEET).bytes
        read(bytes).use { wb ->
            val all = (0 until wb.numberOfSheets).flatMap { rows(wb.getSheetAt(it)) }.flatten()
            assertEquals(false, all.any { it.contains("TIMING_DIFFERENCE") })
        }
    }

    @Test
    fun `INV-AC-24329 content type is the spreadsheet media type`() {
        assertEquals(ExportContentTypes.SPREADSHEET, renderer.render(fixture(), ExportFormat.SPREADSHEET).contentType)
    }

    @Test
    fun `INV-AC-24329 items sheet equals the single row list in order`() {
        val export = fixture()
        val expected = ExportRows.of(export)
        read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { wb ->
            val items = rows(wb.getSheet("Items"))
            assertEquals(listOf("box", "document", "version", "line", "amount", "evidence"), items[0])
            assertEquals(3, expected.size)
            assertEquals(expected.size, items.size - 1)
            expected.forEachIndexed { i, r ->
                assertEquals(
                    listOf(
                        r.box,
                        r.docUuid,
                        r.version.toString(),
                        r.lineNumber.toString(),
                        r.amount,
                        r.evidenceRefs.joinToString("\n"),
                    ),
                    items[i + 1],
                )
            }
        }
    }

    @Test
    fun `INV-AC-24329 every cell is a text cell and an equals sign stays text`() {
        read(renderer.render(fixture(), ExportFormat.SPREADSHEET).bytes).use { wb ->
            val cells = wb.flatMap { sheet -> sheet.flatMap { row -> row.toList() } }
            assertEquals(true, cells.isNotEmpty())
            cells.forEach { assertEquals(CellType.STRING, it.cellType, "${it.sheet.sheetName}!${it.address}") }
            val evidence = wb.getSheet("Items").getRow(2).getCell(5)
            assertEquals(CellType.STRING, evidence.cellType)
            assertEquals("ev-2\n=SUM(A1:A2)", evidence.stringCellValue)
            val names = wb.map { it.sheetName }
            assertEquals(listOf("Summary", "Boxes", "Items", "RelaxedControls", "UnmappedLines"), names)
        }
    }

    @Test
    fun `INV-AC-24329 a cell that starts with an equals sign is a string cell`() {
        val export =
            fixture().copy(relaxedControls = listOf(ExportRelaxedControl("=1+1", "=cmd")))
        read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { wb ->
            val cell = wb.getSheet("RelaxedControls").getRow(1).getCell(0)
            assertEquals(CellType.STRING, cell.cellType)
            assertEquals("=1+1", cell.stringCellValue)
        }
    }

    @Test
    fun `INV-AC-24329 boxes relaxed controls and unmapped lines equal the model`() {
        read(renderer.render(fixture(), ExportFormat.SPREADSHEET).bytes).use { wb ->
            assertEquals(
                listOf(
                    listOf("box", "submitted", "filed", "variance", "variance class", "supporting documents"),
                    listOf("5", "100.00", "90.00", "10.00", "MATERIAL 10.00", "doc-b\ndoc-a"),
                    listOf("6", "20.00", "20.00", "0.00", "", "doc-c"),
                ),
                rows(wb.getSheet("Boxes")),
            )
            assertEquals(
                listOf(listOf("code", "description"), listOf("RC-1", "Relaxed control one")),
                rows(wb.getSheet("RelaxedControls")),
            )
            assertEquals(
                listOf(listOf("document", "version", "line", "tax code"), listOf("doc-z", "1", "4", "XX")),
                rows(wb.getSheet("UnmappedLines")),
            )
        }
    }

    @Test
    fun `INV-AC-24661 the variance classes cell joins every class with its amount and is empty for an empty list`() {
        val two =
            ExportBox(
                "2",
                "9.00",
                "0.00",
                "9.00",
                listOf(
                    WorkPaperVarianceShare("NO_INVOICE_REQUIRED", "3.00"),
                    WorkPaperVarianceShare("TIMING_DIFFERENCE", "6.00"),
                ),
                emptyList(),
                emptyList(),
            )
        val empty = ExportBox("3", "0.00", "0.00", "0.00", emptyList(), emptyList(), emptyList())
        read(renderer.render(fixture().copy(boxes = listOf(two, empty)), ExportFormat.SPREADSHEET).bytes).use { wb ->
            val boxes = rows(wb.getSheet("Boxes"))
            assertEquals("NO_INVOICE_REQUIRED 3.00; TIMING_DIFFERENCE 6.00", boxes[1][4])
            assertEquals("", boxes[2][4])
        }
    }

    @Test
    fun `INV-AC-24329 summary carries the attestation or not attested`() {
        read(renderer.render(fixture(), ExportFormat.SPREADSHEET).bytes).use { wb ->
            assertEquals(
                listOf(
                    listOf("run", "run-1"),
                    listOf("entity", "entity-1"),
                    listOf("period", "2026-Q3"),
                    listOf("prepared at", "2026-11-18T09:00:00Z"),
                    listOf("return version", "2"),
                    listOf("return form", "F5"),
                    listOf("unexplained residual", "0.00"),
                    listOf("attested by", "user-7"),
                    listOf("attested at", "2026-11-18T10:00:00Z"),
                ),
                rows(wb.getSheet("Summary")),
            )
        }
        read(renderer.render(fixture(null), ExportFormat.SPREADSHEET).bytes).use { wb ->
            assertEquals(listOf("attestation", "not attested"), rows(wb.getSheet("Summary")).last())
        }
    }

    @Test
    fun `INV-AC-24329 the PDF format is refused and no bytes are returned`() {
        val e = assertThrows(IllegalArgumentException::class.java) { renderer.render(fixture(), ExportFormat.PDF) }
        assertEquals(true, e.message!!.contains("PDF"))
    }

    @Test
    fun `INV-AC-24329 two renders give equal item rows`() {
        val export = fixture()
        val a = read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { rows(it.getSheet("Items")) }
        val b = read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { rows(it.getSheet("Items")) }
        assertEquals(a, b)
    }

    @Test
    fun `INV-AC-24329 the temporary files of the workbook are deleted after render`(
        @TempDir dir: Path,
    ) {
        TempFile.setTempFileCreationStrategy(DefaultTempFileCreationStrategy(dir.toFile()))
        try {
            renderer.render(fixture(), ExportFormat.SPREADSHEET)
            val leftovers =
                Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
            assertEquals(emptyList<Path>(), leftovers)
            assertEquals(true, dir.listDirectoryEntries().size <= 1)
        } finally {
            TempFile.setTempFileCreationStrategy(DefaultTempFileCreationStrategy())
        }
    }

    private val sheetNames = listOf("Summary", "Boxes", "Items", "RelaxedControls", "UnmappedLines")

    @Test
    fun `INV-AC-2004 each sheet stores the A4 landscape fit-to-width print setup`() {
        read(renderer.render(fixture(), ExportFormat.SPREADSHEET).bytes).use { wb ->
            sheetNames.forEach { name ->
                val sheet = wb.getSheet(name)
                assertEquals(true, sheet.fitToPage, name)
                assertEquals(9.toShort(), sheet.printSetup.paperSize, name)
                assertEquals(true, sheet.printSetup.landscape, name)
                assertEquals(1.toShort(), sheet.printSetup.fitWidth, name)
                assertEquals(0.toShort(), sheet.printSetup.fitHeight, name)
                assertEquals(0.5, sheet.getMargin(PageMargin.LEFT), name)
                assertEquals(0.5, sheet.getMargin(PageMargin.RIGHT), name)
                val repeated = sheet.repeatingRows
                if (name == "Summary") {
                    assertEquals(null, repeated, name)
                } else {
                    assertEquals(0, repeated.firstRow, name)
                    assertEquals(0, repeated.lastRow, name)
                }
                val widths = (0 until sheet.getRow(0).lastCellNum).map { sheet.getColumnWidth(it) / 256.0 }
                widths.forEach { assertTrue(it >= 5.0, "$name $it") }
                assertTrue(widths.sum() <= 140.0, "$name ${widths.sum()}")
                val defaultFont = wb.getFontAt(0)
                assertEquals("Calibri", defaultFont.fontName)
                assertEquals(1, wb.numberOfFonts)
                val styles = sheet.flatMap { row -> row.map { it.cellStyle.index } }.toSet()
                assertEquals(1, styles.size, name)
                sheet.forEach { row -> row.forEach { assertEquals(true, it.cellStyle.wrapText) } }
            }
        }
    }

    /** The line count rule of the task text, written out in the test with the literal unit values. */
    private fun units(cp: Int): Int =
        when {
            cp in 0x0B80..0x0BFF -> 3
            cp in 0x20..0x7E && cp !in 'A'.code..'Z'.code && cp !in listOf('m', 'w', '@', '%', '&').map { it.code } -> 1
            else -> 2
        }

    private fun lineCount(
        text: String,
        width: Double,
    ): Int {
        val capacity = Math.floor((width - 1) * 9 / 10).toInt()
        return text.split("\n").sumOf { part ->
            var lines = 1
            var left = capacity
            val tokens = mutableListOf<List<Int>>()
            val current = mutableListOf<Int>()
            part.codePoints().forEach {
                current += it
                if (it == 0x20) {
                    tokens += current.toList()
                    current.clear()
                }
            }
            if (current.isNotEmpty()) tokens += current.toList()
            tokens.forEach { token ->
                val u = token.sumOf { units(it) }
                if (u <= left) {
                    left -= u
                } else {
                    lines++
                    left = capacity
                    if (u <= capacity) {
                        left -= u
                    } else {
                        token.forEach { cp ->
                            if (units(cp) > left) {
                                lines++
                                left = capacity
                            }
                            left -= units(cp)
                        }
                    }
                }
            }
            lines
        }
    }

    private fun assertHeights(sheet: Sheet) {
        val widths = (0 until sheet.getRow(0).lastCellNum).map { sheet.getColumnWidth(it) / 256.0 }
        sheet.forEach { row ->
            val need = row.maxOf { lineCount(it.stringCellValue, widths[it.columnIndex]) }
            assertTrue(
                row.heightInPoints >= 18f * need,
                "${sheet.sheetName} row ${row.rowNum}: ${row.heightInPoints} < $need lines",
            )
            assertTrue(row.heightInPoints <= 409f, "${sheet.sheetName} row ${row.rowNum}: ${row.heightInPoints}")
        }
    }

    /** The pieces joined in row order, the U+000A restored where a cut fell on one (checked against [original]). */
    private fun restore(
        pieces: List<String>,
        original: String,
    ): String {
        val out = StringBuilder()
        pieces.forEachIndexed { i, piece ->
            if (i > 0 && !original.startsWith(piece, out.length) &&
                original.startsWith("\n$piece", out.length)
            ) {
                out.append('\n')
            }
            out.append(piece)
        }
        return out.toString()
    }

    @Test
    fun `INV-AC-2004 every row is tall enough for its tallest cell and holds all 60 supporting documents`() {
        val docs = (1..60).map { "SUPPORTING-DOCUMENT-REFERENCE-$it" }
        val twelve =
            (1..12).map { n ->
                ExportBox(
                    "B$n",
                    "$n.00",
                    "$n.50",
                    "0.50",
                    listOf(WorkPaperVarianceShare("MATERIAL", "0.50")),
                    listOf("SUPDOC-$n-A", "SUPDOC-$n-B", "SUPDOC-$n-C"),
                    listOf(ExportReconcilingItem("SUPDOC-$n-A", 1, n, "0.50", listOf("EVREF-$n"))),
                )
            }
        val export =
            fixture(ExportAttestation("Zq9".repeat(100), "2026-11-02T00:00:00Z")).copy(
                boxes = twelve + ExportBox("BIG", "1.00", "1.00", "0.00", emptyList(), docs, emptyList()),
            )
        read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { wb ->
            sheetNames.forEach { assertHeights(wb.getSheet(it)) }
            val sheet = wb.getSheet("Boxes")
            val box7 = (1..sheet.lastRowNum).first { sheet.getRow(it).getCell(0).stringCellValue == "BIG" }
            val pieces = (box7..sheet.lastRowNum).map { sheet.getRow(it).getCell(5).stringCellValue }
            assertEquals(docs.joinToString("\n"), restore(pieces, docs.joinToString("\n")))
        }
    }

    @Test
    fun `INV-AC-2004 long descriptions in Chinese, Tamil and Latin W take rows of at least the literal line count`() {
        val texts = listOf("\u4E2D".repeat(400), "\u0BA3".repeat(400), "W".repeat(400))
        val per = listOf(2, 3, 2)
        val export = fixture().copy(relaxedControls = texts.mapIndexed { i, t -> ExportRelaxedControl("RC-$i", t) })
        read(renderer.render(export, ExportFormat.SPREADSHEET).bytes).use { wb ->
            val sheet = wb.getSheet("RelaxedControls")
            val width = sheet.getColumnWidth(1) / 256.0
            val capacity = Math.floor((width - 1) * 9 / 10).toInt()
            texts.forEachIndexed { i, text ->
                val first = (1..sheet.lastRowNum).first { sheet.getRow(it).getCell(0).stringCellValue == "RC-$i" }
                val record = (
                    first until
                        first + 1 +
                        (first + 1..sheet.lastRowNum)
                            .takeWhile {
                                sheet
                                    .getRow(
                                        it,
                                    ).getCell(0)
                                    .stringCellValue
                                    .isEmpty()
                            }.size
                )
                val perLine = capacity / per[i]
                val minLines = (400 + perLine - 1) / perLine
                assertTrue(record.sumOf { sheet.getRow(it).heightInPoints.toDouble() } >= 18.0 * minLines, "record $i")
                record.forEach { assertTrue(sheet.getRow(it).heightInPoints <= 409f) }
                assertEquals(text, restore(record.map { sheet.getRow(it).getCell(1).stringCellValue }, text))
            }
        }
    }
}
