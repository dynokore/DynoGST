package com.dynokore.gst.transport.bootstrap

import com.dynokore.gst.transport.adapters.ap.IrasEnvironment
import com.dynokore.platform.serviceruntime.jobs.JobDefinition
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration

/** How an adapter's notifications reach transport-svc (INV-Q-9684): the AP calls back, or this service polls. */
enum class NotificationMode { CALLBACK, POLLING }

/**
 * The Access Point adapter configuration (INV-REQ-501, INV-REQ-539): the IRAS environment, its two endpoints and the
 * adapters of this installation. There is no default environment or endpoint: a missing value fails the start.
 */
@ConfigurationProperties("transport.ap")
data class ApProperties(
    val environment: IrasEnvironment,
    val sandboxEndpoint: URI? = null,
    val productionEndpoint: URI? = null,
    val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    val adapters: List<Adapter> = emptyList(),
    val metricsWindow: Duration = Duration.ofHours(1),
    /** How often a POLLING adapter is polled (INV-Q-9684): no default, required when any adapter is POLLING. */
    val pollInterval: Duration? = null,
    /**
     * The overlap window of a credential rotation (INV-REQ-837, INV-Q-18656 A): no default. While it is unset a
     * rotation is refused (fail closed); a value of zero or less is refused at start.
     */
    val rotationOverlap: Duration? = null,
) {
    init {
        require(rotationOverlap == null || !(rotationOverlap.isZero || rotationOverlap.isNegative)) {
            "transport.ap.rotation-overlap must be longer than zero"
        }
        adapters.forEachIndexed { i, a ->
            require(a.pollInterval == null || a.notifications == NotificationMode.POLLING) {
                "${ownProperty(i)} is only allowed on an adapter with notifications POLLING"
            }
        }
        val polling = adapters.filter { it.notifications == NotificationMode.POLLING }
        adapters.forEachIndexed { i, a ->
            require(a.notifications != NotificationMode.POLLING || a.pollInterval != null || pollInterval != null) {
                "transport.ap.poll-interval is required when an adapter has notifications POLLING " +
                    "(or ${ownProperty(i)} on adapter '${a.id}')"
            }
        }
        // the ids are checked in order, so the first bad one is the one named, before any job is registered
        polling.forEach {
            require(POLL_ID.matches(it.id)) {
                "transport.ap.adapters id '${it.id}' of a POLLING adapter must match ${POLL_ID.pattern}"
            }
        }
        adapters.forEachIndexed { i, a ->
            if (a.notifications == NotificationMode.POLLING) {
                val own = a.pollInterval != null
                val name = if (own) ownProperty(i) else "transport.ap.poll-interval"
                val every = checkNotNull(a.pollInterval ?: pollInterval)
                val lease = JobDefinition.DEFAULT_LOCK_AT_LEAST_FOR
                require(every > lease) { "$name $every must be longer than the job lease $lease" }
                try {
                    ApPollSchedule.cron(every)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException(e.message.orEmpty().replace("transport.ap.poll-interval", name), e)
                }
            }
        }
    }

    /** The interval at which [adapter] is polled: its own `poll-interval`, else `transport.ap.poll-interval`. */
    fun effectiveInterval(adapter: Adapter): Duration? = adapter.pollInterval ?: pollInterval

    private fun ownProperty(index: Int) = "transport.ap.adapters[$index].poll-interval"

    /**
     * One adapter: its id in the attempt log, the path segment the AP names it by and how its notifications arrive.
     * The [id] of a POLLING adapter must match `^[a-z0-9-]{1,40}$` so that `ap-poll-<id>` is a valid job name; it is
     * used exactly, never lowercased. The ids of CALLBACK adapters are not checked.
     */
    data class Adapter(
        val id: String,
        val path: String,
        val notifications: NotificationMode = NotificationMode.CALLBACK,
        /** The interval of this POLLING adapter; unset uses `transport.ap.poll-interval`; refused on CALLBACK. */
        val pollInterval: Duration? = null,
    )

    private companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 25L
        val POLL_ID = Regex("^[a-z0-9-]{1,40}$")
    }
}
