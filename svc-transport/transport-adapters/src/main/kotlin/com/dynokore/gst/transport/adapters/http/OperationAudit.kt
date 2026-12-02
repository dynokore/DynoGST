package com.dynokore.gst.transport.adapters.http

import com.dynokore.gst.transport.application.AdapterCredentialState
import com.dynokore.gst.transport.application.ConnectionState
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.tenancykernel.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.Locale
import java.util.UUID

/**
 * The audit entry of a console operation (INV-REQ-2588: actor, scope, reason and prior state, committed with the change
 * it records). The actor is the acting user ID, never a role (INV-Q-10647); the reason is the `Idempotency-Key` of the
 * call in lower-case canonical form.
 */
internal object OperationAudit {
    const val ROTATE_CREDENTIAL = "rotateCredential"
    const val TEST_CONNECTION = "testConnection"

    private val mapper = JsonMapper.builder().build()

    /** The entry of one `rotateCredential` call; [prior] is the JSON of [priorState], or null for a repeat. */
    fun rotateCredential(
        actor: String,
        adapterRef: String,
        key: UUID,
        prior: String?,
    ): AuditEntry =
        AuditEntry(
            actor = actor,
            action = ROTATE_CREDENTIAL,
            scope = "connection:$adapterRef",
            reason = key.toString().lowercase(Locale.ROOT),
            priorStateJson = prior,
        )

    /** The entry of one `testConnection` call; [prior] is the JSON of [priorStatus], or null where unchanged. */
    fun testConnection(
        actor: String,
        adapterRef: String,
        key: UUID,
        prior: String?,
    ): AuditEntry =
        AuditEntry(
            actor = actor,
            action = TEST_CONNECTION,
            scope = "connection:$adapterRef",
            reason = key.toString().lowercase(Locale.ROOT),
            priorStateJson = prior,
        )

    /** `{"previous": "UP"|"DEGRADED"|"DOWN"}`: the stored `connection_state` (NOT NULL, default UP), never null. */
    fun priorStatus(before: ConnectionState): String {
        val root = mapper.createObjectNode()
        root.put("previous", before.name)
        return mapper.writeValueAsString(root)
    }

    /** The event context: the caller's tenant with [EntityRef.TENANT_WIDE], keyed by the connection. */
    fun context(
        action: String,
        tenant: TenantId,
        adapterRef: String,
        key: UUID,
    ): EventContext {
        val correlation = "$action:${key.toString().lowercase(Locale.ROOT)}"
        return EventContext(
            tenant,
            EntityRef.TENANT_WIDE,
            null,
            null,
            adapterRef,
            null,
            CorrelationId(correlation),
            CausationId(correlation),
        )
    }

    /**
     * `{"previous": {currentRef, previousRef, overlapEnd}}`: the stored references and overlap end (JSON null where
     * there is none), built with the JSON library. Only references, never a secret value.
     */
    fun priorState(state: AdapterCredentialState): String {
        val root = mapper.createObjectNode()
        val previous = root.putObject("previous")
        previous.put("currentRef", state.current.value)
        previous.put("previousRef", state.previous?.value)
        previous.put("overlapEnd", state.overlapEnd?.toString())
        return mapper.writeValueAsString(root)
    }
}
