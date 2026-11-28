package com.dynokore.gst.ingestion.adapters.clients

import com.dynokore.gst.ingestion.adapters.clients.tenancy.api.SubmissionScopeApi
import com.dynokore.gst.ingestion.adapters.clients.tenancy.model.SubmissionScopeResponse
import com.dynokore.gst.ingestion.application.backfill.SubmissionScopeRead
import com.dynokore.gst.ingestion.application.backfill.SubmissionScopeSource
import com.dynokore.gst.ingestion.domain.backfill.DatePeriod
import com.dynokore.platform.serviceruntime.resilience.Deadline
import com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import org.openapitools.client.infrastructure.ApiClient
import org.openapitools.client.infrastructure.RequestConfig
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue
import java.time.Clock
import java.time.Duration

/**
 * TPL-07, ARC-08: the `getSubmissionScope` operation of tenancy-svc (INV-REQ-1086) over HTTP, through the client
 * generated from the owner's contract (STK-46) and the policy of the sync edge. It fails closed: only a readable 200
 * is an [SubmissionScopeRead.Answer]; every other outcome is [SubmissionScopeRead.Unavailable].
 */
@Component
class TenancySubmissionScopeAdapter(
    @Qualifier("internalRestClientBuilder") builder: RestClient.Builder,
    registry: ResilienceRegistry,
    private val clock: Clock,
    environment: Environment,
) : SubmissionScopeSource {
    private val restClient = builder.baseUrl(baseUrl(environment)).build()
    private val api = SubmissionScopeApi(restClient)
    private val transport = Transport(restClient)
    private val policy = registry.forEdge(EDGE)
    private val mapper =
        JsonMapper
            .builder()
            .addModule(KotlinModule.Builder().build())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build()

    override fun read(entityRef: String): SubmissionScopeRead {
        // API-29: the deadline of the request being served; a call with none behind it gets the edge's contract timeout
        val deadline = CurrentDeadline.current() ?: Deadline.after(EDGE_TIMEOUT, clock)
        return try {
            policy.execute(
                deadline,
                onCallNotPermitted = { unavailable("call not permitted (breaker open or bulkhead full)") },
                onConnectFailure = { unavailable("connection refused") },
                onTimeout = { unavailable("timed out") },
            ) {
                send(entityRef)
            }
        } catch (failure: RestClientResponseException) {
            // a 5xx leaves the policy as an exception, so that its retry and its breaker count it
            unavailable("HTTP ${failure.statusCode.value()}")
        } catch (failure: RestClientException) {
            unavailable("no readable answer (${failure.javaClass.simpleName})")
        }
    }

    /** The edge gave no usable answer (ARC-19): the caller records nothing. */
    private fun unavailable(reason: String): SubmissionScopeRead = SubmissionScopeRead.Unavailable("$EDGE: $reason")

    /** A 4xx is tenancy-svc's decision: it is neither retried nor counted against the breaker. */
    private fun send(entityRef: String): SubmissionScopeRead =
        try {
            val response = transport.get(api.getSubmissionScopeRequestConfig(entityRef))
            answer(response.statusCode.value(), response.body)
        } catch (failure: RestClientResponseException) {
            if (!failure.statusCode.is4xxClientError) throw failure
            unavailable("HTTP ${failure.statusCode.value()}")
        }

    private fun answer(
        status: Int,
        raw: String?,
    ): SubmissionScopeRead {
        if (status != HttpStatus.OK.value()) return unavailable("HTTP $status")
        return parse(raw.orEmpty()) ?: unavailable("HTTP $status with an unreadable body")
    }

    /**
     * Null for a body that is not the contract's, including a date member that is not a `yyyy-MM-dd` string and a
     * period that starts after its end.
     */
    private fun parse(raw: String): SubmissionScopeRead.Answer? =
        try {
            if (!datesAreIsoStrings(mapper.readTree(raw))) {
                null
            } else {
                val body = mapper.readValue<SubmissionScopeResponse>(raw)
                SubmissionScopeRead.Answer(
                    body.submissionActivatedOn,
                    body.currentPeriod?.let { DatePeriod(it.periodStart, it.periodEnd) },
                )
            }
        } catch (_: JacksonException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    /**
     * `format: date` and not nullable: each date member that is present is a string of that form. It is checked on the
     * tree, because binding would coerce a number, an array or an empty string to a date or to an absent member.
     */
    private fun datesAreIsoStrings(root: JsonNode): Boolean {
        val period = root.get("currentPeriod")
        return listOfNotNull(root.get("submissionActivatedOn"), period?.get("periodStart"), period?.get("periodEnd"))
            .all { it.isString && ISO_DATE.matches(it.stringValue()) }
    }

    /** The generated `ApiClient` sends the request; the answer comes back raw, so the status precedes any parsing. */
    private class Transport(
        client: RestClient,
    ) : ApiClient(client) {
        fun get(config: RequestConfig<Unit>): ResponseEntity<String> =
            prepare(defaults(config)).retrieve().toEntity(String::class.java)
    }

    private companion object {
        const val URL_PROPERTY = "ingestion.tenancy-svc-url"
        const val EDGE = "ingestion-svc->tenancy-svc"
        val ISO_DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

        /** `x-timeout` of `getSubmissionScope` in the tenancy contract. */
        val EDGE_TIMEOUT: Duration = Duration.ofMillis(2000)

        /** Required and not blank, with no default (TPL-16, twelve-factor config): the context fails without it. */
        fun baseUrl(environment: Environment): String =
            environment.getRequiredProperty(URL_PROPERTY).also {
                require(it.isNotBlank()) { "$URL_PROPERTY must not be blank" }
            }
    }
}
