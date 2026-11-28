package com.dynokore.platform.outboxandqueue

import com.dynokore.platform.tenancykernel.TenantId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A replay of a topic with no state source ends no-source and is never completed (INV-REQ-1205 b6; INV-T-29181,
 * INV-AC-29177), on PostgreSQL 17 and 18. `evidence-svc` asks one or more producers of the catalogue excerpt:
 * payload-svc (replay topic: PayloadReady, EvidenceArtefactRecorded), canonical-svc (CanonicalVersionCreated) and
 * rules-svc (EvidenceArtefactRecorded only, so never RulePackStaged).
 */
@Tag("integration")
class ReplayNoSourceIT {
    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 the marker lists the sorted sourced types of the replay topic, also when none`(image: String) {
        NoSourceScenario(image).use { s ->
            s.request(listOf(ARTEFACT_TOPIC), PAYLOAD, RULES)
            // out of order, with a type the replay topic does not carry and one for ReplayCompleted itself
            s.answer(
                PAYLOAD,
                ARTEFACT,
                TestCatalogue.CANONICAL_VERSION_CREATED,
                ReplayProtocol.REPLAY_COMPLETED,
                TestCatalogue.PAYLOAD_READY,
            )
            s.answer(RULES)
            assertEquals(
                listOf(TestCatalogue.PAYLOAD_READY, ARTEFACT),
                s.listedBy("eventlog.gst_payload_replay_evidence_v1"),
            )
            assertEquals(emptyList<String>(), s.listedBy("eventlog.gst_rules_replay_evidence_v1"))
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 an uncovered topic ends the pair no-source with one report and one ERROR line`(image: String) {
        NoSourceScenario(image).use { s ->
            val replayId = s.request(listOf(PAYLOAD_TOPIC, ARTEFACT_TOPIC), PAYLOAD)
            s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY)
            val intake = s.intake(PAYLOAD)
            val errors = errorLines { assertEquals(1, intake.pollOnce().applied, "the marker") }
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"), "the no-source status")
            assertNull(s.pending(PAYLOAD))
            val report = s.harness.noSources.single()
            assertEquals(
                listOf<Any>("evidence-svc", ARTEFACT_TOPIC, replayId, PAYLOAD, setOf(ARTEFACT)),
                listOf(report.consumer, report.topic, report.replayId, report.producer, report.missingTypes),
            )
            assertEquals(1, errors.size, errors.toString())
            assertTrue(listOf(ARTEFACT_TOPIC, "$replayId", "evidence-svc", PAYLOAD).all { it in errors.single() })
            assertEquals(listOf(PAYLOAD_TOPIC), s.closedTopics(), "the covered single-producer topic closes")
            assertEquals(listOf(listOf(PAYLOAD_TOPIC)), s.told())

            // a later marker that covers everything changes nothing on the closed pair
            val markers = s.markerRows()
            s.marker(PAYLOAD, replayId, listOf(TestCatalogue.PAYLOAD_READY, ARTEFACT))
            assertEquals(0, intake.pollOnce().applied, "no pending replay")
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
            assertEquals(markers, s.markerRows())
            assertEquals(1, s.harness.noSources.size)
            assertEquals(listOf(PAYLOAD_TOPIC), s.closedTopics())
            assertEquals(1, s.told().size)
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a marker without sourcedEventTypes lists nothing and ends the pair no-source`(image: String) {
        NoSourceScenario(image).use { s ->
            val replayId = s.request(listOf(PAYLOAD_TOPIC, ARTEFACT_TOPIC), PAYLOAD)
            s.marker(PAYLOAD, replayId, null)
            s.intake(PAYLOAD).pollOnce()
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
            assertEquals(
                mapOf(PAYLOAD_TOPIC to setOf(TestCatalogue.PAYLOAD_READY), ARTEFACT_TOPIC to setOf(ARTEFACT)),
                s.harness.noSources.associate { it.topic to it.missingTypes },
            )
            assertTrue(s.harness.closed.isEmpty())
            assertTrue(s.told().isEmpty(), "no call when no topic is covered")
            assertEquals(0L, s.closeRecords())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 every type sourced and no state completes with eventsReplayed 0 and no close record`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            s.request(listOf(PAYLOAD_TOPIC, ARTEFACT_TOPIC), PAYLOAD)
            assertEquals(listOf(0L), s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY, ARTEFACT))
            s.intake(PAYLOAD).pollOnce()
            assertEquals(1, s.rows("completed_at is not null and closed_at is not null"))
            assertTrue(s.harness.noSources.isEmpty())
            assertEquals(listOf(ARTEFACT_TOPIC, PAYLOAD_TOPIC).sorted(), s.closedTopics().sorted())
            assertEquals(1, s.told().size)
            assertEquals(0L, s.closeRecords())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a topic of which the replay topic carries no type is never covered`(image: String) {
        NoSourceScenario(image).use { s ->
            s.request(listOf(RULES_TOPIC), RULES)
            s.answer(RULES, ARTEFACT, "com.dynokore.gst.rules.RulePackStaged.v1")
            s.intake(RULES).pollOnce()
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
            val report = s.harness.noSources.single()
            assertEquals(RULES_TOPIC to emptySet<String>(), report.topic to report.missingTypes)
            assertTrue(s.harness.closed.isEmpty())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 two addressees with topics of their own, all sourced, complete and close as before`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            val replayId = s.request(listOf(PAYLOAD_TOPIC, CANONICAL_TOPIC), PAYLOAD, CANONICAL)
            s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY)
            s.answer(CANONICAL, TestCatalogue.CANONICAL_VERSION_CREATED)
            val payload = s.intake(PAYLOAD)
            val canonical = s.intake(CANONICAL)
            payload.pollOnce()
            assertTrue(s.harness.closed.isEmpty(), "waits for canonical-svc")
            canonical.pollOnce()
            payload.pollOnce()
            assertTrue(s.harness.noSources.isEmpty(), "a pair judges only the topics its producer produces")
            val both = listOf(CANONICAL_TOPIC, PAYLOAD_TOPIC).sorted()
            assertEquals(both, s.closedTopics().sorted())
            assertEquals(listOf(both), s.told().map { it.sorted() })
            assertEquals(2, s.rows("completed_at is not null and closed_at is not null and replay_id = '$replayId'"))
            assertEquals(0L, s.closeRecords())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 no pair closes or tells a topic a no-source addressee produces`(image: String) {
        for (noSourceFirst in listOf(true, false)) {
            NoSourceScenario(image).use { s ->
                s.request(listOf(ARTEFACT_TOPIC, PAYLOAD_TOPIC, RULES_TOPIC), PAYLOAD, RULES)
                s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY, ARTEFACT)
                // rules-svc covers the shared topic and not its own
                s.answer(RULES, ARTEFACT)
                val payload = s.intake(PAYLOAD)
                val rules = s.intake(RULES)
                if (noSourceFirst) {
                    rules.pollOnce()
                } else {
                    payload.pollOnce()
                    assertTrue(s.harness.closed.isEmpty(), "waits while rules-svc is neither completed nor ended")
                    rules.pollOnce()
                }
                assertEquals(1, s.rows("closed_at is not null and completed_at is null"), "this pair's row only")
                payload.pollOnce()
                rules.pollOnce()
                assertEquals(listOf(PAYLOAD_TOPIC), s.closedTopics(), "no-source first: $noSourceFirst")
                assertEquals(listOf(listOf(PAYLOAD_TOPIC)), s.told())
                assertEquals(listOf(RULES_TOPIC), s.harness.noSources.map { it.topic })
                assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
                assertEquals(1, s.rows("closed_at is not null and completed_at is not null"))
            }
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a completed sibling with no topic left is closed with no sink and no listener call`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            s.request(listOf(ARTEFACT_TOPIC), PAYLOAD, RULES)
            s.answer(PAYLOAD, ARTEFACT)
            s.answer(RULES)
            s.intake(RULES).pollOnce()
            s.intake(PAYLOAD).pollOnce()
            assertEquals(2, s.rows("closed_at is not null"))
            assertEquals(1, s.rows("completed_at is not null"))
            assertTrue(s.harness.closed.isEmpty())
            assertTrue(s.told().isEmpty())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 an 'every service' pair ends at the first applied marker that does not cover a topic`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            val every = CatalogueEntry.EVERY_SERVICE
            val replayId = s.request(listOf(AUDIT_TOPIC), every)
            // canonical-svc was never seen on the consumer's live topics; its marker is applied all the same
            s.everyServiceMarker(s.harness.canonical, replayId, emptyList())
            val intake = s.intake(every)
            intake.pollOnce()
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
            assertEquals(listOf(AUDIT_TOPIC to every), s.harness.noSources.map { it.topic to it.producer })
            s.everyServiceMarker(s.harness.payload, replayId, listOf(TestCatalogue.AUDIT_ENTRY_RECORDED))
            assertEquals(0, intake.pollOnce().applied)
            assertTrue(s.harness.closed.isEmpty())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 a failed no-source report rolls the end back and the redelivered marker repeats it`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            s.request(listOf(PAYLOAD_TOPIC, ARTEFACT_TOPIC), PAYLOAD)
            s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY)
            s.failNextReport = true
            val intake = s.intake(PAYLOAD)
            // the inbox schedules the marker again and rethrows
            assertThrows(IllegalStateException::class.java) { intake.pollOnce() }
            assertEquals(1, s.rows("closed_at is null and completed_at is null"), "still pending")
            assertEquals(0L, s.closeRecords())
            assertTrue(s.harness.closed.isEmpty())
            Thread.sleep(REDELIVERY_WAIT_MS)
            intake.pollOnce()
            assertEquals(2, s.reportAttempts.size, "reported again")
            assertEquals(1, s.rows("closed_at is not null and completed_at is null"))
            assertEquals(listOf(PAYLOAD_TOPIC), s.closedTopics())
        }
    }

    @ParameterizedTest(name = "{displayName}[{0}]")
    @ValueSource(strings = ["postgres:17", "postgres:18"])
    fun `INV-AC-29177 the retry query is true for every topic of the newest replay with a no-source row`(
        image: String,
    ) {
        NoSourceScenario(image).use { s ->
            assertFalse(s.endedNoSource(PAYLOAD_TOPIC), "no replay yet")
            s.request(listOf(PAYLOAD_TOPIC, ARTEFACT_TOPIC), PAYLOAD)
            assertFalse(s.endedNoSource(PAYLOAD_TOPIC), "pending")
            s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY)
            val intake = s.intake(PAYLOAD)
            intake.pollOnce()
            assertTrue(s.endedNoSource(ARTEFACT_TOPIC))
            assertTrue(s.endedNoSource(PAYLOAD_TOPIC), "also a covered topic of that replay")
            assertFalse(s.endedNoSource(CANONICAL_TOPIC), "never moved")

            s.request(listOf(PAYLOAD_TOPIC), PAYLOAD)
            assertFalse(s.endedNoSource(PAYLOAD_TOPIC), "the newest replay of that topic is pending")
            s.answer(PAYLOAD, TestCatalogue.PAYLOAD_READY, ARTEFACT)
            intake.pollOnce()
            assertFalse(s.endedNoSource(PAYLOAD_TOPIC), "the newest replay of that topic completed")
            assertTrue(s.endedNoSource(ARTEFACT_TOPIC), "its newest replay is still the no-source one")
        }
    }

    @Test
    fun `INV-AC-29177 sourcedEventTypes is read strictly and its absence lists nothing`() {
        val json = ReplayJson()
        assertEquals(emptySet<String>(), json.readSourcedEventTypes("""{"replayId":"x"}"""))
        assertEquals(setOf("a", "b"), json.readSourcedEventTypes("""{"sourcedEventTypes":["a","b"]}"""))
        listOf("\"a\"", "null", "{}", "[1]", "[\"\"]", "[null]", "[[\"a\"]]").forEach {
            assertThrows(
                ContractViolation::class.java,
                { json.readSourcedEventTypes("""{"sourcedEventTypes":$it}""") },
            ) {
                it
            }
        }
    }

    /** The ERROR lines slf4j-simple writes to standard error while [block] runs, on the intake's logger. */
    private fun errorLines(block: () -> Unit): List<String> {
        val original = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true))
        try {
            block()
        } finally {
            System.setErr(original)
        }
        val text = captured.toString()
        original.print(text)
        return text.lines().filter { " ERROR " in it && "JdbcReplayIntake" in it }
    }

    private companion object {
        const val REDELIVERY_WAIT_MS = 100L
    }
}

internal const val PAYLOAD = "payload-svc"
internal const val RULES = "rules-svc"
internal const val CANONICAL = "canonical-svc"
internal const val ARTEFACT = "com.dynokore.gst.platform.EvidenceArtefactRecorded.v1"
internal const val ARTEFACT_TOPIC = "gst.platform.evidence-artefact-recorded.v1"
internal const val PAYLOAD_TOPIC = "gst.payload.payload-ready.v1"
internal const val CANONICAL_TOPIC = "gst.canonical.canonical-version-created.v1"
internal const val RULES_TOPIC = "gst.rules.rule-pack-staged.v1"
internal const val AUDIT_TOPIC = "gst.platform.audit-entry-recorded.v1"

/** `evidence-svc` as the consumer of replays, with the three producers of [ReplayNoSourceIT]. */
internal class NoSourceScenario(
    image: String,
    catalogue: EventCatalogue = TestCatalogue.load(),
) : AutoCloseable {
    val harness = OutboxHarness(image, catalogue = catalogue)
    private val evidence = harness.evidence
    private val clock = Clock.systemUTC()
    private val kits: Map<String, ServiceKit>

    init {
        harness.fixture.createService("rules")
        val rules = ServiceKit(harness, "rules", RULES, harness.catalogue)
        kits = mapOf(PAYLOAD to harness.payload, CANONICAL to harness.canonical, RULES to rules)
    }

    private val replay = JdbcConsumerReplay("evidence", evidence.dsl, harness.reader, evidence.writer, clock)
    private val toldTopics = CopyOnWriteArrayList<List<String>>()
    val listener = ReplayCompletionListener { _, _, topics -> toldTopics += topics }
    var failNextReport = false
    val reportAttempts = CopyOnWriteArrayList<RebuildRequiredNoSource>()
    private val sink =
        object : RebuildRequiredSink {
            override fun raise(incident: RebuildRequiredIncident) = harness.rebuildSink.raise(incident)

            override fun close(closed: RebuildRequiredClosed) = harness.rebuildSink.close(closed)

            override fun noSource(report: RebuildRequiredNoSource) {
                reportAttempts += report
                if (failNextReport) {
                    failNextReport = false
                    error("the incident system is down")
                }
                harness.rebuildSink.noSource(report)
            }
        }

    /** One request moving [topics] to each of [producers] under one replay id, published. */
    fun request(
        topics: List<String>,
        vararg producers: String,
    ): UUID {
        val replayId = UUID.randomUUID()
        val scope = ReplayScope.Tenant(TenantId(ServiceKit.TENANT))
        val requests = producers.map { ReplayRequest(replayId, it, ReplayMode.SCOPE, scope) }
        evidence.inPlatformTx {
            replay.request("evidence-svc", topics, requests, CorrelationId("c-$replayId"), CausationId("o-$replayId"))
        }
        harness.drain(evidence.relay)
        return replayId
    }

    /** [producer]'s responder with empty state sources of [types]; the events each answer replayed. */
    fun answer(
        producer: String,
        vararg types: String,
    ): List<Long> {
        val kit = kits.getValue(producer)
        val responder =
            JdbcReplayResponder(
                producer,
                kit.schema,
                harness.catalogue,
                harness.reader,
                kit.scope,
                kit.dsl,
                kit.writer,
                emptySources(*types),
                harness.rebuildSink,
            )
        val answers = responder.runOnce()
        harness.drain(kit.relay)
        return answers.map { it.eventsReplayed }
    }

    /** A hand-written marker of [producer]; [listed] `null` leaves `sourcedEventTypes` out. */
    fun marker(
        producer: String,
        replayId: UUID,
        listed: List<String>?,
    ) = write(kits.getValue(producer), "gst.${producer.removeSuffix("-svc")}.replay-evidence.v1", replayId, listed)

    fun everyServiceMarker(
        kit: ServiceKit,
        replayId: UUID,
        listed: List<String>,
    ) = write(kit, "gst.platform.replay-evidence.v1", replayId, listed)

    private fun write(
        kit: ServiceKit,
        topic: String,
        replayId: UUID,
        listed: List<String>?,
    ) {
        val correlation = CorrelationId("m-${UUID.randomUUID()}")
        val causation = CausationId("m-${UUID.randomUUID()}")
        kit.inPlatformTx {
            if (listed == null) {
                kit.writer.appendCompleted(topic, replayId, 0, correlation, causation)
            } else {
                kit.writer.appendCompleted(topic, replayId, 0, listed, correlation, causation)
            }
        }
        harness.drain(kit.relay)
    }

    /** The `sourcedEventTypes` of the one marker in the replay topic table [logTable], in the order written. */
    fun listedBy(logTable: String): List<String> {
        val marker = harness.wire(logTable).single { it.get("type").asString() == ReplayProtocol.REPLAY_COMPLETED }
        return marker
            .get("data")
            .get("sourcedEventTypes")
            .values()
            .map { it.asString() }
    }

    /** evidence-svc's intake of the ([producer], evidence-svc) replay topic, on its own replay-topic login. */
    fun intake(
        producer: String,
        rebuildSink: RebuildRequiredSink = sink,
        completion: ReplayCompletionListener = listener,
    ): JdbcReplayIntake {
        val prefix = if (producer == CatalogueEntry.EVERY_SERVICE) "platform" else producer.removeSuffix("-svc")
        val retry = ConsumerRetryPolicy(initialDelay = Duration.ofMillis(1), maxDelay = Duration.ofMillis(1))
        return JdbcReplayIntake(
            ConsumerSubscription("evidence-svc", "gst.$prefix.replay-evidence.v1", "evidence", retry = retry),
            harness.catalogue,
            producer,
            harness.readerFor(harness.fixture.replayLogin("evidence-svc")),
            evidence.scope,
            evidence.dsl,
            object : EventHandler {
                override fun handle(event: Envelope) = HandleOutcome.APPLIED
            },
            rebuildSink,
            clock,
            completion,
        )
    }

    fun pending(producer: String): PendingReplay? = evidence.inPlatformTx { replay.pending("evidence-svc", producer) }

    fun endedNoSource(topic: String): Boolean =
        evidence.inPlatformTx { replay.newestEndedNoSource("evidence-svc", topic) }

    fun rows(condition: String): Int =
        harness.count("select count(*) from evidence.consumer_replay where $condition").toInt()

    fun markerRows(): Long = harness.count("select count(*) from evidence.consumer_replay_marker")

    fun closeRecords(prefix: String = "close-"): Long =
        harness.count("select count(*) from evidence.consumer_replay_marker where starts_with(source, ?)", prefix)

    fun closedTopics(): List<String> = harness.closed.map { it.topic }

    fun told(): List<List<String>> = toldTopics.toList()

    override fun close() = harness.close()
}
