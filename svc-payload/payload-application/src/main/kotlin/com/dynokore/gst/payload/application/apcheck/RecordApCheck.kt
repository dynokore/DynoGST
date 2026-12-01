package com.dynokore.gst.payload.application.apcheck

import com.dynokore.gst.payload.domain.ApCheckRecord
import java.time.Clock

/** The answer of [RecordApCheck]. */
sealed interface ApCheckResult {
    /** The stored record: the first one when the connection was already recorded. */
    data class Stored(
        val record: ApCheckRecord,
    ) : ApCheckResult

    /** The user does not hold `vp-50.set` on the entity; nothing was written. */
    data object Forbidden : ApCheckResult
}

/**
 * Records the AP's documented check of one connection (INV-REQ-1311 behavior 4). The permission is decided first on
 * the entity; the time is the server's. The insert and its one audit entry share one transaction, and the audit entry
 * is written only by the call that inserted: a repeat returns the first record and writes nothing.
 */
class RecordApCheck(
    private val authority: ApCheckAuthority,
    private val store: ApCheckRecordStore,
    private val audit: ApCheckAudit,
    private val transaction: ApCheckUnitOfWork,
    private val clock: Clock,
) {
    fun execute(
        userId: String,
        entityRef: String,
        connectionRef: String,
    ): ApCheckResult {
        if (!authority.holds(userId, VP_50_SET, entityRef)) return ApCheckResult.Forbidden
        val candidate = ApCheckRecord(connectionRef, userId, clock.instant())
        return transaction.run {
            if (store.insertIfAbsent(entityRef, candidate)) audit.recorded(entityRef, candidate)
            ApCheckResult.Stored(checkNotNull(store.find(entityRef, connectionRef)) { "the record is not readable" })
        }
    }
}
