package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.catalogue.Disposition
import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.consoleBff.application.override.ConsequenceText
import com.dynokore.gst.consoleBff.application.override.ConsequenceTexts

/**
 * The consequence texts of the generated catalogue (one source of error codes and texts): the entry whose code equals
 * the argument exactly, and only when it is OVERRIDABLE and holds both texts. Anything else, including a look-alike
 * code, is null.
 */
class CatalogueConsequenceTexts : ConsequenceTexts {
    override fun of(code: String): ConsequenceText? {
        val entry = ErrorCode.entries.firstOrNull { it.code == code } ?: return null
        val willTransmit = entry.willTransmit
        val residualRisk = entry.residualRisk
        return if (entry.disposition == Disposition.OVERRIDABLE && willTransmit != null && residualRisk != null) {
            ConsequenceText(willTransmit, residualRisk)
        } else {
            null
        }
    }
}
