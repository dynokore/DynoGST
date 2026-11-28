package com.dynokore.gst.consoleBff.application.override

sealed interface PeriodPreviewOutcome {
    data class Previewed(
        val exceptionId: String,
        val entityRef: String,
        val periodRef: String,
        val code: String,
        val permissionKey: String,
        val decision: String,
        val approvalKind: String,
        val willTransmit: String,
        val residualRisk: String,
    ) : PeriodPreviewOutcome

    data object NotFound : PeriodPreviewOutcome

    data object Forbidden : PeriodPreviewOutcome

    data object NotPreviewable : PeriodPreviewOutcome
}

/** Read-only preview of a period-scoped override: no store write port and no owner port, so no downstream call. */
class PreviewPeriodOverride(
    private val targets: OverrideTargets,
    private val authority: OverrideAuthority,
    private val texts: ConsequenceTexts,
) {
    fun preview(
        tenantId: String,
        userId: String,
        exceptionId: String,
    ): PeriodPreviewOutcome {
        val row = targets.find(exceptionId) ?: return PeriodPreviewOutcome.NotFound
        return if (!authority.holds(tenantId, userId, row.entityRef)) {
            PeriodPreviewOutcome.Forbidden
        } else {
            described(row)
        }
    }

    private fun described(row: OverridableRow): PeriodPreviewOutcome =
        when {
            row.state != OPEN -> PeriodPreviewOutcome.NotFound

            // A document-scoped (PAYLOAD) or unrouted code is not offered by this operation.
            RouteTable.routeOf(row.code) != Route.SUBMISSION -> PeriodPreviewOutcome.NotPreviewable

            row.periodRef.isEmpty() -> PeriodPreviewOutcome.NotFound

            else -> texts.of(row.code)?.let { previewed(row, it) } ?: PeriodPreviewOutcome.NotPreviewable
        }

    private fun previewed(
        row: OverridableRow,
        text: ConsequenceText,
    ) = PeriodPreviewOutcome.Previewed(
        exceptionId = row.exceptionId,
        entityRef = row.entityRef,
        periodRef = row.periodRef,
        code = row.code,
        permissionKey = VALIDATION_OVERRIDE,
        // A denied caller never reaches here.
        decision = ALLOW,
        // INV-REQ-943: only the default approval rule is offered until its options are covered.
        approvalKind = ONE_APPROVER,
        willTransmit = text.willTransmit,
        residualRisk = text.residualRisk,
    )

    private companion object {
        const val OPEN = "OPEN"
        const val ALLOW = "ALLOW"
        const val ONE_APPROVER = "ONE_APPROVER"
    }
}
