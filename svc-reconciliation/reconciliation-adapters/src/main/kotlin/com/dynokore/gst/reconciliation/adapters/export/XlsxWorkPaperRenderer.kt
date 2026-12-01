package com.dynokore.gst.reconciliation.adapters.export

import com.dynokore.gst.reconciliation.application.workpaper.export.ExportContentTypes
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportFormat
import com.dynokore.gst.reconciliation.application.workpaper.export.ExportRows
import com.dynokore.gst.reconciliation.application.workpaper.export.RenderedExport
import com.dynokore.gst.reconciliation.application.workpaper.export.WorkPaperExport
import com.dynokore.gst.reconciliation.application.workpaper.export.WorkPaperRenderer
import org.apache.poi.ss.usermodel.CellStyle
import org.apache.poi.ss.usermodel.PageMargin
import org.apache.poi.ss.usermodel.PrintSetup
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.streaming.SXSSFWorkbook
import java.io.ByteArrayOutputStream

/**
 * Spreadsheet writer of the work-paper export (INV-REQ-982). Streaming workbook (bounded memory); every cell is a
 * text cell, so amounts keep their exact decimal text and no value is ever evaluated as a formula. Items are read
 * only through [ExportRows.of].
 */
class XlsxWorkPaperRenderer : WorkPaperRenderer {
    override fun render(
        export: WorkPaperExport,
        format: ExportFormat,
    ): RenderedExport {
        require(format == ExportFormat.SPREADSHEET) { "XlsxWorkPaperRenderer renders only SPREADSHEET, not $format" }
        val workbook = SXSSFWorkbook(ROW_WINDOW)
        try {
            val wrap = workbook.createCellStyle().also { it.wrapText = true } // the one style of every cell
            writeSummary(sheet(workbook, "Summary", SUMMARY_WIDTHS, wrap, false), export)
            writeBoxes(sheet(workbook, "Boxes", BOXES_WIDTHS, wrap, true), export)
            writeItems(sheet(workbook, "Items", ITEMS_WIDTHS, wrap, true), export)
            writeRelaxed(sheet(workbook, "RelaxedControls", RELAXED_WIDTHS, wrap, true), export)
            writeUnmapped(sheet(workbook, "UnmappedLines", UNMAPPED_WIDTHS, wrap, true), export)
            val out = ByteArrayOutputStream()
            workbook.write(out)
            return RenderedExport(ExportContentTypes.SPREADSHEET, out.toByteArray())
        } finally {
            @Suppress("DEPRECATION") // dispose() deletes the temp files; close() below is the non-deprecated twin
            workbook.dispose()
            workbook.close()
        }
    }

    /** One sheet with the print setup (ECMA-376 18.3.1.63 and 18.3.1.50) and the explicit column widths. */
    private fun sheet(
        workbook: SXSSFWorkbook,
        name: String,
        widths: List<Int>,
        style: CellStyle,
        repeatHeader: Boolean,
    ): SheetWriter {
        val sheet = workbook.createSheet(name)
        sheet.fitToPage = true
        sheet.printSetup.paperSize = PrintSetup.A4_PAPERSIZE
        sheet.printSetup.landscape = true
        sheet.printSetup.fitWidth = 1
        sheet.printSetup.fitHeight = 0
        sheet.setMargin(PageMargin.LEFT, MARGIN_INCH)
        sheet.setMargin(PageMargin.RIGHT, MARGIN_INCH)
        if (repeatHeader) sheet.setRepeatingRows(CellRangeAddress(0, 0, -1, -1))
        widths.forEachIndexed { c, w -> sheet.setColumnWidth(c, w * WIDTH_UNIT) }
        return SheetWriter(sheet, widths, style)
    }

    private fun writeSummary(
        sheet: SheetWriter,
        export: WorkPaperExport,
    ) {
        fun line(vararg cells: String) = row(sheet, *cells)
        line("run", export.runId)
        line("entity", export.entityRef)
        line("period", export.periodRef)
        line("prepared at", export.preparedAt)
        line("return version", export.returnVersion?.toString().orEmpty())
        line("return form", export.returnForm.orEmpty())
        line("unexplained residual", export.unexplainedResidual)
        val attestation = export.attestation
        if (attestation == null) {
            line("attestation", "not attested")
        } else {
            line("attested by", attestation.attestedBy)
            line("attested at", attestation.attestedAt)
        }
    }

    private fun writeBoxes(
        sheet: SheetWriter,
        export: WorkPaperExport,
    ) {
        row(sheet, "box", "submitted", "filed", "variance", "variance class", "supporting documents")
        export.boxes.forEach { b ->
            row(
                sheet,
                b.box,
                b.submittedAmount,
                b.filedAmount,
                b.variance,
                b.varianceClasses.joinToString("; ") { "${it.varianceClass} ${it.amount}" },
                b.supportingDocuments.joinToString("\n"),
            )
        }
    }

    private fun writeItems(
        sheet: SheetWriter,
        export: WorkPaperExport,
    ) {
        row(sheet, "box", "document", "version", "line", "amount", "evidence")
        ExportRows.of(export).forEach { r ->
            row(
                sheet,
                r.box,
                r.docUuid,
                r.version.toString(),
                r.lineNumber.toString(),
                r.amount,
                r.evidenceRefs.joinToString("\n"),
            )
        }
    }

    private fun writeRelaxed(
        sheet: SheetWriter,
        export: WorkPaperExport,
    ) {
        row(sheet, "code", "description")
        export.relaxedControls.forEach { c -> row(sheet, c.code, c.description) }
    }

    private fun writeUnmapped(
        sheet: SheetWriter,
        export: WorkPaperExport,
    ) {
        row(sheet, "document", "version", "line", "tax code")
        export.unmappedLines.forEach { u ->
            row(sheet, u.docUuid, u.version.toString(), u.lineNumber.toString(), u.taxCode)
        }
    }

    private fun row(
        sheet: SheetWriter,
        vararg cells: String,
    ) = sheet.record(cells.toList())

    /**
     * The one cell writer: the string setter only. A record is written as one row, or as several when a cell needs
     * more than [MAX_ROW_LINES] lines; the cuts fall between lines only, so the pieces joined equal the text.
     */
    private class SheetWriter(
        private val sheet: Sheet,
        private val widths: List<Int>,
        private val style: CellStyle,
    ) {
        private var next = 0

        /** The text of a piece; a U+000A at the cut is dropped (the rows joined restore it), so no row ends empty. */
        private fun pieceText(
            lines: List<String>,
            last: Boolean,
        ): String = lines.joinToString("").let { if (!last) it.removeSuffix("\n") else it }

        fun record(cells: List<String>) {
            val chunks =
                cells.mapIndexed {
                    c,
                    v,
                    ->
                    WrapEstimate.lines(v, WrapEstimate.capacity(widths[c])).chunked(MAX_ROW_LINES)
                }
            repeat(maxOf(1, chunks.maxOf { it.size })) { k ->
                val row = sheet.createRow(next++)
                var lines = 1
                cells.indices.forEach { c ->
                    val piece = chunks[c].getOrNull(k)
                    lines = maxOf(lines, piece?.size ?: 1)
                    val cell = row.createCell(c)
                    cell.setCellValue(piece?.let { pieceText(it, k == chunks[c].size - 1) }.orEmpty())
                    cell.cellStyle = style
                }
                row.heightInPoints = (lines * LINE_POINTS).toFloat()
            }
        }
    }

    private companion object {
        const val ROW_WINDOW = 50
        const val MARGIN_INCH = 0.5
        const val WIDTH_UNIT = 256
        const val MAX_ROW_LINES = 22
        const val LINE_POINTS = 18
        val SUMMARY_WIDTHS = listOf(25, 100)
        val BOXES_WIDTHS = listOf(8, 14, 14, 14, 30, 55)
        val ITEMS_WIDTHS = listOf(8, 40, 9, 8, 14, 55)
        val RELAXED_WIDTHS = listOf(20, 100)
        val UNMAPPED_WIDTHS = listOf(50, 10, 10, 20)
    }
}

/**
 * An upper estimate of how a spreadsheet program wraps a cell (so a row may be taller than needed, but its text is not
 * cut). Units of a code point (East Asian width classes, Unicode UAX #11): 3 for Tamil, 1 for ASCII printable other
 * than A-Z, m, w, @, % and &, 2 for the rest. The capacity of a column of width W is (W - 1) x 9 / 10 rounded down.
 */
internal object WrapEstimate {
    private const val TAMIL_FIRST = 0x0B80
    private const val TAMIL_LAST = 0x0BFF
    private const val SPACE = 0x20
    private const val TILDE = 0x7E
    private const val TAMIL_UNITS = 3
    private const val CAPACITY_NUM = 9
    private const val CAPACITY_DEN = 10
    private const val WIDE_UNITS = 2
    private val WIDE_ASCII = setOf('m'.code, 'w'.code, '@'.code, '%'.code, '&'.code)

    fun units(cp: Int): Int =
        when {
            cp in TAMIL_FIRST..TAMIL_LAST -> TAMIL_UNITS
            cp in SPACE..TILDE && cp !in 'A'.code..'Z'.code && cp !in WIDE_ASCII -> 1
            else -> WIDE_UNITS
        }

    fun capacity(width: Int): Int = (width - 1) * CAPACITY_NUM / CAPACITY_DEN

    /**
     * The lines of [text]; their concatenation equals [text] (the U+000A that ends a part stays at the end of the last
     * line of that part). A part is cut into tokens that end with a space; a token goes on the current line when it
     * fits, else it starts a new line, and a token wider than [capacity] is cut between code points.
     */
    fun lines(
        text: String,
        capacity: Int,
    ): List<String> {
        val parts = text.split('\n')
        return parts.flatMapIndexed { i, part ->
            val lines = partLines(part, capacity).toMutableList()
            if (i < parts.size - 1) lines[lines.size - 1] = lines.last() + "\n"
            lines
        }
    }

    private fun partLines(
        part: String,
        capacity: Int,
    ): List<String> {
        val lines = mutableListOf(StringBuilder())
        var used = 0
        tokens(part).forEach { token ->
            val u = token.codePoints().map { units(it) }.sum()
            if (u > capacity - used) {
                lines += StringBuilder()
                used = 0
            }
            if (u <= capacity) {
                lines.last().append(token)
                used += u
            } else {
                token.codePoints().forEach { cp ->
                    val cu = units(cp)
                    if (used + cu > capacity && used > 0) {
                        lines += StringBuilder()
                        used = 0
                    }
                    lines.last().appendCodePoint(cp)
                    used += cu
                }
            }
        }
        return lines.map { it.toString() }
    }

    private fun tokens(part: String): List<String> {
        val out = mutableListOf<String>()
        val token = StringBuilder()
        part.codePoints().forEach { cp ->
            token.appendCodePoint(cp)
            if (cp == SPACE) {
                out += token.toString()
                token.setLength(0)
            }
        }
        if (token.isNotEmpty()) out += token.toString()
        return out
    }
}
