package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.events.ReadinessReplaySource
import com.dynokore.gst.submission.adapters.persistence.JooqReadinessReplayReader
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.outboxandqueue.JdbcReplayResponder
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.ReplayStateSource
import com.dynokore.platform.outboxandqueue.TenantScope
import org.jooq.DSLContext
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.time.Clock

/**
 * The producer side of the replay protocol of submission-svc (INV-AC-29141, INV-REQ-1205 behavior 4): the platform
 * responder over the request topics the catalogue lists for submission-svc, every [ReplayStateSource] bean and the
 * service's shared outbox writer bean (Transactional Outbox: one writer per service), with [ReplayResponderDriver] as
 * the loop `EventLoops` runs. The sources are taken through a provider so that a service without a source still
 * answers, with an empty sourced list: the consumer then ends no-source and never takes a topic as rebuilt.
 */
@Configuration(proxyBeanMethods = false)
class ReplayResponderConfiguration {
    @Bean
    fun readinessReplaySource(dsl: DSLContext): ReadinessReplaySource =
        ReadinessReplaySource(JooqReadinessReplayReader(dsl), JsonMapper.builder().build())

    @Bean
    @Suppress("LongParameterList")
    fun replayResponder(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        dsl: DSLContext,
        writer: JdbcOutboxWriter,
        sources: ObjectProvider<ReplayStateSource>,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
    ): JdbcReplayResponder =
        JdbcReplayResponder(
            SubmissionEvents.SERVICE,
            SCHEMA,
            catalogue,
            reader,
            scope,
            dsl,
            writer,
            sources.orderedStream().toList(),
            rebuildRequired,
            clock,
        )

    @Bean
    fun replayResponderDriver(responder: JdbcReplayResponder): ReplayResponderDriver =
        ReplayResponderDriver(responder::runOnce)

    private companion object {
        const val SCHEMA = "submission"
    }
}
