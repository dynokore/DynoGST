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
        val version = version(data)
        val entityRefs = entityRefs(data)
        return if (connections.apply(
                connectionRef,
                version,
                entityRefs,
            )
        ) {
            HandleOutcome.APPLIED
        } else {
            HandleOutcome.IGNORED
        }
    }

    private fun version(data: JsonNode): Int =
        data
            .get("version")
            ?.takeUnless { it.isNull }
            ?.takeIf { it.isInt && it.asInt() >= 1 }
            ?.asInt()
            ?: throw ContractViolation("version is missing or not an integer of 1 or more")

    /** The list of 1 to 40 character references; a duplicate breaks the schema's uniqueness and is refused. */
    private fun entityRefs(data: JsonNode): Set<String> {
        val list =
            data.get("entityRefs")?.takeIf { it.isArray }
                ?: throw ContractViolation("entityRefs is missing or not a list")
        val refs = (0 until list.size()).map { reference(list.get(it), "an entityRefs item") }
        return refs.toSet().also { if (it.size != refs.size) throw ContractViolation("entityRefs holds a duplicate") }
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
