package com.dynokore.gst.submission.adapters.catalogue

import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.submission.application.compliance.ErrorCodeOwners

/**
 * [ErrorCodeOwners] over the generated `ErrorCode` of gst-catalogue: read, never copied (INV-REQ-940). A code with no
 * catalogue entry has the fixed owner text [UNASSIGNED], so nothing is dropped.
 */
class GstErrorCodeOwners : ErrorCodeOwners {
    override fun ownerOf(code: String): String = ErrorCode.fromCode(code)?.owner ?: UNASSIGNED

    companion object {
        const val UNASSIGNED = "Unassigned"
    }
}
