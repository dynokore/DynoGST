package com.dynokore.gst.submission.application.drain

import com.dynokore.gst.submission.domain.drain.Tier

/** The residual items of an entity and period and their grouping by tier (INV-REQ-554). */
class ResidualTiers(
    private val residuals: ResidualSource,
    private val selection: DrainSelection,
) {
    /** Null when the candidates, a code or the data for a tier cannot be trusted: no code is invented or defaulted. */
    @Suppress("ReturnCount")
    fun items(request: DrainRequest): List<ResidualItem>? {
        val read = residuals.candidates(request.tenant, request.entityRef, request.periodRef) ?: return null
        val items = ArrayList<ResidualItem>()
        for (candidate in read) {
            val code = candidate.reasonCode
            if (code == null && candidate.kind == ResidualKind.PROVISIONAL) continue
            if (code == null || !CODE.matches(code)) return null
            val tier =
                selection.tierOfDrained(request, candidate.docUuid, candidate.version, candidate.recordedAt)
                    ?: return null
            items += ResidualItem(candidate.docUuid, candidate.version, tier, code)
        }
        return items
    }

    /** The count of [items] per tier in tier order, for the tiers that block at least one. */
    fun remaining(items: List<ResidualItem>): List<TierBlocked> =
        Tier.entries
            .map { tier -> TierBlocked(tier, items.count { it.tier == tier }) }
            .filter { it.blockedCount > 0 }

    private companion object {
        val CODE = Regex("^[A-Z]{3}-[0-9]{3}$")
    }
}
