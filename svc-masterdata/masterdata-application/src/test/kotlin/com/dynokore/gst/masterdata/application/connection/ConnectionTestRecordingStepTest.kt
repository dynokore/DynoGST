package com.dynokore.gst.masterdata.application.connection

import com.dynokore.gst.masterdata.domain.connection.CallFailure
import com.dynokore.gst.masterdata.domain.connection.CallRecord
import com.dynokore.gst.masterdata.domain.connection.ConnectionRecord
import com.dynokore.gst.masterdata.domain.connection.ConnectionState
import com.dynokore.gst.masterdata.domain.connection.ConnectionTestResult
import com.dynokore.gst.masterdata.domain.connection.EnvironmentTag
import com.dynokore.gst.masterdata.domain.connection.HealthSettings
import com.dynokore.gst.masterdata.domain.connection.LastFailure
import com.dynokore.gst.masterdata.domain.connection.TestClass
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

private object RsTx : TransactionRunner {
    override fun <T> inTransaction(block: () -> T): T = block()
}

private class RsClock(
    private val now: Instant,
) : Clock() {
    override fun getZone(): ZoneOffset = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now
}

private class RsStore(
    private val record: ConnectionRecord?,
) : ConnectionStore {
    override fun find(connectionRef: String) = record?.takeIf { it.connectionRef == connectionRef }

    override fun findByServiceAndTag(
        externalService: String,
        environmentTag: EnvironmentTag,
    ) = record

    override fun save(record: ConnectionRecord) = Unit

    override fun nextRef() = "CON-1"
}

private class RsCalls(
    val all: MutableList<CallRecord>,
) : CallRecords {
    override fun between(
        connectionRef: String,
        from: Instant,
        to: Instant,
    ) = all.filter { !it.at.isBefore(from) && !it.at.isAfter(to) }

    override fun lastFailure(connectionRef: String): LastFailure? = null

    override fun hasAny(connectionRef: String) = all.isNotEmpty()
}

private class RsMemory(
    var state: ConnectionState?,
) : ConnectionStateMemory {
    var remembered = 0

    override fun lastRequested(connectionRef: String) = state

    override fun remember(
        connectionRef: String,
        state: ConnectionState,
    ) {
        this.state = state
        remembered++
    }
}

class ConnectionTestRecordingStepTest {
    private val t0 = Instant.parse("2026-03-20T00:00:00Z")
    private val record =
        ConnectionRecord("CON-1", "DIRECTORY", "https://d.example", "cred", EnvironmentTag.SANDBOX, "masterdata-svc")
    private val settings =
        HealthSettings(Duration.ofMinutes(5), failureThreshold = 3, openFor = Duration.ofSeconds(30), percentile = 95)
    private val result = ConnectionTestResult(TestClass.SUCCESS, "OK")
    private val published = mutableListOf<ConnectionStatusChanged>()

    private class Seen {
        val steps = mutableListOf<ConnectionTestRecordingStep>()
        val testerCalls get() = steps.size
    }

    private fun testConnection(
        seen: Seen,
        known: Boolean = true,
        allow: Boolean = true,
    ) = TestConnection(RsTx, RsStore(record.takeIf { known }), { _, step ->
        seen.steps += step
        result
    }, { allow })

    private fun step(called: MutableList<String>) = ConnectionTestRecordingStep { _, _ -> called += "x" }

    private val caller = PersonRef("USR-1")

    private fun command(env: String = "SANDBOX") = TestConnectionCommand(caller, "CON-1", env)

    private fun evaluator(
        remembered: ConnectionState?,
        ok: Boolean,
        memory: RsMemory = RsMemory(remembered),
    ): Pair<EvaluateConnectionStatus, RsMemory> {
        val failure = if (ok) null else CallFailure(TestClass.UNREACHABLE, "CONNECT-TIMEOUT")
        val calls =
            if (ok) {
                listOf(CallRecord(t0, Duration.ofMillis(100), null))
            } else {
                List(3) { CallRecord(t0.plusSeconds(it.toLong()), Duration.ofMillis(300), failure) }
            }
        val ports = HealthPorts(RsStore(record), RsCalls(calls.toMutableList()))
        val clock = RsClock(t0.plusSeconds(10))
        return EvaluateConnectionStatus(RsTx, ports, memory, { published += it }, settings, clock) to memory
    }

    @Test
    fun `INV-AC-30501 the tester receives exactly the recording step of the call`() {
        val seen = Seen()
        val mine = step(mutableListOf())
        val other = step(mutableListOf())
        val out = testConnection(seen).handle(command(), mine)
        assertEquals(TestConnectionOutcome.Tested(result), out)
        assertEquals(1, seen.testerCalls)
        assertSame(mine, seen.steps.single())
        assertTrue(seen.steps.single() !== other)
    }

    @Test
    fun `INV-AC-30501 a refused or unknown call calls neither the tester nor the recording step`() {
        val called = mutableListOf<String>()
        val s = step(called)
        val seen = Seen()
        assertEquals(TestConnectionOutcome.Forbidden, testConnection(seen, allow = false).handle(command(), s))
        assertEquals(TestConnectionOutcome.UnknownEnvironment, testConnection(seen).handle(command("MOON"), s))
        val mismatch = testConnection(seen).handle(command("PRODUCTION"), s)
        assertEquals(TestConnectionOutcome.EnvironmentMismatchRefused, mismatch)
        assertEquals(TestConnectionOutcome.Unknown, testConnection(seen, known = false).handle(command(), s))
        assertEquals(0, seen.testerCalls)
        assertTrue(called.isEmpty())
    }

    @Test
    fun `INV-AC-30501 the evaluation returns the earlier status and a change where the remembered status differs`() {
        val (evaluate, memory) = evaluator(ConnectionState.DOWN, ok = true)
        val evaluation = evaluate.handle("CON-1")
        assertEquals(ConnectionStatusEvaluation(ConnectionState.DOWN, true), evaluation)
        assertEquals(ConnectionState.UP, memory.state)
        assertEquals(listOf(ConnectionState.UP), published.map { it.state })
        assertEquals(1, memory.remembered)
    }

    @Test
    fun `INV-AC-30501 the evaluation reports no change and publishes nothing where the remembered status is equal`() {
        val (evaluate, memory) = evaluator(ConnectionState.UP, ok = true)
        val evaluation = evaluate.handle("CON-1")
        assertEquals(ConnectionState.UP, evaluation.previous)
        assertFalse(evaluation.changed)
        assertTrue(published.isEmpty())
        assertEquals(0, memory.remembered)
    }

    @Test
    fun `INV-AC-30501 the evaluation reports no earlier status and a change where none is remembered`() {
        val (evaluate, memory) = evaluator(null, ok = false)
        val evaluation = evaluate.handle("CON-1")
        assertNull(evaluation.previous)
        assertTrue(evaluation.changed)
        assertTrue(published.isEmpty())
        assertEquals(ConnectionState.DOWN, memory.state)
        assertEquals(1, memory.remembered)
    }

    @Test
    fun `INV-AC-30501 where nothing is evaluated the evaluation reports no change`() {
        val memory = RsMemory(null)
        val ports = HealthPorts(RsStore(record), RsCalls(mutableListOf()))
        val none = EvaluateConnectionStatus(RsTx, ports, memory, { published += it }, settings, RsClock(t0))
        assertEquals(ConnectionStatusEvaluation.NOT_EVALUATED, none.handle("CON-1"))
        val someCalls = RsCalls(mutableListOf(CallRecord(t0, Duration.ZERO, null)))
        val unknown =
            EvaluateConnectionStatus(
                RsTx,
                HealthPorts(RsStore(null), someCalls),
                memory,
                { published += it },
                settings,
                RsClock(t0),
            )
        assertEquals(ConnectionStatusEvaluation(null, false), unknown.handle("CON-1"))
        assertEquals(0, memory.remembered)
        assertTrue(published.isEmpty())
    }
}
