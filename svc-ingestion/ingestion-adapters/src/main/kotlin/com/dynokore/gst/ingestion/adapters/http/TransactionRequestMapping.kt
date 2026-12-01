package com.dynokore.gst.ingestion.adapters.http

import com.dynokore.gst.ingestion.contract.model.TransactionRequest
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * Maps the generated public [TransactionRequest] of `submitTransaction` to the JSON body of the canonical
 * `recordDocument` call (INV-AC-27060, INV-Q-11474 A): `counterparty` becomes `parties`, `notes` becomes
 * `invoiceNote`, the tenant is added, `backfill` is consumed by the intake and never forwarded, and every other
 * member is forwarded as given. Nothing is validated, defaulted, truncated or converted; a member that is absent in
 * the request is absent in the body.
 */
object TransactionRequestMapping {
    private const val COUNTERPARTY = "counterparty"
    private const val PARTIES = "parties"
    private const val NOTES = "notes"
    private const val INVOICE_NOTE = "invoiceNote"
    private const val BACKFILL = "backfill"
    private const val TENANT_ID = "tenantId"

    private val MAPPER: JsonMapper = JsonMapper.builder().build()

    fun toRecordBody(
        request: TransactionRequest,
        tenantId: UUID,
    ): String {
        val tree = MAPPER.valueToTree<ObjectNode>(request)
        tree.remove(BACKFILL)
        tree.remove(COUNTERPARTY)?.let { tree.set(PARTIES, it) }
        tree.remove(NOTES)?.let { tree.set(INVOICE_NOTE, it) }
        tree.put(TENANT_ID, tenantId.toString())
        return MAPPER.writeValueAsString(tree)
    }
}
