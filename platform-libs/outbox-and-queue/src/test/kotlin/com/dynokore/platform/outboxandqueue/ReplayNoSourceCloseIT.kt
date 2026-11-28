package com.dynokore.platform.outboxandqueue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Close delivery and no hold of a no-source end (INV-REQ-1205 b6; INV-T-29181, INV-AC-29177), on PostgreSQL 17 and 18:
 * the sink calls, listener calls and close records of a (payload-svc, evidence-svc) pair that ends no-source with one
 * covered single-producer topic ([PAYLOAD_TOPIC]) and one uncovered topic ([ARTEFACT_TOPIC]); and those of an
 * 'every service' pair that moved two topics, whose covered one closes only with every seen source's answer.
 */
@Tag("integration")
class ReplayNoSourceCloseIT {
    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a close the sink failed is sent again until recorded as sent, and not after`(image: String) {
        NoSourceScenario(image).use { s ->
            val replayId = noSourceAnswered(s)
            val sink = FlakyCloseSink(s, failures = 1)
            val intake = s.intake(PAYLOAD, sink)

            assertThrows(IllegalStateException::class.java) { intake.pollOnce() }
            assertEquals(listOf(PAYLOAD_TOPIC), sink.calls.map { it.topic })
            assertEquals(listOf(true), sink.rowWasClosed, "sent after the marker's transaction committed")
            assertEquals(1L, s.closeRecords("close-pending:$PAYLOAD|$PAYLOAD_TOPIC"))
            assertTrue(s.told().isEmpty(), "not told before the close is sent")

            assertEquals(1, intake.closeCompleted())
            assertEquals(listOf(PAYLOAD_TOPIC, PAYLOAD_TOPIC), sink.calls.map { it.topic })
            assertEquals(setOf(replayId), sink.calls.map { it.replayId }.toSet())
            assertEquals(1L, s.closeRecords("close-sent:$PAYLOAD|$PAYLOAD_TOPIC"))
            assertEquals(1L, s.closeRecords(), "one record, for the covered topic only")

            assertEquals(0, intake.closeCompleted())
            assertEquals(0, s.intake(PAYLOAD, sink).closeCompleted())
            assertEquals(2, sink.calls.size, "a sent record is never sent again")
            assertEquals(listOf(listOf(PAYLOAD_TOPIC)), s.told(), "told once, the covered topic only")
            assertTrue(sink.calls.none { it.topic == ARTEFACT_TOPIC })
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a new intake instance sends a close record left pending`(image: String) {
        NoSourceScenario(image).use { s ->
            noSourceAnswered(s)
            val down = FlakyCloseSink(s, failures = Int.MAX_VALUE)
            assertThrows(IllegalStateException::class.java) { s.intake(PAYLOAD, down).pollOnce() }
            assertEquals(1L, s.closeRecords("close-pending:"))
            val sink = FlakyCloseSink(s, failures = 0)
            assertEquals(1, s.intake(PAYLOAD, sink).closeCompleted())
            assertEquals(listOf(PAYLOAD_TOPIC), sink.calls.map { it.topic })
            assertEquals(1L, s.closeRecords("close-sent:"))
            assertEquals(0L, s.closeRecords("close-pending:"))
            assertEquals(listOf(listOf(PAYLOAD_TOPIC)), s.told())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a listener that throws after the close does not cause another close`(image: String) {
        NoSourceScenario(image).use { s ->
            noSourceAnswered(s)
            var calls = 0
            val intake =
                s.intake(PAYLOAD) { _, _, _ ->
                    calls++
                    error("listener failure")
                }
            intake.pollOnce()
            intake.pollOnce()
            assertEquals(1, calls)
            assertEquals(listOf(PAYLOAD_TOPIC), s.closedTopics())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 live events of the uncovered topic apply without a hold, before and after the end`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            val applied = CopyOnWriteArrayList<UUID>()
            val live =
                s.harness.consumer(
                    ConsumerSubscription("evidence-svc", ARTEFACT_TOPIC, "evidence"),
                    s.harness.evidence.boundary,
                    object : EventHandler {
                        override fun handle(event: Envelope): HandleOutcome {
                            applied += UUID.fromString(event.subject)
                            return HandleOutcome.APPLIED
                        }
                    },
                )
            noSourceAnswered(s)
            val before = publishArtefact(s)
            assertEquals(1, live.pollOnce().applied, "before the no-source end")

            s.intake(PAYLOAD).pollOnce()
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
            val after = publishArtefact(s)
            assertEquals(1, live.pollOnce().applied, "after the no-source end")

            assertEquals(listOf(before, after), applied.toList())
            assertEquals(listOf(PAYLOAD_TOPIC), s.closedTopics(), "no close for the uncovered topic")
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 an 'every service' no-source end before every seen source answered closes nothing`(
        image: String,
    ) {
        NoSourceScenario(image, twoEveryServiceTopics()).use { s ->
            val replayId = everyServiceReplayOfTwoTopics(s)
            val intake = s.intake(CatalogueEntry.EVERY_SERVICE)

            s.everyServiceMarker(s.harness.payload, replayId, listOf(TestCatalogue.AUDIT_ENTRY_RECORDED))
            assertEquals(1, intake.pollOnce().applied)
            assertPolicyEndedNoSource(s)
            assertEquals(0L, s.closeRecords(), "submission-svc has not answered")
            assertTrue(s.harness.closed.isEmpty())
            assertTrue(s.told().isEmpty())

            val markers = s.markerRows()
            s.everyServiceMarker(s.harness.submission, replayId, BOTH_TYPES)
            assertEquals(0, intake.pollOnce().applied, "no pending replay")
            assertEquals(0, intake.closeCompleted())
            assertEquals(markers, s.markerRows())
            assertPolicyEndedNoSource(s)
            assertTrue(s.harness.closed.isEmpty())
            assertTrue(s.told().isEmpty())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 an 'every service' no-source end with every seen source answered closes the covered topic`(
        image: String,
    ) {
        NoSourceScenario(image, twoEveryServiceTopics()).use { s ->
            val replayId = everyServiceReplayOfTwoTopics(s)
            val intake = s.intake(CatalogueEntry.EVERY_SERVICE)

            s.everyServiceMarker(s.harness.payload, replayId, BOTH_TYPES)
            assertEquals(1, intake.pollOnce().applied)
            assertEquals(1, s.rows("closed_at is null and completed_at is null"), "still pending")
            assertEquals(0L, s.closeRecords())
            assertTrue(s.harness.closed.isEmpty())
            assertTrue(s.told().isEmpty())

            s.everyServiceMarker(s.harness.submission, replayId, listOf(TestCatalogue.AUDIT_ENTRY_RECORDED))
            assertEquals(1, intake.pollOnce().applied)
            assertPolicyEndedNoSource(s)
            intake.closeCompleted()
            assertEquals(listOf(AUDIT_TOPIC), s.closedTopics(), "the covered topic, once")
            assertEquals(listOf(listOf(AUDIT_TOPIC)), s.told())
            assertEquals(1L, s.closeRecords(), "one record, for the covered topic only")
            assertEquals(1L, s.closeRecords("close-sent:${CatalogueEntry.EVERY_SERVICE}|$AUDIT_TOPIC"))
        }
    }

    /** [TestCatalogue] with a second 'every service' event topic, carried by evidence-svc's platform replay topic. */
    private fun twoEveryServiceTopics(): EventCatalogue {
        val base = TestCatalogue.load()
        val policy =
            CatalogueEntry(
                POLICY_CHANGED,
                POLICY_TOPIC,
                setOf(CatalogueEntry.EVERY_SERVICE),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            )
        val replayTopics =
            base.replayTopics().map {
                if (it.topic == EVERY_REPLAY_TOPIC) it.copy(eventTypes = it.eventTypes + POLICY_CHANGED) else it
            }
        return EventCatalogue(base.entries() + policy, replayTopics, base.requestTopics())
    }

    /**
     * evidence-svc has seen live audit entries from payload-svc and submission-svc, and has requested one
     * 'every service' replay moving the audit and the policy topic.
     */
    private fun everyServiceReplayOfTwoTopics(s: NoSourceScenario): UUID {
        val live =
            s.harness.consumer(
                ConsumerSubscription("evidence-svc", AUDIT_TOPIC, "evidence", trackSources = true),
                s.harness.evidence.boundary,
                object : EventHandler {
                    override fun handle(event: Envelope) = HandleOutcome.APPLIED
                },
            )
        for (kit in listOf(s.harness.payload, s.harness.submission)) {
            kit.inTx(ServiceKit.TENANT) {
                val event = OutboundEvent(TestCatalogue.AUDIT_ENTRY_RECORDED, "{}")
                kit.writer.append(listOf(event), kit.docContext(ServiceKit.TENANT, UUID.randomUUID()))
            }
            s.harness.drain(kit.relay)
        }
        assertEquals(2, live.pollOnce().applied)
        assertEquals(
            2L,
            s.harness.count(
                "select count(*) from evidence.consumer_source_seen where consumer = ? and producer = ?",
                "evidence-svc",
                CatalogueEntry.EVERY_SERVICE,
            ),
            "the seen set holds two sources",
        )
        return s.request(listOf(AUDIT_TOPIC, POLICY_TOPIC), CatalogueEntry.EVERY_SERVICE)
    }

    private fun assertPolicyEndedNoSource(s: NoSourceScenario) {
        assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
        assertEquals(
            listOf(POLICY_TOPIC to setOf(POLICY_CHANGED)),
            s.harness.noSources.map { it.topic to it.missingTypes },
        )
    }

    private fun noSourceAnswered(s: NoSourceScenario): UUID {
        val replayId = s.request(listOf(PAYLOAD_TOPIC, ARTEFACT_TOPIC), PAYLOAD)
        s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY)
        return replayId
    }

    /** One live artefact event of payload-svc, published; returns its document. */
    private fun publishArtefact(s: NoSourceScenario): UUID {
        val kit = s.harness.payload
        val doc = UUID.randomUUID()
        kit.inTx(ServiceKit.TENANT) {
            kit.writer.append(listOf(OutboundEvent(ARTEFACT, "{}")), kit.docContext(ServiceKit.TENANT, doc))
        }
        s.harness.drain(kit.relay)
        return doc
    }

    private companion object {
        const val POLICY_CHANGED = "com.dynokore.gst.platform.PolicyChanged.v1"
        const val POLICY_TOPIC = "gst.platform.policy-changed.v1"
        const val EVERY_REPLAY_TOPIC = "gst.platform.replay-evidence.v1"
        val BOTH_TYPES = listOf(TestCatalogue.AUDIT_ENTRY_RECORDED, POLICY_CHANGED)
    }

    /** Fails the first [failures] closes; notes for every call whether the no-source row was already committed. */
    private class FlakyCloseSink(
        private val s: NoSourceScenario,
        private var failures: Int,
    ) : RebuildRequiredSink {
        val calls = CopyOnWriteArrayList<RebuildRequiredClosed>()
        val rowWasClosed = CopyOnWriteArrayList<Boolean>()

        override fun raise(incident: RebuildRequiredIncident) = Unit

        override fun close(closed: RebuildRequiredClosed) {
            calls += closed
            // read on another connection, so only a committed row is seen
            rowWasClosed += (s.rows("closed_at is not null and completed_at is null") == 1)
            if (failures > 0) {
                failures--
                error("the sink is down")
            }
        }
    }
}
