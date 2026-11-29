package com.dynokore.gst.access.application.idp

import com.dynokore.gst.access.application.grant.GrantAudit
import com.dynokore.gst.access.application.grant.GrantAuditEntry
import com.dynokore.gst.access.application.grant.RoleGrantMapper
import com.dynokore.gst.access.domain.grant.Scope

/**
 * The audit entry of one `mapIdpGroup` call (INV-REQ-2588, INV-AC-2589): the acting user, the tenant and group as
 * scope, the triggering reference as reason and the mappings the group had before the call as prior state. The group is
 * the last part of the scope and of the reason, so no character of a group name changes how the earlier parts read. It
 * is written beside the per-grant entries of [GroupGrantReconciler], in the same command transaction.
 */
internal class IdpMappingAudit(
    private val audit: GrantAudit,
) {
    /** [wanted] carries the resolved role and scope of the command; [prior] was read before the change. */
    fun record(
        command: MapIdpGroupCommand,
        wanted: IdpGroupMapping,
        prior: List<IdpGroupMapping>,
    ) {
        val tenant = "tenant:${command.tenant.value}"
        val group = "idpGroup:${command.idpGroup}"
        audit.record(
            GrantAuditEntry(
                actor = command.actor,
                action = "mapIdpGroup",
                scope = "$tenant $group",
                reason = "$tenant role:${wanted.role.wire} scope:${scopeText(wanted.scope)} $group",
                priorStateJson = priorState(prior),
            ),
        )
    }

    private fun priorState(prior: List<IdpGroupMapping>): String =
        prior.sortedBy { it.ref }.joinToString(",", """{"mappings":[""", "]}") { mapping ->
            listOf(
                "ref" to mapping.ref,
                "role" to mapping.role.wire,
                "scope" to scopeText(mapping.scope),
                "validFrom" to mapping.validFrom.toString(),
                "validTo" to mapping.validTo?.toString(),
            ).joinToString(",", "{", "}") { (name, value) -> "${jsonString(name)}:${value?.let(::jsonString)}" }
        }

    private fun scopeText(scope: Scope): String = "${scope.level}:${RoleGrantMapper.scopeRefOf(scope)}"

    /** A JSON string literal (RFC 8259 section 7); this module is framework-free and has no JSON library. */
    private fun jsonString(value: String): String =
        buildString {
            append('"')
            value.forEach { char ->
                when {
                    char == '"' || char == '\\' -> append('\\').append(char)
                    char < ' ' -> append("\\u").append(char.code.toString(HEX).padStart(UNICODE_DIGITS, '0'))
                    else -> append(char)
                }
            }
            append('"')
        }

    private companion object {
        const val HEX = 16
        const val UNICODE_DIGITS = 4
    }
}
