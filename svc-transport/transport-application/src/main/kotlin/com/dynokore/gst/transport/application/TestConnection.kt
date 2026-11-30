package com.dynokore.gst.transport.application

import com.dynokore.gst.transport.domain.TenantRef
import java.time.Clock
import java.time.Instant

/** Class of a connection test (INV-REQ-835); names fixed by the transport contract task INV-T-18670. */
enum class TestClass { SUCCESS, UNREACHABLE, AUTHENTICATION_REFUSED, UNEXPECTED_RESPONSE }

/** Health state of a connection, equal to the circuit-breaker state after the outcome (INV-REQ-836). */
enum class ConnectionState { UP, DEGRADED, DOWN }

/** Circuit-breaker state of the adapter (INV-REQ-1353): closed is UP, half-open DEGRADED, open DOWN. */
enum class BreakerState(
    val state: ConnectionState,
) {
    CLOSED(ConnectionState.UP),
    HALF_OPEN(ConnectionState.DEGRADED),
    OPEN(ConnectionState.DOWN),
}

/** What the AP probe saw; [detail] is a code only, never free text (INV-Q-2944), and absent on SUCCESS. */
data class ProbeOutcome(
    val classification: TestClass,
    val detail: String? = null,
)

/** Port of the AP probe: one call to the access point through the connection's adapter. */
fun interface ApProbe {
    fun probe(
        tenant: TenantRef,
        connectionRef: String,
    ): ProbeOutcome
}

/** Port of the adapter circuit breaker; thresholds live behind it, not in this module. */
fun interface AdapterBreaker {
    /** Records the outcome and returns the breaker state after it. */
    fun record(
        connectionRef: String,
        success: Boolean,
    ): BreakerState
}

/** Port of the stored status of a connection. */
interface ConnectionStatusStore {
    fun stored(
        tenant: TenantRef,
        connectionRef: String,
    ): ConnectionState?

    fun save(
        tenant: TenantRef,
        connectionRef: String,
        state: ConnectionState,
    )
}

/** Port that requests the `ConnectionStatusChanged` event. */
fun interface ConnectionStatusEvents {
    fun requestChanged(
        tenant: TenantRef,
        connectionRef: String,
        state: ConnectionState,
        lastFailureReason: String?,
    )
}

data class ConnectionTestResult(
    val connectionRef: String,
    val classification: TestClass,
    val detail: String?,
    val state: ConnectionState,
    val checkedAt: Instant,
)

/** Result of the probe step: class, detail code, breaker state after the outcome and the one check time. */
data class ProbeStep(
    val connectionRef: String,
    val classification: TestClass,
    val detail: String?,
    val state: ConnectionState,
    val checkedAt: Instant,
)

/** Result of the store step: the status stored before (null if none) and whether it differed from the new one. */
data class StoreStep(
    val before: ConnectionState?,
    val changed: Boolean,
)

/**
 * `testConnection` (INV-REQ-835, INV-REQ-836 behavior 4): probes the AP, records the outcome in the breaker and
 * returns the class with `state` equal to the breaker state after the outcome. The state never comes from the class
 * alone. `ConnectionStatusChanged` is requested only where the state differs from the stored one. A detail is a code
 * only (INV-Q-2944): free text from the probe, or any detail on SUCCESS, is replaced by `UNKNOWN` / dropped, never
 * surfaced and never fails the test. Every non-SUCCESS class counts as a breaker failure (INV-REQ-836 mapping).
 * Saving the state and requesting the event are not one transaction here; the unit of work (outbox, as in
 * `RouteChangeRecorder`) is part of the HTTP/persistence wiring of INV-T-18675.
 */
class TestConnection(
    private val probe: ApProbe,
    private val breaker: AdapterBreaker,
    private val status: ConnectionStatusStore,
    private val events: ConnectionStatusEvents,
    private val clock: Clock,
) {
    /** Step 1: probes the AP and records the breaker outcome; touches neither the status store nor the events. */
    fun probe(
        tenant: TenantRef,
        connectionRef: String,
    ): ProbeStep {
        val outcome = probe.probe(tenant, connectionRef)
        val success = outcome.classification == TestClass.SUCCESS
        val detail = if (success) null else outcome.detail?.let { if (CODE.matches(it)) it else UNKNOWN_DETAIL }
        val state = breaker.record(connectionRef, success).state
        return ProbeStep(connectionRef, outcome.classification, detail, state, clock.instant())
    }

    /** Step 2: reads the stored status and saves the new one where it differs; requests no event. */
    fun store(
        tenant: TenantRef,
        step: ProbeStep,
    ): StoreStep {
        val before = status.stored(tenant, step.connectionRef)
        val changed = before != step.state
        if (changed) status.save(tenant, step.connectionRef, step.state)
        return StoreStep(before, changed)
    }

    /** Step 3: requests `ConnectionStatusChanged` only where the store step reported a change. */
    fun announce(
        tenant: TenantRef,
        step: ProbeStep,
        stored: StoreStep,
    ) {
        if (stored.changed) events.requestChanged(tenant, step.connectionRef, step.state, step.detail)
    }

    fun test(
        tenant: TenantRef,
        connectionRef: String,
    ): ConnectionTestResult {
        val step = probe(tenant, connectionRef)
        val stored = store(tenant, step)
        announce(tenant, step, stored)
        return ConnectionTestResult(connectionRef, step.classification, step.detail, step.state, step.checkedAt)
    }

    private companion object {
        val CODE = Regex("^[A-Z][A-Z0-9_-]{1,31}$")
        const val UNKNOWN_DETAIL = "UNKNOWN"
    }
}
