package com.dynokore.gst.transport.adapters.http

import com.dynokore.gst.transport.adapters.persistence.JooqCredentialRotationLog
import com.dynokore.gst.transport.application.AccessPointConnectionStore
import com.dynokore.gst.transport.application.AdapterCredentialStates
import com.dynokore.gst.transport.application.ClearAcknowledgementRoute
import com.dynokore.gst.transport.application.ConnectionNotFound
import com.dynokore.gst.transport.application.CredentialRef
import com.dynokore.gst.transport.application.ElectAcknowledgementRoute
import com.dynokore.gst.transport.application.FailoverAdapter
import com.dynokore.gst.transport.application.RotateCredential
import com.dynokore.gst.transport.application.RotateResult
import com.dynokore.gst.transport.application.SetConnectionEntities
import com.dynokore.gst.transport.application.TestConnection
import com.dynokore.gst.transport.contract.api.AdministrationApi
import com.dynokore.gst.transport.contract.model.AcknowledgementRouteResponse
import com.dynokore.gst.transport.contract.model.ApConnection
import com.dynokore.gst.transport.contract.model.ConnectionTestResult
import com.dynokore.gst.transport.contract.model.CredentialRotationResult
import com.dynokore.gst.transport.contract.model.ElectAcknowledgementRouteRequest
import com.dynokore.gst.transport.contract.model.FailoverAdapterRequest
import com.dynokore.gst.transport.contract.model.FailoverResult
import com.dynokore.gst.transport.contract.model.RotateCredentialRequest
import com.dynokore.gst.transport.contract.model.SetConnectionEntitiesRequest
import com.dynokore.gst.transport.contract.model.SetConnectionEntitiesResponse
import com.dynokore.gst.transport.contract.model.SetThroughputCeilingRequest
import com.dynokore.gst.transport.domain.AdapterId
import com.dynokore.gst.transport.domain.EntityRef
import com.dynokore.gst.transport.domain.TenantRef
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import com.dynokore.gst.transport.application.ConnectionTestResult as TestOutcome

/**
 * The `administration` operations of the transport contract (TPL-08). `electAcknowledgementRoute` and
 * `clearAcknowledgementRoute` (INV-REQ-1310; rulings INV-Q-9678 A, INV-Q-9680 A), `failoverAdapter` (INV-REQ-796),
 * `setConnectionEntities` and `testConnection` (INV-REQ-835, INV-REQ-836; INV-T-18675) are implemented here;
 * `rotateCredential` (INV-REQ-837; INV-T-18676) asks `ap-credential.manage`.
 *
 * Both are end-user commands at tenant scope; [RouteCaller] decides the permission. The connection is named by
 * `connectionRef` = the `adapter_id` of the bound tenant's connection; a ref naming no record of that tenant is
 * 404 SRT-005 with nothing recorded or published. The refusals are mapped by [AdministrationAdvice].
 */
@RestController
@Suppress("LongParameterList", "TooManyFunctions") // one collaborator and handler per operation of the interface
open class AdministrationController(
    private val elect: ElectAcknowledgementRoute,
    private val clear: ClearAcknowledgementRoute,
    private val connections: AccessPointConnectionStore,
    private val caller: RouteCaller,
    private val scope: TenantScope,
    private val failover: FailoverAdapter,
    private val setEntities: SetConnectionEntities,
    private val testConnection: TestConnection,
    private val commands: IdempotentCommands,
    private val clock: Clock,
    private val rotate: RotateCredential,
    private val rotations: JooqCredentialRotationLog,
    private val window: RotationWindow,
    private val ceiling: ThroughputCeilingCommand,
    private val credentialStates: AdapterCredentialStates,
    private val tx: TransactionRunner,
    private val audit: ObjectProvider<AuditWriter>,
) : AdministrationApi {
    /**
     * `setThroughputCeiling` (INV-REQ-1317, owner ruling 2026-11-18 A): asks `vp-56.set` (the set permission of VP-56),
     * decided per request, never a role name. The command is [ThroughputCeilingCommand]; under the `Idempotency-Key`
     * the change and the key record commit together, and the actor bound for the change is the acting user ID.
     */
    override fun setThroughputCeiling(
        connectionRef: String,
        idempotencyKey: UUID,
        setThroughputCeilingRequest: SetThroughputCeilingRequest,
    ): ResponseEntity<ApConnection> {
        val user = caller.require(RouteCaller.THROUGHPUT_CEILING_SET_PERMISSION)
        val tenant = TenantRef(user.tenant.value.toString())
        val value = setThroughputCeilingRequest.throughputCeiling
        return scope.bind(user.tenant, user.actor) {
            commands.once(
                user.actor,
                idempotencyKey,
                "PUT setThroughputCeiling $connectionRef ${value.toPlainString()}",
                ApConnection::class.java,
            ) { ceiling.set(tenant, connectionRef, value) }
        }
    }

    /**
     * `rotateCredential`: asks `ap-credential.manage`. The new reference is named in the request and is only a vault
     * reference, never a secret. Under the `Idempotency-Key` the rotation and the key record commit together, so a
     * repeat returns the original body; a repeat of the reference under another key returns the original outcome and
     * starts no second window. A refusal (no window configured, unknown reference, rotation in progress) changes
     * nothing.
     */
    override fun rotateCredential(
        adapterRef: String,
        idempotencyKey: UUID,
        rotateCredentialRequest: RotateCredentialRequest,
    ): ResponseEntity<CredentialRotationResult> {
        val user = caller.require(RouteCaller.AP_CREDENTIAL_MANAGE_PERMISSION)
        val credential = reference(rotateCredentialRequest.credentialId)
        val tenant = TenantRef(user.tenant.value.toString())
        // The command, its key record and the audit entry commit in one transaction; a failed write rolls all back.
        return scope.bind(user.tenant, user.actor) {
            tx.inTransaction {
                var prior: String? = null
                val response =
                    commands.once(
                        user.actor,
                        idempotencyKey,
                        "POST rotateCredential $adapterRef ${credential.value}",
                        CredentialRotationResult::class.java,
                    ) {
                        connections.load(tenant, adapterRef) ?: throw ConnectionNotFound(adapterRef)
                        val before = credentialStates.load(AdapterId(adapterRef))
                        rotation(adapterRef, credential, user.actor) { repeat ->
                            prior = if (repeat) null else before?.let { OperationAudit.priorState(it) }
                        }
                    }
                val writer = audit.getIfAvailable() ?: error("no AuditWriter: the rotation is not committed")
                writer.record(
                    OperationAudit.rotateCredential(user.actor, adapterRef, idempotencyKey, prior),
                    OperationAudit.context(OperationAudit.ROTATE_CREDENTIAL, user.tenant, adapterRef, idempotencyKey),
                )
                response
            }
        }
    }

    private fun reference(credentialId: String): CredentialRef {
        if (credentialId.isBlank()) throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        return CredentialRef(credentialId)
    }

    private fun rotation(
        adapterRef: String,
        credential: CredentialRef,
        actor: String,
        rotated: (repeat: Boolean) -> Unit,
    ): CredentialRotationResult {
        val adapter = AdapterId(adapterRef)
        val result = rotate.rotate(adapter, credential, window.value, actor)
        if (result is RotateResult.Refused) throw CredentialRotationRefused(result.reason)
        rotated((result as RotateResult.Rotated).repeat)
        val outcome = result.outcome
        val at = rotations.rotatedAt(adapter, credential) ?: clock.instant()
        return CredentialRotationResult(
            adapterRef = adapterRef,
            credentialId = credential.value,
            overlapActive = clock.instant().isBefore(outcome.overlapEnd),
            rotatedAt = OffsetDateTime.ofInstant(at, ZoneOffset.UTC),
        )
    }

    /**
     * `failoverAdapter`: asks `adapter.failover`; the entity is `entityRef` of the request and the target
     * `targetAdapterRef`, never inferred. A target that is not a registered adapter is 404 SRT-005 with nothing
     * changed; a repeat for an entity already on the target is a no-op that answers 200 again.
     */
    override fun failoverAdapter(
        adapterRef: String,
        idempotencyKey: UUID,
        failoverAdapterRequest: FailoverAdapterRequest,
    ): ResponseEntity<FailoverResult> {
        val user = caller.require(RouteCaller.ADAPTER_FAILOVER_PERMISSION)
        if (failoverAdapterRequest.entityRef.isBlank()) throw ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION)
        scope.bind(user.tenant, user.actor) {
            failover.failover(
                EntityRef(failoverAdapterRequest.entityRef),
                AdapterId(failoverAdapterRequest.targetAdapterRef),
            )
        }
        return ResponseEntity.ok(
            FailoverResult(
                adapterRef,
                failoverAdapterRequest.targetAdapterRef,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
            ),
        )
    }

    /**
     * `setConnectionEntities`: asks `adapter.configure`. Under the `Idempotency-Key` (API-15) the replacement and the
     * key record commit together, so a repeat answers the original outcome and publishes once. SUB-018, SUB-019 and
     * a repeated ref are refused by the use case before anything is stored or published.
     */
    override fun setConnectionEntities(
        connectionRef: String,
        idempotencyKey: UUID,
        setConnectionEntitiesRequest: SetConnectionEntitiesRequest,
    ): ResponseEntity<SetConnectionEntitiesResponse> {
        val user = caller.require(RouteCaller.ADAPTER_CONFIGURE_PERMISSION)
        val tenant = TenantRef(user.tenant.value.toString())
        val refs = setConnectionEntitiesRequest.entityRefs.toList()
        return scope.bind(user.tenant, user.actor) {
            commands.once(
                user.actor,
                idempotencyKey,
                "PUT setConnectionEntities $connectionRef ${refs.sorted()}",
                SetConnectionEntitiesResponse::class.java,
            ) {
                setEntities.set(tenant, connectionRef, refs)
                val state = connections.load(tenant, connectionRef) ?: throw ConnectionNotFound(connectionRef)
                SetConnectionEntitiesResponse(state.entityRefs.map { it.value }.toSet(), state.version.toInt())
            }
        }
    }

    /**
     * `testConnection`: asks `adapter.configure`. A ref naming no record of the tenant is 404 SRT-005 before the AP is
     * called. Then: the probe, outside any transaction; in one transaction under the acting user the store step and
     * exactly one audit entry (INV-REQ-2588; a failed write rolls the status back); and only after that commit the
     * announce step. `resultClass` is the class of the probe, `detail` a code only and `state` the breaker state
     * after the outcome; the response is built from the same observation.
     */
    override fun testConnection(
        adapterRef: String,
        idempotencyKey: UUID,
    ): ResponseEntity<ConnectionTestResult> {
        val user = caller.require(RouteCaller.ADAPTER_CONFIGURE_PERMISSION)
        val tenant = TenantRef(user.tenant.value.toString())
        val result =
            scope.bind(user.tenant, user.actor) {
                connections.load(tenant, adapterRef) ?: throw ConnectionNotFound(adapterRef)
                val step = testConnection.probe(tenant, adapterRef)
                val stored =
                    tx.inTransaction {
                        val stored = testConnection.store(tenant, step)
                        val writer = audit.getIfAvailable() ?: error("no AuditWriter: the status is not committed")
                        writer.record(
                            OperationAudit.testConnection(
                                user.actor,
                                adapterRef,
                                idempotencyKey,
                                if (stored.changed) {
                                    OperationAudit.priorStatus(
                                        checkNotNull(stored.before) { "no stored connection_state" },
                                    )
                                } else {
                                    null
                                },
                            ),
                            OperationAudit.context(
                                OperationAudit.TEST_CONNECTION,
                                user.tenant,
                                adapterRef,
                                idempotencyKey,
                            ),
                        )
                        stored
                    }
                testConnection.announce(tenant, step, stored)
                TestOutcome(adapterRef, step.classification, step.detail, step.state, step.checkedAt)
            }
        return ResponseEntity.ok(result.toResponse())
    }

    private fun TestOutcome.toResponse() =
        ConnectionTestResult(
            adapterRef = connectionRef,
            state = ConnectionTestResult.State.valueOf(state.name),
            resultClass = ConnectionTestResult.ResultClass.valueOf(classification.name),
            detail = detail,
            checkedAt = OffsetDateTime.ofInstant(checkedAt, ZoneOffset.UTC),
        )

    override fun electAcknowledgementRoute(
        connectionRef: String,
        idempotencyKey: UUID,
        electAcknowledgementRouteRequest: ElectAcknowledgementRouteRequest,
    ): ResponseEntity<AcknowledgementRouteResponse> =
        command(connectionRef) { tenant ->
            elect.elect(tenant, connectionRef, electAcknowledgementRouteRequest.acknowledgementRoute.value)
        }

    override fun clearAcknowledgementRoute(
        connectionRef: String,
        idempotencyKey: UUID,
    ): ResponseEntity<AcknowledgementRouteResponse> =
        command(connectionRef) { tenant -> clear.clear(tenant, connectionRef) }

    private fun command(
        connectionRef: String,
        change: (TenantRef) -> Unit,
    ): ResponseEntity<AcknowledgementRouteResponse> {
        val user = caller.require()
        val tenant = TenantRef(user.tenant.value.toString())
        val state =
            scope.bind(user.tenant, user.actor) {
                change(tenant)
                connections.load(tenant, connectionRef) ?: throw ConnectionNotFound(connectionRef)
            }
        return ResponseEntity.ok(
            AcknowledgementRouteResponse(
                entityRefs = state.entityRefs.map { it.value }.toSet(),
                version = state.version.toInt(),
                acknowledgementRoute =
                    state.route?.let {
                        AcknowledgementRouteResponse.AcknowledgementRoute.valueOf(
                            it.name,
                        )
                    },
            ),
        )
    }
}

/** The overlap window of a credential rotation (INV-REQ-837): configuration with no default, null while unset. */
class RotationWindow(
    val value: Duration?,
)
