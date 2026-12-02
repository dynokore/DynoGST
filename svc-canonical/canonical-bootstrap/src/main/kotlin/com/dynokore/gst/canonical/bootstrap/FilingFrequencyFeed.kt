package com.dynokore.gst.canonical.bootstrap

import com.dynokore.gst.canonical.adapters.events.FilingFrequencyChange
import com.dynokore.gst.canonical.adapters.events.FilingFrequencyChangedReader
import com.dynokore.gst.canonical.adapters.persistence.JooqPreparedReassignments
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.HandleOutcome
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.OffsetDateTime

/** The write side of the prepared reassignments: one row per call, prepared at the given time. */
fun interface PreparedReassignmentSink {
    fun prepare(
        change: FilingFrequencyChange,
        preparedAt: OffsetDateTime,
    )
}

/**
 * INV-REQ-706: the subscription of canonical-svc to `FilingFrequencyChanged` as one inbox consumer. The handler runs in
 * the consumer's tenant transaction and holds one prepared reassignment per event (the inbox of the consumer handles a
 * repeated event id once). It writes no document row and stages no outbox row. A malformed event is a contract
 * violation (dead letter).
 */
@Configuration(proxyBeanMethods = false)
class FilingFrequencyFeed {
    @Bean
    fun filingFrequencyHandler(
        dsl: DSLContext,
        clock: Clock,
    ): EventHandler =
        FilingFrequencyHandler(
            FilingFrequencyChangedReader(),
            PreparedReassignmentSink { change, at -> JooqPreparedReassignments(dsl).prepare(change, at) },
            clock,
        )

    @Bean
    @Suppress("LongParameterList")
    fun filingFrequencyConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
        dsl: DSLContext,
        filingFrequencyHandler: EventHandler,
    ): JdbcInboxConsumer =
        JdbcInboxConsumer(
            ConsumerSubscription(CONSUMER, TOPIC, SCHEMA),
            catalogue,
            reader,
            scope,
            dsl,
            filingFrequencyHandler,
            rebuildRequired,
            clock,
        )

    companion object {
        const val CONSUMER = "canonical-svc-filing-frequency"
        const val TOPIC = "gst.tenancy.filing-frequency-changed.v1"
        const val EVENT_TYPE = "com.dynokore.gst.tenancy.FilingFrequencyChanged.v1"
        const val SCHEMA = "canonical"
    }
}

/** Reads the change and prepares it with exactly one store call; a malformed event reaches no store call. */
class FilingFrequencyHandler(
    private val reader: FilingFrequencyChangedReader,
    private val store: PreparedReassignmentSink,
    private val clock: Clock,
) : EventHandler {
    override fun handle(event: Envelope): HandleOutcome {
        store.prepare(reader.read(event.dataJson, event.tenant), OffsetDateTime.now(clock))
        return HandleOutcome.APPLIED
    }
}
