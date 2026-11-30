package com.dynokore.gst.access.adapters.persistence

import com.dynokore.gst.access.adapters.persistence.jooq.tables.references.ROLE_GRANT
import com.dynokore.gst.access.domain.grant.Grant
import com.dynokore.gst.access.domain.grant.GrantStatus
import org.jooq.DSLContext

/**
 * The grants the operator step of the migration Job made (INV-REQ-862 behaviour 6 (c), INV-T-29919): the rows of
 * `role_grant` whose `created_by` is [CREATED_BY]. A grant from any other source has another value, so the step never
 * sees it and never revokes it. Every call runs in the caller's transaction, in the bound tenant.
 */
class JooqInstallationOperatorGrants(
    private val dsl: DSLContext,
    private val grants: JooqGrantRepository,
) {
    /** The grants of the step that are not revoked, in identity order. */
    fun live(): List<Grant> =
        dsl
            .selectFrom(ROLE_GRANT)
            .where(ROLE_GRANT.CREATED_BY.eq(CREATED_BY), ROLE_GRANT.STATUS.ne(GrantStatus.REVOKED.name))
            .orderBy(ROLE_GRANT.IDENTITY_REF)
            .fetch()
            .map { row ->
                // fail closed: a live grant of the step that cannot be read must not be left out of the comparison
                checkNotNull(grants.toGrant(row)) { "a live grant of the operator step has an unknown role" }
            }

    companion object {
        /**
         * The `created_by` of every grant of the step. The existing grant store writes the bound actor into the column,
         * so the step binds the platform tenant with this value as its actor.
         */
        const val CREATED_BY = "installation-operators"
    }
}
