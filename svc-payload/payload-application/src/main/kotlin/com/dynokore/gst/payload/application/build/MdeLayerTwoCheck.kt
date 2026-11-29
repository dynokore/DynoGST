package com.dynokore.gst.payload.application.build

import com.dynokore.gst.payload.domain.MdeResult

/**
 * Layer two, the IRAS MDE completeness check (INV-REQ-463), on the built [bytes] against the [packContents] of an MDE
 * pack. Each term is read under the specification [release] selected for the submission; [submissionType] is the
 * decision spelling (TYPE_1A to TYPE_3). Input that cannot be judged raises an error and gives no result.
 */
fun interface MdeLayerTwoCheck {
    fun check(
        bytes: ByteArray,
        packContents: String,
        release: String,
        submissionType: String,
    ): MdeResult
}
