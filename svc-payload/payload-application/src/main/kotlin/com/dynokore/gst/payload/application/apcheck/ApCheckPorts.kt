package com.dynokore.gst.payload.application.apcheck

import com.dynokore.gst.payload.domain.ApCheckRecord

/** The one permission of the record: setting VP-50 (INV-REQ-1311), decided per request (INV-Q-10027). */
const val VP_50_SET = "vp-50.set"

/** Decides one scoped permission per request (`AuthorityReplica.decide` in the composition root). */
fun interface ApCheckAuthority {
    fun holds(
        userId: String,
        permission: String,
        entityRef: String,
    ): Boolean
}

/** The store of the AP-check records of the caller's tenant; a row of another tenant is never seen (forced RLS). */
interface ApCheckRecordStore {
    /** Stores the record; true only when this call inserted it, false when the key is already taken. */
    fun insertIfAbsent(
        entityRef: String,
        record: ApCheckRecord,
    ): Boolean

    fun find(
        entityRef: String,
        connectionRef: String,
    ): ApCheckRecord?

    /** Whether any connection of the entity has a record. */
    fun existsForEntity(entityRef: String): Boolean
}

/** The audit trail of a record; the entry names the acting user ID, never a role (INV-Q-10647). */
fun interface ApCheckAudit {
    fun recorded(
        entityRef: String,
        record: ApCheckRecord,
    )
}

/** The one transaction boundary of a recording (INV-ADR-283 transactional outbox). */
interface ApCheckUnitOfWork {
    fun <T> run(block: () -> T): T
}
