package com.dynokore.platform.outboxandqueue

import java.time.Instant

/**
 * Thrown by an [EventLogReader] when the records a consumer still needs on [topic] have been purged (INV-REQ-1205 b6,
 * INV-Q-3249): its next position, [nextOffset] (committed offset plus one), is at or below the topic's purge
 * [watermark], the highest `log_offset` the purge has removed. Nothing is returned, so the consumer cannot skip
 * silently to the next surviving record; it stops that topic until the recovery path (the producers' replay by scope
 * or a full sync, INV-REQ-1205 b4) has rebuilt its read model and moved its position past the watermark.
 */
class RebuildRequired(
    val topic: String,
    val nextOffset: Long,
    val watermark: Long,
) : RuntimeException("rebuild required on $topic: next offset $nextOffset is at or below purge watermark $watermark")

/** The 'rebuild required' incident of one consumer on one topic (INV-REQ-1205 b6), alertable like staleness. */
data class RebuildRequiredIncident(
    val consumer: String,
    val topic: String,
    val nextOffset: Long,
    val watermark: Long,
    val detectedAt: Instant,
)

/**
 * The close of a 'rebuild required' incident (INV-REQ-1205 b6, INV-Q-3644, INV-AC-3658): the consumer applied the
 * ReplayCompleted marker of [replayId] (on an 'every service' replay topic, a marker from each source it has seen,
 * INV-Q-3669), so the replay that rebuilds [topic] is complete.
 */
data class RebuildRequiredClosed(
    val consumer: String,
    val topic: String,
    val replayId: java.util.UUID,
    val closedAt: Instant,
)

/**
 * The no-source end of a replay for one topic (INV-REQ-1205 b6): [producer]'s ReplayCompleted of [replayId] did not
 * list every type of [topic] that the pair's replay topic carries, so the topic is not rebuilt. [missingTypes] are the
 * carried types the marker did not list; empty when the replay topic carries no type of [topic] at all. The
 * 'rebuild required' incident of [topic] stays open and the topic's unfilled data stays 'unable to determine'.
 */
data class RebuildRequiredNoSource(
    val consumer: String,
    val topic: String,
    val replayId: java.util.UUID,
    val producer: String,
    val missingTypes: Set<String>,
    val endedAt: Instant,
)

/**
 * Where a 'rebuild required' incident goes: the service raises the incident (INV-REQ-1165's alert path). [raise] is
 * called once when a consumer stops a topic, and again only after it has resumed and stopped once more; [close] once
 * per topic of a replay when that replay completes, or, after a no-source end, per covered topic that end records a
 * close for, and only then (at least once: after a crash before it is recorded as sent it is called again, so a
 * receiver accepts a repeat). [noSource] is called once per topic a replay ends no-source for, inside the marker's
 * transaction: when it throws, that transaction rolls back and the marker is delivered again until the consumer's
 * retries are spent ([ConsumerRetryPolicy.maxAttempts], or [ConsumerRetryPolicy.infrastructureGiveUp] for
 * infrastructure failures); the marker is then dead-lettered and the replay stays pending.
 */
fun interface RebuildRequiredSink {
    fun raise(incident: RebuildRequiredIncident)

    fun close(closed: RebuildRequiredClosed) {}

    fun noSource(report: RebuildRequiredNoSource) {}
}
