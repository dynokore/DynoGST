package com.dynokore.platform.outboxandqueue

import com.dynokore.platform.tenancykernel.SqlIdentifier
import org.jooq.DSLContext
import org.jooq.Select
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

/**
 * The consumer's intake of one replay topic, `gst.<producer>.replay-<consumer>.v1` or, for an 'every service' pair,
 * `gst.platform.replay-<consumer>.v1` (INV-REQ-1205 b4; rulings INV-Q-3601, INV-Q-3625). It is an ordinary consumer of
 * that topic, which only this consumer's roles may read: each replayed event is applied through the consumer's own
 * inbox, `docsequence` rule, handler and transaction ([JdbcInboxConsumer]), under the consumer name its live
 * subscriptions to that producer use, so a state it already holds, or a newer one, is STALE.
 *
 * The `ReplayCompleted` marker never reaches [handler]: in the marker's transaction the intake records it and, when it
 * completes the pending replay it answers (from the pair's producer; on an 'every service' topic, once a marker for
 * the replay has been applied from each source the consumer has seen there and on that producer's live topics, owner
 * ruling INV-Q-3669), marks the pair's replay complete. A replay addressed to several producers under one replay id
 * (owner ruling INV-Q-3788 A) completes per pair, on each producer's own intake, and its incidents close only once
 * every addressee has completed or ended no-source. A marker for no pending replay is applied and changes nothing.
 * After each poll the intake closes the 'rebuild required' incident of each topic of every completed replay through
 * [sink] (INV-Q-3644, INV-AC-3658), and records that it did so; it then tells [listener], if any, once per replay
 * (INV-Q-9047 A). A listener that throws is logged and not called again for that replay.
 *
 * Coverage (INV-REQ-1205 b6): the pair judges each moved topic that has [producer] among its catalogue producers, and
 * covers it only when the replay topic carries at least one of its types and the marker lists every one it carries.
 * The first judged marker (a named pair: [producer]'s; 'every service': any) that does not cover a topic ends the
 * pair's replay no-source: its row gets `closed_at` and keeps `completed_at` null. In the marker's transaction the
 * intake writes an ERROR line and calls [RebuildRequiredSink.noSource] once per uncovered topic. Only when, with
 * the ending marker applied, the pair also has every answer its completion needs (for 'every service' a marker from
 * every source in its seen set; INV-Q-3669), it records, in `consumer_replay_marker`, the close of each covered topic
 * whose only catalogue producer is [producer] (`close-pending:<producer>|<topic>`); otherwise no close is ever
 * recorded for the pair and its topics stay open. [closeCompleted] sends the recorded closes after that transaction
 * has committed, at least once, then marks them `close-sent:` and tells [listener] (a transactional outbox in the
 * consumer's own database, so the receiver accepts a repeated close). An uncovered topic is never closed or told. A
 * completed sibling of the replay does not wait for a no-source pair, and closes and tells no topic that pair's
 * producer produces.
 *
 * @param subscription the replay topic's subscription; [ConsumerSubscription.consumer] is the consumer name of the
 *   live subscriptions to [producer].
 * @param catalogue the topics catalogue; record-topic types are taken from it (INV-Q-3809).
 * @param producer the pair's catalogue producer value (a service name or 'every service').
 * @param listener told once per completed replay, after its incidents are closed; none by default.
 */
class JdbcReplayIntake
    @JvmOverloads
    @Suppress("LongParameterList") // constructor injection under CS-05; INV-Q-4629 (CS-50)
    constructor(
        subscription: ConsumerSubscription,
        catalogue: EventCatalogue,
        private val producer: String,
        reader: EventLogReader,
        private val scope: TenantScope,
        private val dsl: DSLContext,
        handler: EventHandler,
        private val sink: RebuildRequiredSink,
        private val clock: Clock = Clock.systemUTC(),
        private val listener: ReplayCompletionListener? = null,
    ) : InboxConsumer {
        private val consumer = subscription.consumer
        private val s = SqlIdentifier.require(subscription.schema, "schema")
        private val replays: Table<*> = DSL.table(DSL.name(s, OutboxSchema.CONSUMER_REPLAY))
        private val markers: Table<*> = DSL.table(DSL.name(s, OutboxSchema.CONSUMER_REPLAY_MARKER))
        private val seen: Table<*> = DSL.table(DSL.name(s, OutboxSchema.CONSUMER_SOURCE_SEEN))
        private val json = ReplayJson()
        private val coverage = TopicCoverage(catalogue, producer, subscription.topic)
        private val closeRecords = CloseRecords(dsl, replays, markers, subscription.consumer, producer)
        private val inbox =
            JdbcInboxConsumer(
                subscription.copy(trackSources = producer == CatalogueEntry.EVERY_SERVICE),
                catalogue,
                reader,
                scope,
                dsl,
                MarkerAwareHandler(handler),
                sink,
                clock,
            )

        override fun pollOnce(): PollResult {
            val result = inbox.pollOnce()
            closeCompleted()
            return result
        }

        /**
         * Closes the incidents of completed replays not yet closed, then sends the recorded closes of the pair's
         * no-source ends not yet recorded as sent (each at least once). Returns the number of replays handled.
         */
        fun closeCompleted(): Int {
            val done = completedReplays()
            for ((replayId, topics) in done) {
                val now = clock.instant()
                topics.forEach { sink.close(RebuildRequiredClosed(consumer, it, replayId, now)) }
                scope.platformTransaction {
                    dsl
                        .update(replays)
                        .set(CLOSED_AT, now.atOffset(ZoneOffset.UTC))
                        .where(REPLAY_ID.eq(replayId).and(CONSUMER.eq(consumer)).and(CLOSED_AT.isNull))
                        .execute()
                }
                if (topics.isNotEmpty()) notifyListener(replayId, topics)
            }
            return done.size + sendRecordedCloses()
        }

        /**
         * The covered closes of the pair's no-source ends (INV-REQ-1205 b6): every one is sent before any is marked
         * sent, so a sink that throws, or a stop in between, leaves them pending. The listener is told by the run that
         * marks them.
         */
        private fun sendRecordedCloses(): Int {
            val pending = scope.platformTransaction { closeRecords.pending() }
            for ((replayId, topics) in pending) {
                val now = clock.instant()
                topics.forEach { sink.close(RebuildRequiredClosed(consumer, it, replayId, now)) }
                val marked = scope.platformTransaction { topics.filter { closeRecords.markSent(replayId, it) } }
                if (marked.isNotEmpty()) notifyListener(replayId, marked)
            }
            return pending.size
        }

        private fun notifyListener(
            replayId: UUID,
            topics: List<String>,
        ) {
            try {
                listener?.onReplayCompleted(replayId, consumer, topics)
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                LOG.error("replay completion listener failed for replay {} of {}", replayId, consumer, e)
            }
        }

        /** The completed replays whose incidents are not yet closed: id and the topics to close and tell. */
        private fun completedReplays(): List<Pair<UUID, List<String>>> =
            scope.platformTransaction {
                val r = replays.`as`("r")
                dsl
                    .select(replayId("r"), TOPICS)
                    .from(r)
                    .where(
                        CONSUMER
                            .eq(consumer)
                            .and(PRODUCER.eq(producer))
                            .and(COMPLETED_AT.isNotNull)
                            .and(CLOSED_AT.isNull)
                            .and(DSL.notExists(openSibling())),
                    ).fetch()
                    .map { it.get(replayId("r")) to closable(it.get(replayId("r")), it.get(TOPICS).toList()) }
            }

        /**
         * A row of the replay of row `r` that is neither completed nor ended: a replay addressed to several producers
         * closes once every addressee has completed (INV-Q-3788 A) or ended no-source (closed, never completed;
         * INV-REQ-1205 b6).
         */
        private fun openSibling(): Select<*> =
            DSL
                .selectOne()
                .from(replays.`as`("o"))
                .where(
                    replayId("o")
                        .eq(replayId("r"))
                        .and(
                            DSL
                                .field(DSL.name("o", "consumer"), SQLDataType.CLOB)
                                .eq(DSL.field(DSL.name("r", "consumer"), SQLDataType.CLOB)),
                        ).and(DSL.field(DSL.name("o", "completed_at"), SQLDataType.TIMESTAMPWITHTIMEZONE).isNull)
                        .and(DSL.field(DSL.name("o", "closed_at"), SQLDataType.TIMESTAMPWITHTIMEZONE).isNull),
                )

        /**
         * [topics] without those a no-source pair of [replayId] produces: no per-topic coverage is stored, so such a
         * topic stays open (INV-REQ-1205 b6).
         */
        private fun closable(
            replayId: UUID,
            topics: List<String>,
        ): List<String> {
            val noSource =
                dsl
                    .select(PRODUCER)
                    .from(replays)
                    .where(
                        REPLAY_ID
                            .eq(replayId)
                            .and(CONSUMER.eq(consumer))
                            .and(CLOSED_AT.isNotNull)
                            .and(COMPLETED_AT.isNull),
                    ).fetch(PRODUCER)
                    .toSet()
            return topics.filter { topic -> coverage.producersOf(topic).none { it in noSource } }
        }

        private inner class MarkerAwareHandler(
            private val delegate: EventHandler,
        ) : EventHandler {
            override fun handle(event: Envelope): HandleOutcome =
                if (event.type ==
                    ReplayProtocol.REPLAY_COMPLETED
                ) {
                    recordMarker(event)
                } else {
                    delegate.handle(event)
                }

            override fun handle(
                event: Envelope,
                record: LogRecord,
            ): HandleOutcome =
                if (event.type ==
                    ReplayProtocol.REPLAY_COMPLETED
                ) {
                    recordMarker(event)
                } else {
                    delegate.handle(event, record)
                }

            private fun recordMarker(event: Envelope): HandleOutcome {
                val replayId = json.readCompleted(event.dataJson)
                val listed = json.readSourcedEventTypes(event.dataJson)
                // The marker is recorded in a platform-bound transaction of its own, whatever tenant the event is
                // published under (owner ruling on INV-T-5306, keeping the earlier behaviour).
                val pending =
                    scope.platformTransaction {
                        val moved = lockPending(replayId)
                        if (moved != null) apply(replayId, event.source, moved, listed)
                        moved != null
                    }
                return if (pending) HandleOutcome.APPLIED else HandleOutcome.IGNORED
            }

            /** The marker from [source] on the locked pending replay: a no-source end, or one more answer. */
            private fun apply(
                replayId: UUID,
                source: String,
                moved: List<String>,
                listed: Set<String>,
            ) {
                dsl
                    .insertInto(markers, REPLAY_ID, SOURCE)
                    .values(
                        DSL.`val`(replayId, SQLDataType.UUID),
                        DSL.`val`(source, SQLDataType.CLOB),
                    ).onConflictDoNothing()
                    .execute()
                val judged = if (answers(source)) coverage.judged(moved) else emptyList()
                val missing = coverage.uncovered(judged, listed)
                if (missing.isNotEmpty()) {
                    endNoSource(replayId, judged, missing)
                } else if (complete(replayId)) {
                    dsl
                        .update(replays)
                        .set(COMPLETED_AT, clock.instant().atOffset(ZoneOffset.UTC))
                        .where(REPLAY_ID.eq(replayId).and(CONSUMER.eq(consumer)).and(PRODUCER.eq(producer)))
                        .execute()
                }
            }

            /** Whether a marker from [source] speaks for the pair: its producer's, or any on 'every service'. */
            private fun answers(source: String): Boolean =
                producer == CatalogueEntry.EVERY_SERVICE || source == "/gst/$producer"

            /**
             * Ends this pair's replay no-source: closes its row without completing it, records the closes to send, if
             * any, and reports each uncovered topic. All of it is in the marker's transaction, so a failed report is
             * repeated with the redelivered marker.
             */
            private fun endNoSource(
                replayId: UUID,
                judged: List<String>,
                missing: Map<String, Set<String>>,
            ) {
                val now = clock.instant()
                dsl
                    .update(replays)
                    .set(CLOSED_AT, now.atOffset(ZoneOffset.UTC))
                    .where(REPLAY_ID.eq(replayId).and(CONSUMER.eq(consumer)).and(PRODUCER.eq(producer)))
                    .execute()
                // A covered topic closes only with every answer a completion needs, the ending marker included
                // (INV-Q-3669); every earlier marker covered all judged topics, or it would have ended the pair.
                if (complete(replayId)) {
                    judged
                        .filter { it !in missing && coverage.producersOf(it) == setOf(producer) }
                        .forEach { closeRecords.add(replayId, it) }
                }
                missing.forEach { (topic, types) ->
                    LOG.error(
                        "replay {} of {} from {} ends no-source on {}: no state source for {}; its incident stays open",
                        replayId,
                        consumer,
                        producer,
                        topic,
                        types,
                    )
                    sink.noSource(RebuildRequiredNoSource(consumer, topic, replayId, producer, types, now))
                }
            }

            /** Locks the pending replay [replayId] of this pair and returns its moved topics; null when none. */
            private fun lockPending(replayId: UUID): List<String>? =
                dsl
                    .select(TOPICS)
                    .from(replays)
                    .where(
                        REPLAY_ID
                            .eq(
                                replayId,
                            ).and(CONSUMER.eq(consumer))
                            .and(PRODUCER.eq(producer))
                            .and(COMPLETED_AT.isNull)
                            .and(CLOSED_AT.isNull),
                    ).forUpdate()
                    .fetchOne()
                    ?.get(TOPICS)
                    ?.toList()

            /**
             * A named pair completes on its producer's marker; an 'every service' pair once every source seen has
             * answered (INV-Q-3669).
             */
            private fun complete(replayId: UUID): Boolean {
                val markers = markerSources(replayId)
                if (producer != CatalogueEntry.EVERY_SERVICE) return "/gst/$producer" in markers
                return seenSources().all { it in markers }
            }

            private fun markerSources(replayId: UUID): Set<String> =
                dsl
                    .select(SOURCE)
                    .from(markers)
                    .where(REPLAY_ID.eq(replayId))
                    .fetch(SOURCE)
                    .toSet()

            private fun seenSources(): Set<String> =
                dsl
                    .select(SOURCE)
                    .from(seen)
                    .where(CONSUMER.eq(consumer).and(PRODUCER.eq(CatalogueEntry.EVERY_SERVICE)))
                    .fetch(SOURCE)
                    .toSet()
        }

        private companion object {
            val LOG: Logger = LoggerFactory.getLogger(JdbcReplayIntake::class.java)
            val REPLAY_ID = DSL.field(DSL.name("replay_id"), SQLDataType.UUID)
            val CONSUMER = DSL.field(DSL.name("consumer"), SQLDataType.CLOB)
            val PRODUCER = DSL.field(DSL.name("producer"), SQLDataType.CLOB)
            val SOURCE = DSL.field(DSL.name("source"), SQLDataType.CLOB)
            val TOPICS = DSL.field(DSL.name("topics"), SQLDataType.CLOB.array())
            val COMPLETED_AT = DSL.field(DSL.name("completed_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
            val CLOSED_AT = DSL.field(DSL.name("closed_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)

            fun replayId(alias: String) = DSL.field(DSL.name(alias, "replay_id"), SQLDataType.UUID)
        }
    }

/** Which moved topics a pair judges, and what its producer's marker must list to cover one (INV-REQ-1205 b6). */
private class TopicCoverage(
    catalogue: EventCatalogue,
    private val producer: String,
    replayTopic: String,
) {
    private val entries = catalogue.entries().groupBy { it.topic }
    private val carried =
        catalogue.replayTopicNamed(replayTopic)?.eventTypes.orEmpty() - ReplayProtocol.REPLAY_COMPLETED

    /** The catalogue producers of [topic]. */
    fun producersOf(topic: String): Set<String> =
        entries[topic]
            .orEmpty()
            .flatMap { it.producers }
            .toSet()

    /** Those of [topics] that have the pair's producer among their catalogue producers. */
    fun judged(topics: List<String>): List<String> = topics.filter { producer in producersOf(it) }

    /**
     * The topics of [judged] that [listed] does not cover, each with its missing types. A topic of which the replay
     * topic carries no type is never covered (its missing types are empty).
     */
    fun uncovered(
        judged: List<String>,
        listed: Set<String>,
    ): Map<String, Set<String>> =
        judged
            .mapNotNull { topic ->
                val needed =
                    entries[topic]
                        .orEmpty()
                        .map { it.eventType }
                        .filter { it in carried }
                        .toSet()
                if (needed.isNotEmpty() && listed.containsAll(needed)) null else topic to needed - listed
            }.toMap()
}

/**
 * The closes a no-source end owes, kept as rows of `consumer_replay_marker` (replay id, and
 * `close-pending:<producer>|<topic>`, later `close-sent:...`). No CloudEvents source (`/gst/...`) has that form, so a
 * close record never counts as a producer's marker. Every call runs in the caller's platform transaction.
 */
private class CloseRecords(
    private val dsl: DSLContext,
    private val replays: Table<*>,
    private val markers: Table<*>,
    private val consumer: String,
    private val producer: String,
) {
    private val pendingPrefix = "$PENDING$producer|"

    fun add(
        replayId: UUID,
        topic: String,
    ) {
        dsl
            .insertInto(markers, REPLAY_ID, SOURCE)
            .values(
                DSL.`val`(replayId, SQLDataType.UUID),
                DSL.`val`(pendingPrefix + topic, SQLDataType.CLOB),
            ).execute()
    }

    /**
     * The pending records of this pair, whatever its row's `closed_at` and its siblings' state: replay id and topics.
     */
    fun pending(): List<Pair<UUID, List<String>>> {
        val ownReplays =
            dsl
                .select(REPLAY_ID)
                .from(replays)
                .where(CONSUMER.eq(consumer).and(PRODUCER.eq(producer)))
        return dsl
            .select(REPLAY_ID, SOURCE)
            .from(markers)
            .where(SOURCE.startsWith(pendingPrefix).and(REPLAY_ID.`in`(ownReplays)))
            .orderBy(REPLAY_ID, SOURCE)
            .fetch()
            .groupBy({ it.get(REPLAY_ID) }, { it.get(SOURCE).removePrefix(pendingPrefix) })
            .toList()
    }

    /** Marks the close of [topic] sent; false when it was no longer pending (another run marked it). */
    fun markSent(
        replayId: UUID,
        topic: String,
    ): Boolean =
        dsl
            .update(markers)
            .set(SOURCE, "$SENT$producer|$topic")
            .where(REPLAY_ID.eq(replayId).and(SOURCE.eq(pendingPrefix + topic)))
            .execute() == 1

    private companion object {
        const val PENDING = "close-pending:"
        const val SENT = "close-sent:"
        val REPLAY_ID = DSL.field(DSL.name("replay_id"), SQLDataType.UUID)
        val CONSUMER = DSL.field(DSL.name("consumer"), SQLDataType.CLOB)
        val PRODUCER = DSL.field(DSL.name("producer"), SQLDataType.CLOB)
        val SOURCE = DSL.field(DSL.name("source"), SQLDataType.CLOB)
    }
}
