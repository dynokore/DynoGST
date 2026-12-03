package com.dynokore.gst.reconciliation.adapters.http

import com.dynokore.gst.reconciliation.application.run.ListIntraTenantPairs
import com.dynokore.gst.reconciliation.contract.api.IntraTenantViewApi
import com.dynokore.gst.reconciliation.contract.model.ErrorEnvelope
import com.dynokore.gst.reconciliation.contract.model.IntraTenantPairPage
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * `viewIntraTenantPairs` (INV-T-29936, INV-REQ-740, INV-AC-29929): the person read of the pairing view. In this
 * order: (1) no end-user principal in [EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE] is 401, also when a machine
 * principal is present, with no decision; (2) an entity outside the person's current entity set is 404 with no
 * decision; (3) one decision of [RECONCILIATION_VIEW_PERMISSION] for a HUMAN principal on the path entity, a refusal
 * is 403; (4) only after an allow, in one tenant transaction, the use case with a visibility that is true only when
 * the other entity of a pair passes step 2 and the same decision allows it. `periodRef` is no input of a decision and
 * the machine key is never asked here.
 */
@RestController
open class IntraTenantViewController(
    private val listIntraTenantPairs: ListIntraTenantPairs,
    private val transactions: TransactionRunner,
    private val tenants: TenantContext,
    private val readAuthority: ReconciliationReadAuthority,
    private val requests: ObjectProvider<HttpServletRequest>,
) : IntraTenantViewApi {
    override fun viewIntraTenantPairs(
        entityRef: String,
        periodRef: String,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<IntraTenantPairPage> {
        val caller =
            requests.getObject().getAttribute(EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE) as? EndUserPrincipal
        val principal = caller?.let { Principal(it.actor, PrincipalKind.HUMAN) }
        return when {
            caller == null || principal == null -> {
                exportRefusal(ExportRefusal.UNAUTHENTICATED)
            }

            !inSet(caller, entityRef) -> {
                exportRefusal(ExportRefusal.NOT_FOUND)
            }

            !readAuthority.decide(principal, RECONCILIATION_VIEW_PERMISSION, entityRef) -> {
                exportRefusal(ExportRefusal.ACCESS_DENIED)
            }

            else -> {
                page(caller, principal, entityRef, periodRef, limit, cursor)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun page(
        caller: EndUserPrincipal,
        principal: Principal,
        entityRef: String,
        periodRef: String,
        limit: Int,
        cursor: String?,
    ): ResponseEntity<IntraTenantPairPage> {
        val tenant = tenants.current().toString()
        return try {
            val view =
                transactions.inTransaction {
                    listIntraTenantPairs.execute(tenant, entityRef, periodRef, limit, cursor) { other ->
                        inSet(caller, other) && readAuthority.decide(principal, RECONCILIATION_VIEW_PERMISSION, other)
                    }
                }
            ResponseEntity.ok(IntraTenantPairResponses.page(view))
        } catch (e: IllegalArgumentException) {
            invalid(e.message ?: "invalid request")
        }
    }

    private fun inSet(
        caller: EndUserPrincipal,
        entityRef: String,
    ): Boolean = !caller.entitySetCurrent || caller.covers(EntityRef(entityRef))

    /** A refused limit or cursor: the API-20 envelope CONTRACT_VIOLATION with no pair field. */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> invalid(detail: String): ResponseEntity<T> {
        val closed = ClosedErrorCode.CONTRACT_VIOLATION
        val body =
            ErrorEnvelope(
                type = URI.create(Problems.typeOf(closed.code)),
                title = closed.title,
                status = closed.httpStatus,
                code = closed.code,
                correlationId = CorrelationContext.currentCorrelationId()?.value ?: "http:${UUID.randomUUID()}",
                detail = detail,
                severity = ErrorEnvelope.Severity.BLOCK,
                disposition = closed.disposition,
                remediationOwner = closed.remediationOwner,
            )
        return ResponseEntity
            .status(closed.httpStatus)
            .header(HttpHeaders.CONTENT_TYPE, Problems.CONTENT_TYPE)
            .body(body) as ResponseEntity<T>
    }
}
