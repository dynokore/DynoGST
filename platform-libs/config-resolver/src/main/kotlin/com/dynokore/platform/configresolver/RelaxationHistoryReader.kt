package com.dynokore.platform.configresolver

import java.time.LocalDate

/**
 * Read port for every acknowledgement in force on any day of a period (INV-T-31858, INV-AC-31857; INV-REQ-1244
 * behaviour 3). It sits beside [RelaxationReader], which keeps its one-date method. The module that owns
 * `config_relaxation_acknowledgement` owns the read; a service reads it behind its own port.
 */
interface RelaxationHistoryReader {
    /**
     * The acknowledgements behind every value of [key] at [scope] that is in force on at least one day of the period.
     *
     * Both [from] and [to] are included; [to] before [from] is refused with [IllegalArgumentException]. A value is in
     * force on a day exactly as [PolicyReader.resolve] gives it for that day (its exceptions propagate). The result
     * holds each acknowledgement once (by acknowledgement id), ordered by the first day it was met and then by
     * recorded order. [RelaxationHistoryEntry.looserOptionKeys] are the selected options of the value, on the first day
     * the acknowledgement was met, whose catalogue strictness is LOOSER. A catalogue-default value and a value
     * without a relaxation add nothing. A scope without a tenant is refused with [IllegalArgumentException].
     * A store that cannot be read makes the call throw; an error is never turned into an empty list.
     */
    fun acknowledgementsDuring(
        key: VariationPointKey,
        scope: PolicyScope,
        from: LocalDate,
        to: LocalDate,
    ): List<RelaxationHistoryEntry>
}

/** One acknowledgement of the period with the variation point and the looser options it backed. */
data class RelaxationHistoryEntry(
    val key: VariationPointKey,
    val looserOptionKeys: List<String>,
    val acknowledgement: RelaxationAcknowledgement,
)
