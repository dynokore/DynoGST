package com.dynokore.gst.payload.adapters.events

import com.dynokore.gst.payload.adapters.persistence.JooqEntityConnections
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.HandleOutcome
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * The consumer of the AccessPointRouteChanged event for payload-svc: applies the connection's entity list to the
 * replica when its version is higher than the stored one. It runs in the inbox consumer's transaction. A payload that
 * is not JSON, or lacks or malforms connectionRef, entityRefs or version, is a [ContractViolation]; the
 * acknowledgementRoute and any additional property are ignored.
 */
class AccessPointRouteChangedHandler(
    private val connections: JooqEntityConnections,
) : EventHandler {
    private val json = JsonMapper.builder().build()

    override fun handle(event: Envelope): HandleOutcome {
        val data = parse(event.dataJson)
        val connectionRef = reference(data.get("connectionRef"), "connectionRef")
        val version =
            data.get("version")?.takeUnless { it.isNull }?.takeIf { it.isInt && it.asInt() >= 1 }?.asInt()
                ?: throw ContractViolation("version is missing or not an integer of 1 or more")
        val list = data.get("entityRefs")?.takeUnless { it.isNull }
        if (list == null || !list.isArray) throw ContractViolation("entityRefs is missing or not a list")
        val entityRefs = (0 until list.size()).map { reference(list.get(it), "an entityRefs item") }
        val unique = entityRefs.toSet()
        if (unique.size != entityRefs.size) throw ContractViolation("entityRefs holds a duplicate")
        return if (connections.apply(connectionRef, version, unique)) HandleOutcome.APPLIED else HandleOutcome.IGNORED
    }

    private fun reference(
        node: JsonNode?,
        name: String,
    ): String {
        if (node == null || !node.isString) throw ContractViolation("$name is missing or not text")
        val value = node.asString()
        if (value.isBlank() || value.length > MAX_REF) {
            throw ContractViolation("$name is not a non-blank text of at most $MAX_REF characters")
        }
        return value
    }

    private fun parse(text: String): JsonNode =
        try {
            json.readTree(text)
        } catch (e: tools.jackson.core.JacksonException) {
            throw ContractViolation("the payload is not JSON", e)
        }

    private companion object {
        const val MAX_REF = 40
    }
}
