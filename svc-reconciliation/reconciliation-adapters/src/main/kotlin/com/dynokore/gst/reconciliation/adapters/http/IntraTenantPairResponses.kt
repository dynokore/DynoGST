package com.dynokore.gst.reconciliation.adapters.http

import com.dynokore.gst.reconciliation.application.run.IntraTenantPairsView
import com.dynokore.gst.reconciliation.application.run.UnpairedSide
import com.dynokore.gst.reconciliation.contract.model.IntraTenantPair
import com.dynokore.gst.reconciliation.contract.model.IntraTenantPairPage
import com.dynokore.gst.reconciliation.contract.model.IntraTenantUnpaired
import com.dynokore.gst.reconciliation.contract.model.PairLine
import com.dynokore.gst.reconciliation.contract.model.PairSide
import java.util.UUID
import com.dynokore.gst.reconciliation.application.run.PairSide as StoredSide

/**
 * The one translation of the pairing use-case view to the generated [IntraTenantPairPage] (INV-REQ-740). The machine
 * read (`listIntraTenantPairs`) and the person read (`viewIntraTenantPairs`) both answer through it, so the two bodies
 * can never differ.
 */
object IntraTenantPairResponses {
    fun page(view: IntraTenantPairsView): IntraTenantPairPage =
        IntraTenantPairPage(
            items =
                view.items.map {
                    IntraTenantPair(UUID.fromString(it.docUuid), side(it.supply), side(it.purchase))
                },
            unpaired =
                view.unpaired.map {
                    IntraTenantUnpaired(
                        UUID.fromString(it.docUuid),
                        when (it.side) {
                            UnpairedSide.SUPPLY -> IntraTenantUnpaired.Side.SUPPLY
                            UnpairedSide.PURCHASE -> IntraTenantUnpaired.Side.PURCHASE
                        },
                        side(it.entry),
                    )
                },
            nextCursor = view.nextCursor,
        )

    private fun side(side: StoredSide) =
        PairSide(
            side.entityRef,
            side.documentVersion,
            side.lines.map { PairLine(it.lineNumber, it.taxCode, it.netAmount, it.taxAmount) },
        )
}
