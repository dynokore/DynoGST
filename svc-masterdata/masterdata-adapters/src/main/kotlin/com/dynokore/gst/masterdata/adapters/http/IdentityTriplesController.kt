package com.dynokore.gst.masterdata.adapters.http

import com.dynokore.gst.masterdata.application.identity.ConcurrentProposalConflict
import com.dynokore.gst.masterdata.application.identity.ConfirmCommand
import com.dynokore.gst.masterdata.application.identity.ConfirmIdentityTripleChange
import com.dynokore.gst.masterdata.application.identity.ConfirmOutcome
import com.dynokore.gst.masterdata.application.identity.DiffSide
import com.dynokore.gst.masterdata.application.identity.IdentityTripleBundleDiff
import com.dynokore.gst.masterdata.application.identity.IdentityTripleBundleDiffResult
import com.dynokore.gst.masterdata.application.identity.ProposeCommand
import com.dynokore.gst.masterdata.application.identity.ProposeIdentityTripleChange
import com.dynokore.gst.masterdata.application.identity.ReadActiveIdentityTriples
import com.dynokore.gst.masterdata.application.permission.TenantPermission
import com.dynokore.gst.masterdata.contract.api.IdentityTriplesApi
import com.dynokore.gst.masterdata.contract.model.ConfigureIdentityTripleRequest
import com.dynokore.gst.masterdata.contract.model.IdentityTriple
import com.dynokore.gst.masterdata.contract.model.IdentityTripleBundleEntry
import com.dynokore.gst.masterdata.contract.model.IdentityTripleBundlePart
import com.dynokore.gst.masterdata.contract.model.IdentityTripleChange
import com.dynokore.gst.masterdata.contract.model.IdentityTripleDiff
import com.dynokore.gst.masterdata.contract.model.PendingIdentityTripleChange
import com.dynokore.gst.masterdata.domain.identity.Constitution
import com.dynokore.gst.masterdata.domain.identity.EntityRef
import com.dynokore.gst.masterdata.domain.identity.PendingChange
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.gst.masterdata.domain.identity.TripleVersion
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.tenancykernel.TenantContext
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import com.dynokore.gst.masterdata.application.identity.IdentityTripleChange as DomainChange

/**
 * TPL-08. `configureIdentityTriple` proposes and `confirmIdentityTripleChange` confirms (rulings INV-Q-7884 A and
 * INV-Q-7888 A). The confirmer is the authenticated subject of the confirming call, never a body field.
 *
 */
@RestController
// open: the generated API interface is @Validated, so Spring proxies the controller (no kotlin-spring plugin in the
// template)
open class IdentityTriplesController(
    private val proposeChange: ProposeIdentityTripleChange,
    private val confirmChange: ConfirmIdentityTripleChange,
    private val tenants: TenantContext,
    private val permission: TenantPermission,
    private val readActive: ReadActiveIdentityTriples,
) : IdentityTriplesApi {
    override fun exportIdentityTriples(bundleId: String): ResponseEntity<IdentityTripleBundlePart> {
        requireEntityConfigManage(tenants, permission)
        return ResponseEntity.ok(IdentityTripleBundlePart(bundleId, activeTriples(readActive).map { entryOf(it) }))
    }

    override fun diffIdentityTripleBundle(
        identityTripleBundlePart: IdentityTripleBundlePart,
    ): ResponseEntity<IdentityTripleDiff> {
        requireEntityConfigManage(tenants, permission)
        val active = activeTriples(readActive)
        val part = identityTripleBundlePart.triples.map { versionOf(it) }
        return when (val result = IdentityTripleBundleDiff.diff(part, active)) {
            is IdentityTripleBundleDiffResult.Diff -> {
                ResponseEntity.ok(IdentityTripleDiff(result.changes.map { changeOf(it) }))
            }

            // The read yields one active triple per (entity, constitution), so only the part can be ambiguous.
            is IdentityTripleBundleDiffResult.AmbiguousTriples -> {
                check(result.side == DiffSide.PART) { "the active triples are ambiguous" }
                invalid("the part holds two triples of one entity and constitution")
            }
        }
    }

    @Suppress("DEPRECATION") // the property is deprecated and refused: reading it is how the refusal is made
    override fun configureIdentityTriple(
        entityRef: String,
        idempotencyKey: UUID,
        configureIdentityTripleRequest: ConfigureIdentityTripleRequest,
    ): ResponseEntity<IdentityTriple> {
        // Over HTTP a body that carries the key secondConfirmation, with any value, never gets here:
        // SecondConfirmationKeyAdvice refuses it (INV-Q-8123 A). This covers a call that bypasses the request body.
        if (configureIdentityTripleRequest.secondConfirmation != null) {
            invalid("secondConfirmation is not accepted: the confirmation is a separate call")
        }
        propose(entityRef, configureIdentityTripleRequest)
    }

    /**
     * The proposal: 202 with the pending change for the request's constitution; nothing is put in force. The generated
     * interface types every response as the 200 schema, so the 202 body leaves as [ProposalAccepted], which
     * [ApiRefusalAdvice] answers as a `ResponseEntity<PendingIdentityTripleChange>` (INV-Q-8125 A).
     */
    private fun propose(
        entityRef: String,
        request: ConfigureIdentityTripleRequest,
    ): Nothing {
        val proposer = PersonRef(checkNotNull(tenants.currentActor()) { "no actor is bound" })
        val command =
            ProposeCommand(
                entity = runCatching { EntityRef(entityRef) }.getOrElse { invalid("entityRef is invalid") },
                constitution =
                    runCatching {
                        Constitution(
                            request.constitution,
                        )
                    }.getOrElse { invalid("constitution is invalid") },
                triple =
                    runCatching {
                        com.dynokore.gst.masterdata.domain.identity
                            .IdentityTriple(request.senderId, request.supplierId, request.supplierGstn)
                    }.getOrElse { invalid("the identity triple is invalid") },
                effectiveFrom = request.effectiveFrom,
                proposer = proposer,
            )
        throw ProposalAccepted(pendingOf(proposed(command)))
    }

    /** The use case catches nothing, so a lost race has rolled its transaction back before the 409 (INV-AC-30694). */
    private fun proposed(command: ProposeCommand): PendingChange =
        try {
            proposeChange.handle(command)
        } catch (_: ConcurrentProposalConflict) {
            throw ApiRefusal(ClosedErrorCode.STALE_AGGREGATE, CONCURRENT_PROPOSAL_DETAIL)
        }

    override fun confirmIdentityTripleChange(
        entityRef: String,
        changeRef: String,
        idempotencyKey: UUID,
    ): ResponseEntity<IdentityTriple> {
        val entity = runCatching { EntityRef(entityRef) }.getOrElse { throw ApiRefusal(ClosedErrorCode.NOT_FOUND) }
        val confirmer = PersonRef(checkNotNull(tenants.currentActor()) { "no actor is bound" })
        return when (val outcome = confirmChange.handle(ConfirmCommand(entity, changeRef, confirmer))) {
            is ConfirmOutcome.Confirmed -> ResponseEntity.ok(tripleOf(outcome.version))
            else -> throw refusalOf(outcome)
        }
    }

    private fun refusalOf(outcome: ConfirmOutcome): ApiRefusal =
        when (outcome) {
            ConfirmOutcome.UnknownChange -> {
                ApiRefusal(ClosedErrorCode.NOT_FOUND)
            }

            is ConfirmOutcome.Refused -> {
                ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
            }

            ConfirmOutcome.NotPending -> {
                ApiRefusal(ClosedErrorCode.STALE_AGGREGATE, "the change is no longer PENDING_CONFIRMATION")
            }

            is ConfirmOutcome.Confirmed -> {
                error("a confirmed change is not a refusal")
            }
        }

    private fun pendingOf(change: PendingChange) =
        PendingIdentityTripleChange(
            changeRef = change.changeRef,
            entityRef = change.version.entity.value,
            senderId = change.version.triple.senderId,
            supplierId = change.version.triple.supplierId,
            supplierGstn = change.version.triple.supplierGstn,
            effectiveFrom = change.version.effectiveFrom,
            state = PendingIdentityTripleChange.State.PENDING_CONFIRMATION,
            proposedBy = change.proposedBy.value,
        )

    private fun tripleOf(version: TripleVersion) =
        IdentityTriple(
            senderId = version.triple.senderId,
            supplierId = version.triple.supplierId,
            supplierGstn = version.triple.supplierGstn,
            entityRef = version.entity.value,
            effectiveFrom = version.effectiveFrom,
            constitution = version.constitution.code,
        )

    private fun invalid(message: String): Nothing = throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, message)

    companion object {
        /** `x-operation.permission` of `exportIdentityTriples` and `diffIdentityTripleBundle`. */
        const val ENTITY_CONFIG_MANAGE = "entity-config.manage"

        /** `maxItems` of `IdentityTripleBundlePart.triples` in the published contract. */
        const val MAX_TRIPLES = 1000

        const val CONCURRENT_PROPOSAL_DETAIL = "another proposal of this change was stored at the same time"
    }
}

private fun versionOf(entry: IdentityTripleBundleEntry) =
    runCatching {
        TripleVersion(
            EntityRef(entry.entityRef),
            Constitution(entry.constitution),
            com.dynokore.gst.masterdata.domain.identity
                .IdentityTriple(entry.senderId, entry.supplierId, entry.supplierGstn),
            entry.effectiveFrom,
        )
    }.getOrElse { throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION, "a triple of the part is invalid") }

private fun entryOf(version: TripleVersion) =
    IdentityTripleBundleEntry(
        entityRef = version.entity.value,
        constitution = version.constitution.code,
        senderId = version.triple.senderId,
        supplierId = version.triple.supplierId,
        supplierGstn = version.triple.supplierGstn,
        effectiveFrom = version.effectiveFrom,
    )

private fun changeOf(change: DomainChange) =
    IdentityTripleChange(
        path = change.path,
        change = IdentityTripleChange.Change.valueOf(change.kind.name),
        current = change.currentValue,
        proposed = change.proposedValue,
    )

/** The first statement of both operations: decided per request, fail closed (INV-Q-10027). */
private fun requireEntityConfigManage(
    tenants: TenantContext,
    permission: TenantPermission,
) {
    val actor = tenants.currentActor()
    if (actor == null || !permission.holds(actor, IdentityTriplesController.ENTITY_CONFIG_MANAGE)) {
        throw ApiRefusal(ClosedErrorCode.ACCESS_DENIED)
    }
}

/** More than the contract bound of active triples is refused whole, never cut (ruling 3, OWASP ASVS V7). */
private fun activeTriples(readActive: ReadActiveIdentityTriples): List<TripleVersion> {
    val active = readActive.handle()
    if (active.size > IdentityTriplesController.MAX_TRIPLES) throw ApiRefusal(ClosedErrorCode.INTERNAL_ERROR)
    return active
}
