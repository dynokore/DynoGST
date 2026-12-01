package com.dynokore.gst.consoleBff.adapters.clients

import com.dynokore.gst.consoleBff.application.override.OwnerReply
import com.dynokore.gst.consoleBff.application.promotion.ConfigurationChange
import com.dynokore.gst.consoleBff.application.promotion.PromotionDiffPort
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import org.springframework.core.env.Environment
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration

/** `x-timeout` of `previewConfigurationPromotion`: the export call and the diff call of one preview share it. */
private val PREVIEW_BUDGET: Duration = Duration.ofMillis(3000)

/** `maxLength` of `packId` of `exportMappingPack`; a longer bundle id is refused, never cut (ASVS V5.1). */
internal const val MAPPING_PACK_ID_MAX = 40

/** The six header names of `exportMappingPack`, equal to the property names of `MappingSpreadsheetRow`. */
internal val MAPPING_CSV_HEADER =
    listOf("internalTaxCode", "description", "irasCode", "rate", "sourceClass", "citation")

/** `console.rules-svc-url`: the base URL of rules-svc for the edge `console-bff->rules-svc` (x-timeout 2000 ms). */
internal const val RULES_URL_PROPERTY = "console.rules-svc-url"
internal const val RULES_EDGE = "console-bff->rules-svc"

private val json = JsonMapper.builder().build()

/**
 * Reads the export of one domain from its owning service and then the owning service's diff of it (INV-REQ-1128
 * behavior 4); nothing is stored here. The end-user token comes from the interceptor of the injected builder. Both
 * calls run on one [Deadline] (the request's, or a fresh one of 3000 ms) through the policy of the edge; a failure
 * of the first call is returned and the second call is not made. A failure is never an empty list of changes.
 */
internal class PromotionOwnerEdge(
    private val edge: String,
    builder: RestClient.Builder,
    baseUrl: String,
    registry: ResilienceRegistry,
    private val clock: Clock,
) {
    private val restClient = builder.clone().baseUrl(baseUrl).build()
    private val policy = registry.forEdge(edge)

    fun deadline(): Deadline = CurrentDeadline.current() ?: Deadline.after(PREVIEW_BUDGET, clock)

    fun unavailable(why: String): OwnerReply.Unavailable = OwnerReply.Unavailable("$edge: $why")

    /** The body of a 2xx answer of [request], or the failure as an [OwnerReply]. */
    fun send(
        deadline: Deadline,
        request: (RestClient) -> RestClient.RequestHeadersSpec<*>,
    ): OwnerReply<String> {
        if (deadline.isExpired(clock)) return unavailable("deadline exceeded")
        return policy.execute(
            deadline,
            onCallNotPermitted = { unavailable("call not permitted (breaker open)") },
            onConnectFailure = { unavailable("connection refused") },
            onTimeout = { unavailable("timed out") },
        ) {
            try {
                val response = request(restClient).retrieve().toEntity(String::class.java)
                val body = response.body
                if (response.statusCode.is2xxSuccessful && body != null) {
                    OwnerReply.Ok(body)
                } else {
                    unavailable("unexpected status ${response.statusCode.value()}")
                }
            } catch (failure: RestClientResponseException) {
                val status = failure.statusCode.value()
                val refusal =
                    if (failure.statusCode.is4xxClientError) {
                        OwnerEnvelope.refusal(status, failure.responseBodyAsString)
                    } else {
                        null
                    }
                if (refusal != null) OwnerReply.Refused(refusal) else unavailable("status $status")
            } catch (failure: RestClientException) {
                unavailable("no answer (${failure.javaClass.simpleName})")
            }
        }
    }

    /** The changes of a diff answer `{"changes":[...]}`, or null when the answer is not that shape. */
    fun changes(raw: String): List<ConfigurationChange>? {
        val list = OwnerEnvelope.tree(raw)?.get("changes")?.takeIf { it.isArray } ?: return null
        val parsed =
            (0 until list.size()).map { list.get(it) }.map { node ->
                val path = OwnerEnvelope.text(node, "path")
                val change = OwnerEnvelope.text(node, "change")
                if (!node.isObject || path == null || change == null) {
                    null
                } else {
                    ConfigurationChange(
                        path,
                        change,
                        OwnerEnvelope.text(node, "current"),
                        OwnerEnvelope.text(node, "proposed"),
                    )
                }
            }
        return if (parsed.any { it == null }) null else parsed.filterNotNull()
    }
}

private fun PromotionOwnerEdge.diffAfterExport(
    exportRequest: (RestClient) -> RestClient.RequestHeadersSpec<*>,
    partOf: (String) -> String?,
    diffPath: String,
): OwnerReply<List<ConfigurationChange>> {
    val deadline = deadline()
    return when (val exported = send(deadline, exportRequest)) {
        is OwnerReply.Ok -> {
            val part = partOf(exported.value)
            if (part == null) {
                unavailable("unreadable export of bundle")
            } else {
                when (
                    val answer =
                        send(deadline) {
                            it
                                .post()
                                .uri(diffPath)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(part)
                        }
                ) {
                    is OwnerReply.Ok -> {
                        changes(answer.value)?.let { OwnerReply.Ok(it) }
                            ?: unavailable("unreadable diff answer")
                    }

                    is OwnerReply.Refused -> {
                        answer
                    }

                    is OwnerReply.Unavailable -> {
                        answer
                    }
                }
            }
        }

        is OwnerReply.Refused -> {
            exported
        }

        is OwnerReply.Unavailable -> {
            exported
        }
    }
}

/**
 * `mapping-pack` of the promotion diff: `exportMappingPack` of rules-svc with the bundle id as `packId`, then
 * `diffMappingPackBundle` with the entries of the CSV. A bundle id longer than 40 characters (or blank) is refused
 * with no call. The base URL is the property [RULES_URL_PROPERTY].
 */
class RulesPromotionClient internal constructor(
    private val edge: PromotionOwnerEdge,
) : PromotionDiffPort {
    constructor(
        builder: RestClient.Builder,
        registry: ResilienceRegistry,
        clock: Clock,
        environment: Environment,
    ) : this(PromotionOwnerEdge(RULES_EDGE, builder, requiredUrl(environment, RULES_URL_PROPERTY), registry, clock))

    override fun diff(bundleId: String): OwnerReply<List<ConfigurationChange>> =
        if (bundleId.isBlank() || bundleId.length > MAPPING_PACK_ID_MAX) {
            edge.unavailable("bundle id is empty or longer than $MAPPING_PACK_ID_MAX characters; no call made")
        } else {
            edge.diffAfterExport(
                { it.get().uri("/internal/v1/rules/mapping-packs/{packId}/export", bundleId).accept(CSV) },
                { csv -> MappingCsv.part(bundleId, csv) },
                "/internal/v1/rules/mapping-pack-diffs",
            )
        }

    private companion object {
        val CSV = MediaType.parseMediaType("text/csv")
    }
}

/**
 * `identity-triple` of the promotion diff: `exportIdentityTriples` of masterdata-svc with the bundle id, then
 * `diffIdentityTripleBundle` with the exported part passed on as it is.
 */
class MasterdataPromotionClient internal constructor(
    private val edge: PromotionOwnerEdge,
) : PromotionDiffPort {
    constructor(
        builder: RestClient.Builder,
        registry: ResilienceRegistry,
        clock: Clock,
        environment: Environment,
    ) : this(
        PromotionOwnerEdge(
            OwningService.MASTERDATA.edge,
            builder,
            OwningServiceEdge.baseUrl(environment, OwningService.MASTERDATA),
            registry,
            clock,
        ),
    )

    override fun diff(bundleId: String): OwnerReply<List<ConfigurationChange>> =
        if (bundleId.isBlank() || bundleId.length > IDENTITY_BUNDLE_ID_MAX) {
            edge.unavailable("bundle id is empty or longer than $IDENTITY_BUNDLE_ID_MAX characters; no call made")
        } else {
            edge.diffAfterExport(
                {
                    it
                        .get()
                        .uri(
                            "/internal/v1/masterdata/identity-triple-bundles/{bundleId}",
                            bundleId,
                        ).accept(MediaType.APPLICATION_JSON)
                },
                { body -> body.takeIf { exportedPart(it) } },
                "/internal/v1/masterdata/identity-triple-diffs",
            )
        }

    private fun exportedPart(body: String): Boolean = OwnerEnvelope.tree(body)?.get("triples")?.isArray == true

    private companion object {
        const val IDENTITY_BUNDLE_ID_MAX = 64
    }
}

private fun requiredUrl(
    environment: Environment,
    property: String,
): String =
    environment.getRequiredProperty(property).also {
        require(it.isNotBlank() && !it.startsWith("\${")) { "$property must be set" }
    }

/** The mapping-pack part (`MappingPackBundlePart`) built from the CSV of `exportMappingPack`. */
internal object MappingCsv {
    private val required = setOf("internalTaxCode", "irasCode", "sourceClass")

    /** The JSON of the part, or null when the file is no CSV of the six header names or a row has another width. */
    fun part(
        bundleId: String,
        csv: String,
    ): String? {
        val rows =
            try {
                CsvReader(csv).read()
            } catch (_: MalformedCsv) {
                null
            } ?: return null
        val body = rows.drop(1)
        val wellFormed = rows.firstOrNull() == MAPPING_CSV_HEADER && body.all { it.size == MAPPING_CSV_HEADER.size }
        return if (wellFormed) json.writeValueAsString(build(bundleId, body)) else null
    }

    private fun build(
        bundleId: String,
        body: List<List<String>>,
    ): JsonNode {
        val entries = json.createArrayNode()
        for (row in body) {
            val entry = json.createObjectNode()
            // an empty optional cell is an absent property; `rate` has a pattern that "" does not match
            MAPPING_CSV_HEADER.forEachIndexed { i, name ->
                if (row[i].isNotEmpty() ||
                    name in required
                ) {
                    entry.put(name, row[i])
                }
            }
            entries.add(entry)
        }
        val part = json.createObjectNode()
        part.put("bundleId", bundleId)
        part.set("entries", entries as JsonNode)
        return part
    }
}

private class MalformedCsv : RuntimeException()

/** RFC 4180: quoted fields with doubled quotes, commas and line breaks inside quotes; blank lines are skipped. */
private class CsvReader(
    private val text: String,
) {
    private var pos = 0

    fun read(): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        while (pos < text.length) {
            val fields = mutableListOf(field())
            while (peek() == ',') {
                pos++
                fields += field()
            }
            endOfRecord()
            if (fields != listOf("")) rows += fields
        }
        return rows
    }

    private fun peek(): Char? = text.getOrNull(pos)

    private fun field(): String = if (peek() == '"') quoted() else unquoted()

    private fun unquoted(): String {
        val start = pos
        while (peek()?.let { it != ',' && it != '\r' && it != '\n' } == true) pos++
        val value = text.substring(start, pos)
        if ('"' in value) throw MalformedCsv()
        return value
    }

    private fun quoted(): String {
        pos++
        val out = StringBuilder()
        while (true) {
            val c = peek() ?: throw MalformedCsv()
            pos++
            if (c != '"') {
                out.append(c)
            } else if (peek() == '"') {
                out.append(c)
                pos++
            } else {
                return out.toString()
            }
        }
    }

    private fun endOfRecord() {
        when (peek()) {
            null -> Unit
            '\n' -> pos++
            '\r' -> pos += if (text.getOrNull(pos + 1) == '\n') 2 else 1
            else -> throw MalformedCsv()
        }
    }
}
