package com.dynokore.gst.transport.application

import com.dynokore.gst.transport.domain.TenantRef
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class TestConnectionTest {
    private val t = TenantRef("t-1")
    private val now = Instant.parse("2026-07-01T00:00:00Z")
    private var stored: ConnectionState? = ConnectionState.UP
    private val events = mutableListOf<Pair<ConnectionState, String?>>()
    private val recorded = mutableListOf<Boolean>()

    private fun uc(
        outcome: ProbeOutcome,
        breaker: BreakerState,
    ) = TestConnection(
        { _, _ -> outcome },
        { _, ok ->
            recorded += ok
            breaker
        },
        object : ConnectionStatusStore {
            override fun stored(
                tenant: TenantRef,
                connectionRef: String,
            ) = stored

            override fun save(
                tenant: TenantRef,
                connectionRef: String,
                state: ConnectionState,
            ) {
                stored = state
            }
        },
        { _, _, s, r -> events += s to r },
        Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun `success class is returned and the breaker records a success`() {
        val r = uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.CLOSED).test(t, "CON-1")
        r.classification shouldBe TestClass.SUCCESS
        r.detail shouldBe null
        r.checkedAt shouldBe now
        recorded shouldBe listOf(true)
    }

    @Test
    fun `unreachable class carries its code and records a failure`() {
        val r = uc(ProbeOutcome(TestClass.UNREACHABLE, "CONNECT-TIMEOUT"), BreakerState.CLOSED).test(t, "CON-1")
        r.classification shouldBe TestClass.UNREACHABLE
        r.detail shouldBe "CONNECT-TIMEOUT"
        recorded shouldBe listOf(false)
    }

    @Test
    fun `authentication refused class is returned`() {
        uc(ProbeOutcome(TestClass.AUTHENTICATION_REFUSED, "CREDENTIAL-REFUSED"), BreakerState.CLOSED)
            .test(t, "CON-1")
            .classification shouldBe TestClass.AUTHENTICATION_REFUSED
    }

    @Test
    fun `unexpected response class is returned`() {
        uc(ProbeOutcome(TestClass.UNEXPECTED_RESPONSE, "BAD-STATUS"), BreakerState.CLOSED)
            .test(t, "CON-1")
            .classification shouldBe TestClass.UNEXPECTED_RESPONSE
    }

    @Test
    fun `closed breaker gives UP, half-open DEGRADED, open DOWN`() {
        uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.CLOSED).test(t, "C").state shouldBe ConnectionState.UP
        uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.HALF_OPEN).test(t, "C").state shouldBe ConnectionState.DEGRADED
        uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.OPEN).test(t, "C").state shouldBe ConnectionState.DOWN
    }

    @Test
    fun `look-alike the state is not decided from the class alone`() {
        // a failure class with a closed breaker is UP; a success class with an open breaker is DOWN
        uc(ProbeOutcome(TestClass.UNREACHABLE, "CONNECT-TIMEOUT"), BreakerState.CLOSED).test(t, "C").state shouldBe
            ConnectionState.UP
        uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.OPEN).test(t, "C").state shouldBe ConnectionState.DOWN
    }

    @Test
    fun `a changed state is stored and requests one event with the failure code`() {
        uc(ProbeOutcome(TestClass.UNREACHABLE, "CONNECT-TIMEOUT"), BreakerState.OPEN).test(t, "C")
        stored shouldBe ConnectionState.DOWN
        events shouldBe listOf(ConnectionState.DOWN to "CONNECT-TIMEOUT")
    }

    @Test
    fun `a repeat with an unchanged state requests no event`() {
        val c = uc(ProbeOutcome(TestClass.UNREACHABLE, "CONNECT-TIMEOUT"), BreakerState.OPEN)
        c.test(t, "C")
        c.test(t, "C")
        events.size shouldBe 1
        uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.OPEN).test(t, "C")
        events.size shouldBe 1
    }

    @Test
    fun `a first test with no stored state requests an event`() {
        stored = null
        uc(ProbeOutcome(TestClass.SUCCESS), BreakerState.CLOSED).test(t, "C")
        events shouldBe listOf(ConnectionState.UP to null)
    }

    @Test
    fun `a detail that is not a code is replaced by UNKNOWN and a SUCCESS detail is dropped`() {
        val free = uc(ProbeOutcome(TestClass.UNREACHABLE, "connection timed out"), BreakerState.OPEN).test(t, "C")
        free.detail shouldBe "UNKNOWN"
        events shouldBe listOf(ConnectionState.DOWN to "UNKNOWN")
        uc(ProbeOutcome(TestClass.SUCCESS, "OK-CODE"), BreakerState.CLOSED).test(t, "C").detail shouldBe null
        recorded shouldBe listOf(false, true)
    }

    private val saves = mutableListOf<ConnectionState>()
    private var reads = 0
    private var probes = 0

    private fun steps(breaker: BreakerState) =
        TestConnection(
            { _, _ ->
                probes++
                ProbeOutcome(TestClass.UNREACHABLE, "CONNECT-TIMEOUT")
            },
            { _, ok ->
                recorded += ok
                breaker
            },
            object : ConnectionStatusStore {
                override fun stored(
                    tenant: TenantRef,
                    connectionRef: String,
                ): ConnectionState? {
                    reads++
                    return stored
                }

                override fun save(
                    tenant: TenantRef,
                    connectionRef: String,
                    state: ConnectionState,
                ) {
                    saves += state
                    stored = state
                }
            },
            { _, _, s, r -> events += s to r },
            Clock.fixed(now, ZoneOffset.UTC),
        )

    @Test
    fun `INV-AC-30470 probe step calls probe and breaker once and neither store nor events`() {
        val c = steps(BreakerState.OPEN)
        val p = c.probe(t, "C")
        probes shouldBe 1
        recorded shouldBe listOf(false)
        p.state shouldBe ConnectionState.DOWN
        p.detail shouldBe "CONNECT-TIMEOUT"
        p.checkedAt shouldBe now
        reads shouldBe 0
        saves shouldBe emptyList()
        events shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30470 store step with a differing status saves and returns the earlier status without an event`() {
        val c = steps(BreakerState.OPEN)
        val s = c.store(t, c.probe(t, "C"))
        s shouldBe StoreStep(ConnectionState.UP, true)
        saves shouldBe listOf(ConnectionState.DOWN)
        events shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30470 store step with an equal status saves nothing and reports no change`() {
        stored = ConnectionState.DOWN
        val c = steps(BreakerState.OPEN)
        val s = c.store(t, c.probe(t, "C"))
        s shouldBe StoreStep(ConnectionState.DOWN, false)
        saves shouldBe emptyList()
        events shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30470 store step with no stored status saves and returns null as the earlier status`() {
        stored = null
        val c = steps(BreakerState.OPEN)
        val s = c.store(t, c.probe(t, "C"))
        s shouldBe StoreStep(null, true)
        saves shouldBe listOf(ConnectionState.DOWN)
        events shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30470 announce step requests the event for a changed status with state and detail`() {
        val c = steps(BreakerState.OPEN)
        val p = c.probe(t, "C")
        c.announce(t, p, StoreStep(ConnectionState.UP, true))
        events shouldBe listOf(ConnectionState.DOWN to "CONNECT-TIMEOUT")
        reads shouldBe 0
        saves shouldBe emptyList()
    }

    @Test
    fun `INV-AC-30470 announce step for an unchanged or absent earlier status per the store report`() {
        val c = steps(BreakerState.OPEN)
        val p = c.probe(t, "C")
        c.announce(t, p, StoreStep(ConnectionState.DOWN, false))
        events shouldBe emptyList()
        c.announce(t, p, StoreStep(null, true))
        events shouldBe listOf(ConnectionState.DOWN to "CONNECT-TIMEOUT")
    }

    @Test
    fun `INV-AC-30470 composed test behaves as before for differing equal and absent stored status`() {
        val c = steps(BreakerState.OPEN)
        c.test(t, "C").checkedAt shouldBe now
        events shouldBe listOf(ConnectionState.DOWN to "CONNECT-TIMEOUT")
        saves shouldBe listOf(ConnectionState.DOWN)
        c.test(t, "C")
        events.size shouldBe 1
        stored = null
        c.test(t, "C")
        events.size shouldBe 2
        probes shouldBe 3
    }
}
