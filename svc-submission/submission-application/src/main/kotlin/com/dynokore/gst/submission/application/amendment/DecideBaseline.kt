package com.dynokore.gst.submission.application.amendment

import com.dynokore.gst.submission.application.arrival.CodeRaising
import com.dynokore.gst.submission.application.arrival.RegisteredDocuments
import com.dynokore.gst.submission.domain.amendment.BaselineCase
import com.dynokore.gst.submission.domain.amendment.BaselineCaseRule
import com.dynokore.platform.tenancykernel.TenantId
import java.time.Clock
import java.util.UUID

/**
 * Decides the baseline case of a new version and records the amendment hold of the unsafe case (INV-AC-30714). It
 * changes no version state and opens no transaction: a throw must roll back the caller's transaction.
 */
@Suppress("LongParameterList")
class DecideBaseline(
    private val history: DespatchHistory,
    private val holds: AmendmentHolds,
    private val register: RegisteredDocuments,
    private val codes: CodeRaising,
    private val clock: Clock,
    private val holdIds: () -> UUID,
) {
    /** @throws IllegalStateException when the case is unsafe and the document has no register entry. */
    fun decide(
        tenant: TenantId,
        docUuid: String,
        version: Int,
    ): BaselineCase {
        val case = BaselineCaseRule.decide(history.versionsBelow(tenant, docUuid, version))
        if (case == BaselineCase.Unsafe) hold(tenant, docUuid, version)
        return case
    }

    private fun hold(
        tenant: TenantId,
        docUuid: String,
        version: Int,
    ) {
        val entry =
            checkNotNull(register.find(tenant, docUuid)) {
                "no register entry for $docUuid: version $version cannot be held without its code"
            }
        holds.insert(tenant, docUuid, version, holdIds(), entry.entityRef, SUB_015, clock.instant())
        codes.raise(tenant, docUuid, version, entry.entityRef, entry.periodRef, listOf(SUB_015))
    }

    private companion object {
        const val SUB_015 = "SUB-015"
    }
}
