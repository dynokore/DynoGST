package com.dynokore.platform.serviceruntime.identity

import java.net.URI

/**
 * This service's own workload identity for one called service, read fresh on every call (STK-26) —
 * never cached, so the cluster's own rotation of the projected token is visible
 * on the very next call, the same discipline `SecretStore` (STK-29) uses for
 * mounted secrets.
 *
 * A token is made for one audience, so [current] takes the destination of the request: the origin of it chooses the
 * token, and a destination with no token configured for it is refused (INV-AC-30019; RFC 8725 section 3.9).
 */
fun interface WorkloadTokenSource {
    fun current(destination: URI): WorkloadToken
}
