package com.dynokore.gst.masterdata.adapters.persistence

import com.dynokore.gst.masterdata.adapters.persistence.jooq.tables.records.IdentityTripleChangeRecord
import com.dynokore.gst.masterdata.adapters.persistence.jooq.tables.references.IDENTITY_TRIPLE_CHANGE
import com.dynokore.gst.masterdata.application.identity.ConcurrentProposalConflict
import com.dynokore.gst.masterdata.application.identity.PendingChangeRepository
import com.dynokore.gst.masterdata.application.identity.ProposalOutcome
import com.dynokore.gst.masterdata.domain.identity.ChangeState
import com.dynokore.gst.masterdata.domain.identity.Constitution
import com.dynokore.gst.masterdata.domain.identity.EntityRef
import com.dynokore.gst.masterdata.domain.identity.IdentityTriple
import com.dynokore.gst.masterdata.domain.identity.PendingChange
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.gst.masterdata.domain.identity.TripleVersion
import com.dynokore.platform.outboxandqueue.UuidV7
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import java.sql.SQLException
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** TPL-11. The DSLContext is service-runtime's: the tenancy-jooq listeners scope each statement to the bound tenant. */
class JooqPendingChangeRepository(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val ids: UuidV7 = UuidV7(),
) : PendingChangeRepository {
    override fun propose(
        version: TripleVersion,
        proposedBy: PersonRef,
    ): ProposalOutcome {
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        // One UPDATE ... RETURNING: the reference is of the row this statement changed, with no earlier read.
        val superseded =
            dsl
                .update(IDENTITY_TRIPLE_CHANGE)
                .set(IDENTITY_TRIPLE_CHANGE.STATE, ChangeState.SUPERSEDED.name)
                .set(IDENTITY_TRIPLE_CHANGE.UPDATED_AT, now)
                .set(IDENTITY_TRIPLE_CHANGE.VERSION, IDENTITY_TRIPLE_CHANGE.VERSION.plus(1L))
                .where(
                    IDENTITY_TRIPLE_CHANGE.ENTITY_REF.eq(version.entity.value),
                    IDENTITY_TRIPLE_CHANGE.CONSTITUTION.eq(version.constitution.code),
                    IDENTITY_TRIPLE_CHANGE.EFFECTIVE_FROM.eq(version.effectiveFrom),
                    IDENTITY_TRIPLE_CHANGE.STATE.eq(ChangeState.PENDING_CONFIRMATION.name),
                ).returningResult(IDENTITY_TRIPLE_CHANGE.CHANGE_REF)
                .fetch()
        check(superseded.size <= 1) { "a proposal supersedes at most one pending change, not ${superseded.size}" }
        val id = ids.next(clock.instant())
        val change = PendingChange("ITC-$id", version, proposedBy, ChangeState.PENDING_CONFIRMATION)
        translatingConflict { insert(id, change, now) }
        return ProposalOutcome(
            change,
            superseded.singleOrNull()?.let { it.value1().column("change_ref") },
        )
    }

    private fun insert(
        id: UUID,
        change: PendingChange,
        now: OffsetDateTime,
    ) {
        dsl
            .insertInto(IDENTITY_TRIPLE_CHANGE)
            .set(IDENTITY_TRIPLE_CHANGE.ID, id)
            .set(IDENTITY_TRIPLE_CHANGE.CHANGE_REF, change.changeRef)
            .set(IDENTITY_TRIPLE_CHANGE.ENTITY_REF, change.version.entity.value)
            .set(IDENTITY_TRIPLE_CHANGE.CONSTITUTION, change.version.constitution.code)
            .set(IDENTITY_TRIPLE_CHANGE.SENDER_ID, change.version.triple.senderId)
            .set(IDENTITY_TRIPLE_CHANGE.SUPPLIER_ID, change.version.triple.supplierId)
            .set(IDENTITY_TRIPLE_CHANGE.SUPPLIER_GSTN, change.version.triple.supplierGstn)
            .set(IDENTITY_TRIPLE_CHANGE.EFFECTIVE_FROM, change.version.effectiveFrom)
            .set(IDENTITY_TRIPLE_CHANGE.STATE, change.state.name)
            .set(IDENTITY_TRIPLE_CHANGE.PROPOSED_BY, change.proposedBy.value)
            .set(IDENTITY_TRIPLE_CHANGE.CREATED_AT, now)
            .set(IDENTITY_TRIPLE_CHANGE.UPDATED_AT, now)
            .set(IDENTITY_TRIPLE_CHANGE.VERSION, 0L)
            .execute()
    }

    /** Only the violation of the one-pending-change index is a lost race; every other failure is rethrown unchanged. */
    private fun translatingConflict(insert: () -> Unit) {
        try {
            insert()
        } catch (failure: DataAccessException) {
            throw if (lostToConcurrentProposal(failure)) ConcurrentProposalConflict(failure) else failure
        }
    }

    private fun lostToConcurrentProposal(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }
            .take(MAX_CAUSES)
            .any {
                it is SQLException && it.sqlState == UNIQUE_VIOLATION &&
                    it.message.orEmpty().contains(ONE_PENDING_INDEX)
            }

    override fun find(
        entity: EntityRef,
        changeRef: String,
    ): PendingChange? =
        dsl
            .selectFrom(IDENTITY_TRIPLE_CHANGE)
            .where(
                IDENTITY_TRIPLE_CHANGE.ENTITY_REF.eq(entity.value),
                IDENTITY_TRIPLE_CHANGE.CHANGE_REF.eq(changeRef),
            ).fetchOne()
            ?.let(::changeOf)

    override fun markConfirmed(
        change: PendingChange,
        confirmedBy: PersonRef,
    ): Boolean =
        dsl
            .update(IDENTITY_TRIPLE_CHANGE)
            .set(IDENTITY_TRIPLE_CHANGE.STATE, ChangeState.CONFIRMED.name)
            .set(IDENTITY_TRIPLE_CHANGE.CONFIRMED_BY, confirmedBy.value)
            .set(IDENTITY_TRIPLE_CHANGE.UPDATED_AT, clock.instant().atOffset(ZoneOffset.UTC))
            .set(IDENTITY_TRIPLE_CHANGE.VERSION, IDENTITY_TRIPLE_CHANGE.VERSION.plus(1L))
            .where(
                IDENTITY_TRIPLE_CHANGE.ENTITY_REF.eq(change.version.entity.value),
                IDENTITY_TRIPLE_CHANGE.CHANGE_REF.eq(change.changeRef),
                IDENTITY_TRIPLE_CHANGE.STATE.eq(ChangeState.PENDING_CONFIRMATION.name),
            ).execute() == 1

    private fun changeOf(row: IdentityTripleChangeRecord): PendingChange =
        PendingChange(
            row.changeRef.column("change_ref"),
            TripleVersion(
                EntityRef(row.entityRef.column("entity_ref")),
                Constitution(row.constitution.column("constitution")),
                IdentityTriple(
                    row.senderId.column("sender_id"),
                    row.supplierId.column("supplier_id"),
                    row.supplierGstn.column("supplier_gstn"),
                ),
                row.effectiveFrom.column("effective_from"),
            ),
            PersonRef(row.proposedBy.column("proposed_by")),
            ChangeState.valueOf(row.state.column("state")),
        )

    private companion object {
        const val UNIQUE_VIOLATION = "23505"

        /** The index of V202611300900, quoted as PostgreSQL quotes it, so a longer name does not match. */
        const val ONE_PENDING_INDEX = "\"identity_triple_change_one_pending\""
        const val MAX_CAUSES = 16
    }
}
