package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.gst.reconciliation.adapters.events.PeriodRecordsChangedHandler
import com.dynokore.gst.reconciliation.adapters.persistence.JooqEntityPeriods
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.InboxConsumer
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The subscription of reconciliation-svc to `PeriodRecordsChanged` of tenancy-svc (INV-T-27456, INV-REQ-1206): the
 * inbox consumer on the inbox, offset and dead-letter tables of schema `reconciliation`, with the handler on the
 * tenant-bound [DSLContext] so the period write, the inbox row and the offset commit together. The topic is
 * catalogued in [ReconciliationEvents.periodRecordsConsumedEntries].
 */
@Configuration(proxyBeanMethods = false)
class PeriodRecordsConsumerConfiguration {
    @Bean
    @Suppress("LongParameterList")
    fun periodRecordsConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
        dsl: DSLContext,
    ): InboxConsumer {
        checkNotNull(
            catalogue.topic(PERIOD_RECORDS_CHANGED.topic),
        ) { "the event catalogue has no entry on ${PERIOD_RECORDS_CHANGED.topic}" }
        return JdbcInboxConsumer(
            PERIOD_RECORDS_CHANGED,
            catalogue,
            reader,
            scope,
            dsl,
            PeriodRecordsChangedHandler(JooqEntityPeriods(dsl, clock)),
            rebuildRequired,
            clock,
        )
    }

    companion object {
        const val PERIOD_RECORDS_CHANGED_TOPIC = "gst.tenancy.period-records-changed.v1"
        val PERIOD_RECORDS_CHANGED =
            ConsumerSubscription(
                RunReadModelConsumerConfiguration.CONSUMER,
                PERIOD_RECORDS_CHANGED_TOPIC,
                RunReadModelConsumerConfiguration.SCHEMA,
            )
    }
}
