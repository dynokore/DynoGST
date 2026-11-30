package com.dynokore.gst.submission.application.amendment

import com.dynokore.gst.submission.domain.amendment.EarlierVersion
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Instant
import java.util.UUID

/** Reads the despatch history of a Doc UUID. Runs in the caller's open tenant transaction. */
interface DespatchHistory {
    /** The versions of [docUuid] below [version]. */
    fun versionsBelow(
        tenant: TenantId,
        docUuid: String,
        version: Int,
    ): List<EarlierVersion>
}

/** Stores amendment holds. Runs in the caller's open tenant transaction. */
interface AmendmentHolds {
    @Suppress("LongParameterList")
    fun insert(
        tenant: TenantId,
        docUuid: String,
        version: Int,
        holdId: UUID,
        entityRef: String,
        code: String,
        raisedAt: Instant,
    )
}
