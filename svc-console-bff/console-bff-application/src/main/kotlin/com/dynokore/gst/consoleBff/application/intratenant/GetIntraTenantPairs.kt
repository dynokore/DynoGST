package com.dynokore.gst.consoleBff.application.intratenant

import com.dynokore.gst.consoleBff.application.override.OwnerRefusal
import java.math.BigDecimal

/** One stored line of one side of the view; the amounts keep the scale received from the owner. */
data class PairLine(
    val lineNumber: Int,
    val taxCode: String,
    val netAmount: BigDecimal,
    val taxAmount: BigDecimal,
)

/** The latest effective version of one record of one entity. */
data class PairSide(
    val entityRef: String,
    val documentVersion: Int,
    val lines: List<PairLine>,
)

/** A supply and its matching purchase. */
data class IntraTenantPair(
    val docUuid: String,
    val supply: PairSide,
    val purchase: PairSide,
)

enum class IntraTenantSide {
    SUPPLY,
    PURCHASE,
}

/** A record with no matching record on the other side. */
data class IntraTenantUnpaired(
    val docUuid: String,
    val side: IntraTenantSide,
    val entry: PairSide,
)

/**
 * One page of the view, as the published schema IntraTenantPairPage has it: only [items] is required, so an absent
 * [unpaired] or [nextCursor] stays null. [nextCursor] is the owner's opaque cursor (API-18).
 */
data class IntraTenantPairPage(
    val items: List<IntraTenantPair>,
    val unpaired: List<IntraTenantUnpaired>?,
    val nextCursor: String?,
)

/** The answer of the owner read. A refusal carries the owner's error envelope unchanged (RFC 9457). */
sealed interface IntraTenantPairsOutcome {
    data class Page(
        val page: IntraTenantPairPage,
    ) : IntraTenantPairsOutcome

    data class Forbidden(
        val refusal: OwnerRefusal,
    ) : IntraTenantPairsOutcome

    data class NotFound(
        val refusal: OwnerRefusal,
    ) : IntraTenantPairsOutcome

    data class Invalid(
        val refusal: OwnerRefusal,
    ) : IntraTenantPairsOutcome

    /** No answer, or one that cannot be read. */
    data class Unavailable(
        val reason: String,
    ) : IntraTenantPairsOutcome
}

/** viewIntraTenantPairs of reconciliation-svc. No exception crosses this port. */
interface IntraTenantPairsRead {
    fun page(
        entityRef: String,
        periodRef: String,
        limit: Int,
        cursor: String?,
    ): IntraTenantPairsOutcome
}

/**
 * INV-REQ-740: the pairing view for people in the console. The owner is asked once and its outcome is returned
 * unchanged. No permission is decided here (the read filter decides the route and the owning service decides both
 * entities), nothing is joined and nothing is stored.
 */
class GetIntraTenantPairs(
    private val pairs: IntraTenantPairsRead,
) {
    fun get(
        entityRef: String,
        periodRef: String,
        limit: Int,
        cursor: String?,
    ): IntraTenantPairsOutcome = pairs.page(entityRef, periodRef, limit, cursor)
}
