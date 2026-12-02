package com.dynokore.gst.payload.application.preissuance

import com.dynokore.gst.payload.domain.PreIssuanceMode
import java.time.LocalDate

/**
 * The VP-26 pre-issuance mode of an entity on an invoice date (INV-REQ-1287 behaviour 4 and 5). Gives exactly one
 * mode or throws [PreIssuanceModeUnavailable]; never a silent fallback for a safety setting (NIST SP 800-53 SC-24).
 */
fun interface PreIssuanceModeSource {
    fun modeOf(
        entityRef: String,
        invoiceDate: LocalDate,
    ): PreIssuanceMode
}

/** No single known mode can be given for [entityRef]; [reason] says why. */
class PreIssuanceModeUnavailable(
    val entityRef: String,
    val reason: String,
    cause: Throwable? = null,
) : RuntimeException("no pre-issuance mode for entity $entityRef: $reason", cause)
