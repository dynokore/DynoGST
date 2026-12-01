package com.dynokore.gst.evidence.adapters.events

import com.dynokore.gst.evidence.application.payload.PayloadOutcome
import com.dynokore.gst.evidence.application.payload.TransmittedPayloadSealer
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionKind
import com.dynokore.gst.evidence.application.reproduction.ReproductionVersionStore
import com.dynokore.gst.evidence.domain.payload.HeldPayload
import com.dynokore.platform.outboxandqueue.ContractViolation
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.HandleOutcome
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.Base64
import java.util.UUID

/**
 * The consumer of `gst.payload.payload-ready.v1` (INV-REQ-645 behavior 1): holds the payload bytes until the
 * despatch arrives, or seals the parked despatches, through [TransmittedPayloadSealer], in the inbox consumer's
 * transaction. The envelope id is the event id. A payload that is not JSON, or whose `docUuid`, `version`,
 * `payloadBytes` (base64) or `payloadSha256` is missing or malformed, is refused with [ContractViolation]: a poison
 * record that writes nothing.
 *
 * After the sealer answers, unless the payload was REJECTED, the Schematron version of the event is recorded in the
 * same transaction, bound to the event's own payload digest (INV-AC-29348): a CONFLICT payload is recorded under its
 * own digest, so the row never stands for the held payload. The version is the `version` of the one
 * `regenerationKey.packVersions` item whose `packRef` equals `schematron`; no item, several, or a value that is not a
 * string, is blank, exceeds [MAX_PACK_VERSION] characters or cannot be stored unchanged records nothing (never cut).
 * A missing or malformed `regenerationKey` is not a poison record.
 */
class PayloadReadyHandler(
    private val sealer: TransmittedPayloadSealer,
    private val versions: ReproductionVersionStore,
    private val clock: Clock,
) : EventHandler {
    private val json = JsonMapper.builder().build()

    override fun handle(event: Envelope): HandleOutcome {
        val data = parse(event.dataJson)
        val held = HeldPayload(uuid(data), version(data), bytes(data), digest(data))
        val result = sealer.onPayloadReady(event.tenant, event.id.value, held)
        if (result.outcome != PayloadOutcome.REJECTED) {
            schematronVersion(data)?.let {
                versions.insert(
                    event.tenant,
                    event.id.value,
                    held.docUuid,
                    held.version,
                    ReproductionVersionKind.SCHEMATRON,
                    it,
                    held.payloadSha256,
                    clock.instant(),
                )
            }
        }
        return HandleOutcome.APPLIED
    }

    private fun schematronVersion(data: JsonNode): String? =
        data
            .path("regenerationKey")
            .path("packVersions")
            .singleOrNull { it.path("packRef").isString && it.path("packRef").asString() == "schematron" }
            ?.path("version")
            ?.takeIf { it.isString }
            ?.asString()
            ?.takeIf { it.isNotBlank() && it.length <= MAX_PACK_VERSION && isStorable(it) }

    private fun parse(text: String): JsonNode =
        try {
            json.readTree(text)
        } catch (e: tools.jackson.core.JacksonException) {
            throw ContractViolation("the payload is not JSON", e)
        }

    private fun uuid(data: JsonNode): UUID =
        runCatching { UUID.fromString(data.get("docUuid")?.takeIf { it.isString }?.asString()) }
            .getOrElse { throw ContractViolation("docUuid is missing or not a UUID", it) }

    private fun version(data: JsonNode): Int =
        data.get("version")?.takeIf { it.isIntegralNumber && it.canConvertToInt() && it.asInt() >= 1 }?.asInt()
            ?: throw ContractViolation("version is missing or not a positive integer")

    private fun bytes(data: JsonNode): ByteArray =
        runCatching { Base64.getDecoder().decode(data.get("payloadBytes")?.takeIf { it.isString }?.asString()) }
            .getOrElse { throw ContractViolation("payloadBytes is missing or not base64", it) }

    private fun digest(data: JsonNode): String =
        data.get("payloadSha256")?.takeIf { it.isString && it.asString().isNotBlank() }?.asString()
            ?: throw ContractViolation("payloadSha256 is missing or blank")
}

private const val MAX_PACK_VERSION = 64

/** PostgreSQL text holds no NUL, and an unpaired surrogate has no UTF-8 form (it would be stored as `?`). */
private fun isStorable(value: String): Boolean = '\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)
