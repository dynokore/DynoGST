package com.dynokore.platform.outboxandqueue

import java.util.UUID

/**
 * Told by a replay intake that a replay of [consumer] has completed (INV-Q-9047 A): the consumer applied the
 * ReplayCompleted marker(s) that complete [replayId], and the 'rebuild required' incident of each of [topics] was
 * closed. It is called once per completed replay, after the marker's transaction has committed. A listener that throws
 * does not undo the completion; the intake logs the exception and does not call the listener again for that replay.
 *
 * A pair whose replay ends no-source (INV-REQ-1205 b6) tells only the topics it covered and has no other catalogue
 * producer, after their closes were sent, and only when, with the ending marker applied, the pair had every answer
 * its completion needs (INV-Q-3669). It is not called when there is no such topic or an answer is missing; an
 * uncovered topic is never told. After a pair of a replay with several addressees ended no-source, no other pair tells
 * a topic that pair's producer produces.
 */
fun interface ReplayCompletionListener {
    fun onReplayCompleted(
        replayId: UUID,
        consumer: String,
        topics: List<String>,
    )
}
