package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.SubmissionDb
import com.dynokore.gst.submission.adapters.events.ReadinessReplaySource
import com.dynokore.gst.submission.application.readiness.ReadinessChangedFacts
import com.dynokore.gst.submission.application.readiness.ReadinessChangedPublication
import com.dynokore.gst.submission.application.readiness.ReadinessSnapshot
import com.dynokore.gst.submission.domain.gate.CheckVerdict
import com.dynokore.gst.submission.domain.ordering.LifecycleState
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.InboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.ReplayJson
import com.dynokore.platform.outboxandqueue.ReplayMode
import com.dynokore.platform.outboxandqueue.ReplayRequest
import com.dynokore.platform.outboxandqueue.ReplayScope
import com.dynokore.platform.outboxandqueue.ReplayStateSource
import com.dynokore.platform.outboxandqueue.TopicsYamlCatalogue
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * INV-AC-29141 end to end: a ReplayRequested record on the request topic of console-bff goes through the driver bean
 * `EventLoops` runs, the platform responder and the service's own replay source, and the replay topic of the outbox
 * holds the states and the ReplayCompleted marker. Only the event-log read is a list in memory.
 */
class ReplayResponderEndToEndTest {
    private val envelopes = EnvelopeJson()
    private val replayJson = ReplayJson()
    private val mapper = JsonMapper.builder().build()

    private class Log : EventLogReader {
        private val records = mutableListOf<LogRecord>()

        fun add(envelopeJson: String) {
            records += LogRecord(OFFSETS.incrementAndGet(), envelopeJson)
        }

        fun lastOffset(): Long = records.maxOf { it.offset }

        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> =
            if (topic == REQUEST_TOPIC) records.filter { it.offset > afterOffset }.take(limit) else emptyList()

        private companion object {
            // the offset row of submission-svc on the request topic is platform-scoped and the database is shared
            val OFFSETS = AtomicLong(System.currentTimeMillis() * 1000)
        }
    }

    private class Env(
        val context: AssertableApplicationContext,
        val log: Log,
    ) {
        val driver: InboxConsumer =
            context.getBeansOfType(InboxConsumer::class.java).values.single { it is ReplayResponderDriver }
    }

    private data class Written(
        val type: String,
        val tenant: String,
        val data: String,
    )

    private fun run(
        dir: Path,
        removedBeans: List<String> = emptyList(),
        block: (Env) -> Unit,
    ) {
        val log = Log()
        SubmissionContext
            .online(dir)
            .withBean(EventLogReader::class.java, { log })
            .withBean(
                BeanDefinitionRegistryPostProcessor::class.java,
                { BeanDefinitionRegistryPostProcessor { r -> removedBeans.forEach(r::removeBeanDefinition) } },
            ).run { context ->
                context.startupFailure?.let { throw it }
                block(Env(context, log))
            }
    }

    private fun request(
        replayId: UUID,
        producer: String,
        scope: ReplayScope?,
    ): String =
        envelopes.write(
            Envelope(
                id = EventId("req-$replayId"),
                source = "/gst/console-bff",
                type = "com.dynokore.gst.platform.ReplayRequested.v1",
                subject = "replay/$replayId",
                time = Instant.parse("2026-11-29T10:00:00Z"),
                tenant = TenantId.PLATFORM,
                entity = EntityRef.PLATFORM,
                docUuid = null,
                transactionDate = null,
                docSequence = null,
                instanceId = "console-bff-0",
                correlation = CorrelationId("corr-$replayId"),
                causation = CausationId("cause-$replayId"),
                dataJson =
                    replayJson.writeRequest(
                        ReplayRequest(
                            replayId,
                            producer,
                            if (scope == null) ReplayMode.FULL_SYNC else ReplayMode.SCOPE,
                            scope,
                        ),
                    ),
            ),
        )

    private fun execute(sql: String) {
        SubmissionDb.superuser().use { c -> c.createStatement().use { it.execute(sql) } }
    }

    /** Seeds the stored readiness signals of [tenant], runs [block] and removes them again. */
    private fun withSignals(
        vararg tenants: UUID,
        block: () -> Unit,
    ) {
        try {
            tenants.forEach { tenant ->
                execute(
                    "insert into submission.readiness_signal values " +
                        "('$tenant', 'E1', 'P1', 'NOT_READY', 2, '{\"BLOCKED\":1,\"QUEUED\":1}'::jsonb, " +
                        "timestamptz '2026-11-21 08:00:00+00'), " +
                        "('$tenant', 'E2', 'P1', 'READY', 0, '{\"ACKNOWLEDGED\":3}'::jsonb, " +
                        "timestamptz '2026-11-21 09:00:00+00')",
                )
            }
            block()
        } finally {
            val ids = tenants.joinToString(",") { "'$it'" }
            execute("delete from submission.readiness_signal where tenant_id in ($ids)")
        }
    }

    /** The data the live publication would carry for the two signals [withSignals] seeds. */
    private fun liveData(): List<JsonNode> =
        listOf(
            ReadinessChangedFacts(
                "E1",
                "P1",
                ReadinessSnapshot(
                    CheckVerdict.NOT_READY,
                    2,
                    mapOf(LifecycleState.BLOCKED to 1, LifecycleState.QUEUED to 1),
                ),
                "live",
            ),
            ReadinessChangedFacts(
                "E2",
                "P1",
                ReadinessSnapshot(CheckVerdict.READY, 0, mapOf(LifecycleState.ACKNOWLEDGED to 3)),
                "live",
            ),
        ).map { mapper.readTree(ReadinessChangedPublication.data(it)) }

    /** What the responder wrote to the replay topic for [replayId], read as the superuser (RLS hides it otherwise). */
    private fun written(replayId: UUID): List<Written> =
        SubmissionDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select type, tenant_id::text, data::text from submission.outbox " +
                        "where topic = ? and correlation_id = ? order by seq",
                ).use { st ->
                    st.setString(1, REPLAY_TOPIC)
                    st.setString(2, "replay:$replayId")
                    st.executeQuery().use { rs ->
                        generateSequence {
                            if (rs.next()) Written(rs.getString(1), rs.getString(2), rs.getString(3)) else null
                        }.toList()
                    }
                }
        }

    /** Every outbox row of [replayId], whatever its topic. */
    private fun writtenAnywhere(replayId: UUID): Long =
        count("select count(*) from submission.outbox where correlation_id = ?", "replay:$replayId")

    private fun inboxRows(replayId: UUID): Long =
        count(
            "select count(*) from submission.inbox where consumer = 'submission-svc' and event_id = ?",
            "req-$replayId",
        )

    private fun count(
        sql: String,
        arg: String,
    ): Long =
        SubmissionDb.superuser().use { c ->
            c.prepareStatement(sql).use { st ->
                st.setString(1, arg)
                st.executeQuery().use {
                    it.next()
                    it.getLong(1)
                }
            }
        }

    private fun nextOffset(): Long =
        count(
            "select next_offset from submission.consumer_offset where consumer = 'submission-svc' and topic = ?",
            REQUEST_TOPIC,
        )

    @Test
    fun `INV-AC-29141 the catalogue holds exactly the pair of console-bff, each equal to its row of the pinned file`(
        @TempDir dir: Path,
    ) {
        val file =
            checkNotNull(javaClass.classLoader.getResourceAsStream("gst/contracts/event-log/topics.yaml"))
                .use { it.readBytes().toString(Charsets.UTF_8) }
        val rows = TopicsYamlCatalogue.parse(file)
        SubmissionContext.offline(dir).run { context ->
            context.startupFailure?.let { throw it }
            val catalogue = context.getBean(EventCatalogue::class.java)
            catalogue.replayTopics().toList() shouldBe listOf(rows.replayTopics().single { it.topic == REPLAY_TOPIC })
            catalogue.requestTopics().toList() shouldBe
                listOf(rows.requestTopics().single { it.topic == REQUEST_TOPIC })
            catalogue.requestTopicsReadBy("submission-svc").map { it.topic } shouldBe listOf(REQUEST_TOPIC)
            val replay = catalogue.replayTopics().single()
            replay.producer shouldBe "submission-svc"
            replay.subscriber shouldBe "console-bff"
        }
    }

    @Test
    fun `INV-AC-29141 the context holds the readiness source and a driver over the shared outbox writer`(
        @TempDir dir: Path,
    ) {
        SubmissionContext.offline(dir).run { context ->
            context.startupFailure?.let { throw it }
            context
                .getBeansOfType(ReplayStateSource::class.java)
                .values
                .single()
                .shouldBeInstanceOf<ReadinessReplaySource>()
            context.getBeansOfType(ReplayResponderDriver::class.java).size shouldBe 1
            context.getBeanNamesForType(com.dynokore.platform.outboxandqueue.OutboxWriter::class.java).size shouldBe 1
        }
    }

    @Test
    fun `INV-AC-29141 a request for submission-svc yields the states of its scope and then one ReplayCompleted`(
        @TempDir dir: Path,
    ) {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        withSignals(a, b) {
            run(dir) { env ->
                val replayId = UUID.randomUUID()
                env.log.add(request(replayId, "submission-svc", ReplayScope.Tenant(TenantId(a))))

                env.driver.pollOnce().applied shouldBe 1

                val rows = written(replayId)
                rows.map { it.type } shouldBe listOf(READINESS_TYPE, READINESS_TYPE, COMPLETED_TYPE)
                rows.dropLast(1).map { it.tenant } shouldBe listOf(a.toString(), a.toString())
                rows.dropLast(1).map { mapper.readTree(it.data) } shouldBe liveData()
                val marker = mapper.readTree(rows.last().data)
                marker.get("replayId").asString() shouldBe replayId.toString()
                marker.get("eventsReplayed").asInt() shouldBe 2
                replayJson.readSourcedEventTypes(rows.last().data).toList() shouldBe listOf(READINESS_TYPE)
                writtenAnywhere(replayId) shouldBe 3L
                inboxRows(replayId) shouldBe 1L
                (nextOffset() > env.log.lastOffset()) shouldBe true
            }
        }
    }

    @Test
    fun `INV-AC-29141 a full sync lists the stored states of every tenant before its marker`(
        @TempDir dir: Path,
    ) {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        withSignals(a, b) {
            run(dir) { env ->
                val replayId = UUID.randomUUID()
                env.log.add(request(replayId, "submission-svc", null))

                env.driver.pollOnce().applied shouldBe 1

                val rows = written(replayId)
                rows.last().type shouldBe COMPLETED_TYPE
                rows.dropLast(1).map { it.type }.toSet() shouldBe setOf(READINESS_TYPE)
                rows.dropLast(1).map { it.tenant } shouldContainAll listOf(a.toString(), b.toString())
                rows.dropLast(1).count { it.tenant == a.toString() } shouldBe 2
                rows.dropLast(1).count { it.tenant == b.toString() } shouldBe 2
            }
        }
    }

    @Test
    fun `INV-AC-29141 a request for another producer yields nothing and is acknowledged`(
        @TempDir dir: Path,
    ) {
        val a = UUID.randomUUID()
        withSignals(a) {
            run(dir) { env ->
                val other = UUID.randomUUID()
                val lookAlike = UUID.randomUUID()
                env.log.add(request(other, "tenancy-svc", ReplayScope.Tenant(TenantId(a))))
                env.log.add(request(lookAlike, "submission-svc-x", ReplayScope.Tenant(TenantId(a))))

                env.driver.pollOnce().applied shouldBe 0

                listOf(other, lookAlike).forEach {
                    writtenAnywhere(it) shouldBe 0L
                    inboxRows(it) shouldBe 1L
                }
                (nextOffset() > env.log.lastOffset()) shouldBe true
            }
        }
    }

    @Test
    fun `INV-AC-29141 a repeat of an answered request yields nothing`(
        @TempDir dir: Path,
    ) {
        val a = UUID.randomUUID()
        withSignals(a) {
            run(dir) { env ->
                val replayId = UUID.randomUUID()
                val record = request(replayId, "submission-svc", ReplayScope.Tenant(TenantId(a)))
                env.log.add(record)
                env.driver.pollOnce().applied shouldBe 1
                val before = written(replayId)

                env.driver.pollOnce().applied shouldBe 0
                // the same event again at a later offset: the inbox row refuses it
                env.log.add(record)
                env.driver.pollOnce().applied shouldBe 0

                written(replayId) shouldBe before
                writtenAnywhere(replayId) shouldBe before.size.toLong()
                (nextOffset() > env.log.lastOffset()) shouldBe true
            }
        }
    }

    @Test
    fun `INV-AC-29141 without the source bean the marker lists no sourced type and no state is written`(
        @TempDir dir: Path,
    ) {
        val a = UUID.randomUUID()
        withSignals(a) {
            run(dir, removedBeans = listOf("readinessReplaySource")) { env ->
                val replayId = UUID.randomUUID()
                env.log.add(request(replayId, "submission-svc", ReplayScope.Tenant(TenantId(a))))

                env.driver.pollOnce().applied shouldBe 1

                val rows = written(replayId)
                rows.map { it.type } shouldBe listOf(COMPLETED_TYPE)
                replayJson.readSourcedEventTypes(rows.single().data).toList() shouldBe emptyList<String>()
                mapper.readTree(rows.single().data).has("sourcedEventTypes") shouldBe true
                mapper.readTree(rows.single().data).get("eventsReplayed").asInt() shouldBe 0
            }
        }
    }

    @Test
    fun `INV-AC-29141 a failure of the responder run is rethrown by the driver`() {
        val failure = IllegalStateException("run failed")
        val thrown = runCatching { ReplayResponderDriver { throw failure }.pollOnce() }.exceptionOrNull()
        (thrown === failure) shouldBe true
    }

    private companion object {
        const val REQUEST_TOPIC = "gst.console-bff.replay-requested.v1"
        const val REPLAY_TOPIC = "gst.submission.replay-console-bff.v1"
        const val READINESS_TYPE = "com.dynokore.gst.submission.ReadinessChanged.v1"
        const val COMPLETED_TYPE = "com.dynokore.gst.platform.ReplayCompleted.v1"
    }
}
