package com.dynokore.gst.payload.application.apcheck

/** The local replica of the entity lists per Access Point connection (INV-REQ-1311 behavior 6 and 7). */
fun interface EntityConnections {
    /** The connections whose list names [entityRef], for the bound tenant. Throws when the replica cannot be read. */
    fun connectionsOf(entityRef: String): Set<String>
}
