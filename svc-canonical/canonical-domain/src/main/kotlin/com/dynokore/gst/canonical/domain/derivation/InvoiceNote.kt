package com.dynokore.gst.canonical.domain.derivation

/** The invoice note of a document version, or the over-length answer (INV-REQ-695, behaviour 4). */
sealed interface InvoiceNoteAnswer {
    /** The request carries no remark and no note. */
    data object Absent : InvoiceNoteAnswer

    /** The note, never trimmed or cut. */
    data class Note(
        val text: String,
    ) : InvoiceNoteAnswer

    /** The combined note exceeds [InvoiceNote.MAX_CODE_POINTS] code points. */
    data object OverLength : InvoiceNoteAnswer
}

/** The answer of the hold-reason rule for ING-029. */
sealed interface HoldReasonsAnswer {
    /** Neither list holds ING-029: the stored reasons stay as they are. */
    data object NoChange : HoldReasonsAnswer

    /** The new stored reasons; an empty list means release. */
    data class Replace(
        val reasons: List<String>,
    ) : HoldReasonsAnswer {
        val release: Boolean get() = reasons.isEmpty()
    }
}

/** Pure rules for the invoice note and the ING-029 hold reasons: no state, no clock. */
object InvoiceNote {
    const val OVER_LENGTH_HOLD_CODE = "ING-029"
    const val MAX_CODE_POINTS = 1024
    private const val SEPARATOR = "\n"

    /**
     * The distinct non-null, non-blank [lineRemarks] in the order of the first line carrying each, then
     * [requestNote] when it is not blank and equals none of them, joined by one line feed. Nothing is trimmed.
     * Without any remark the request note is returned unchanged (null is [InvoiceNoteAnswer.Absent]).
     */
    fun build(
        lineRemarks: List<String?>,
        requestNote: String?,
    ): InvoiceNoteAnswer {
        val remarks = lineRemarks.filter { !it.isNullOrBlank() }.filterNotNull().distinct()
        val parts =
            if (remarks.isEmpty()) {
                listOfNotNull(requestNote)
            } else {
                remarks + listOfNotNull(requestNote?.takeIf { it.isNotBlank() && it !in remarks })
            }
        if (parts.isEmpty()) return InvoiceNoteAnswer.Absent
        val text = parts.joinToString(SEPARATOR)
        return if (text.codePointCount(0, text.length) > MAX_CODE_POINTS) {
            InvoiceNoteAnswer.OverLength
        } else {
            InvoiceNoteAnswer.Note(text)
        }
    }

    /**
     * When neither list holds ING-029: no change. Otherwise the [stored] list without ING-029 followed by
     * [new], each code once.
     */
    fun holdReasons(
        stored: List<String>,
        new: List<String>,
    ): HoldReasonsAnswer {
        if (OVER_LENGTH_HOLD_CODE !in stored && OVER_LENGTH_HOLD_CODE !in new) return HoldReasonsAnswer.NoChange
        return HoldReasonsAnswer.Replace((stored.filter { it != OVER_LENGTH_HOLD_CODE } + new).distinct())
    }
}
