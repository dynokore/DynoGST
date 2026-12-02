package com.dynokore.gst.payload.application.apcheck

import java.time.LocalDate

/** What the VP-50 setting says for one entity and connection on one date (INV-REQ-1311). */
sealed interface ApCheckSelection {
    /** Exactly one catalogue option is selected; [optionKey] is that option's key. */
    data class Set(
        val optionKey: String,
    ) : ApCheckSelection

    /** The read gave two or more keys or a key that is not a catalogue option: no option is taken from it. */
    data object Unusable : ApCheckSelection
}

/** The VP-50 selection of one connection of an entity at a date; the date is the draft's, never the clock. */
fun interface ApCheckSelectionSource {
    /** Throws when the setting cannot be read; the caller decides what a failed read means. */
    fun selectionOf(
        entityRef: String,
        connectionRef: String,
        on: LocalDate,
    ): ApCheckSelection
}
