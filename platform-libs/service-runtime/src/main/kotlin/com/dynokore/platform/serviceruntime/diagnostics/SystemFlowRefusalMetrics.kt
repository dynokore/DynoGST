package com.dynokore.platform.serviceruntime.diagnostics

/**
 * Counts a refused system-flow call per edge (INV-AC-24994; owner answer 2026-11-18, option A): one count per refused
 * call, by the calling-service filter or the flow-context filter. Framework-free port (ARC-16); the shipped
 * implementation is Micrometer-backed.
 *
 * The three values are bounded (CS-34): [callerService] is the verified caller or [UNKNOWN_CALLER], [operation] the
 * matched template of a contract file or [UNMATCHED_OPERATION] (never the raw request path), [reason] a closed set.
 * No tenant, subject or token is ever a value.
 */
fun interface SystemFlowRefusalMetrics {
    fun refused(
        callerService: String?,
        operation: String?,
        reason: Reason,
    )

    /** The closed set of refusal reasons; [tag] is the value of the `reason` tag. */
    enum class Reason(
        val tag: String,
    ) {
        NOT_DECLARED_CALLER("not_declared_caller"),
        CONTEXT_MISSING("context_missing"),
        CONTEXT_INVALID("context_invalid"),
        ENTITY_OUTSIDE("entity_outside"),
        UNAUTHENTICATED("unauthenticated"),
        ISSUER_UNAVAILABLE("issuer_unavailable"),
    }

    companion object {
        const val UNKNOWN_CALLER = "unknown"
        const val UNMATCHED_OPERATION = "unmatched"
    }
}
