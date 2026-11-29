package com.dynokore.gst.evidence.bootstrap

import com.dynokore.gst.evidence.adapters.events.RulePackEventsHandler
import com.dynokore.gst.evidence.adapters.persistence.ChainWiring
import com.dynokore.gst.evidence.adapters.persistence.JooqBreachTermsReplica
import com.dynokore.gst.evidence.application.cases.BreachTermsReplica
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The breach terms replica (INV-REQ-1385, INV-AC-29316): its store, the handler of the platform rule pack events and
 * one inbox consumer for each of the two topics. The handler runs in the inbox consumer's transaction, so the replica
 * rows and the inbox row commit together, and a refused event goes to the dead letters of schema `evidence`. Each
 * consumer fails construction when the catalogue lacks the exact type on its topic (fail closed). No replay delivery is
 * wired for these topics.
 */
@Configuration(proxyBeanMethods = false)
class BreachTermsReplicaConfiguration {
    @Bean
    fun breachTermsReplica(dsl: DSLContext): BreachTermsReplica = JooqBreachTermsReplica(dsl)

    @Bean
    fun rulePackEventsHandler(replica: BreachTermsReplica): RulePackEventsHandler = RulePackEventsHandler(replica)

    @Bean
    @Suppress("LongParameterList")
    fun rulePackStagedConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
        dsl: DSLContext,
        @Qualifier("rulePackEventsHandler") handler: EventHandler,
    ): JdbcInboxConsumer {
        requireEntry(catalogue, STAGED_TOPIC, RulePackEventsHandler.STAGED_TYPE)
        return JdbcInboxConsumer(
            STAGED_SUBSCRIPTION,
            catalogue,
            reader,
            scope,
            dsl,
            handler,
            rebuildRequired,
            clock,
        )
    }

    @Bean
    @Suppress("LongParameterList")
    fun rulePackActivatedConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
        dsl: DSLContext,
        @Qualifier("rulePackEventsHandler") handler: EventHandler,
    ): JdbcInboxConsumer {
        requireEntry(catalogue, ACTIVATED_TOPIC, RulePackEventsHandler.ACTIVATED_TYPE)
        return JdbcInboxConsumer(
            ACTIVATED_SUBSCRIPTION,
            catalogue,
            reader,
            scope,
            dsl,
            handler,
            rebuildRequired,
            clock,
        )
    }

    private fun requireEntry(
        catalogue: EventCatalogue,
        topic: String,
        eventType: String,
    ) {
        val entry = catalogue.topic(topic)
        check(entry != null && entry.eventType == eventType) {
            "the event catalogue has no $eventType entry on $topic"
        }
    }

    companion object {
        const val STAGED_TOPIC = "gst.platform.rule-pack-staged.v1"
        const val ACTIVATED_TOPIC = "gst.platform.rule-pack-activated.v1"
        const val PRODUCER = "rules-svc"

        val STAGED_SUBSCRIPTION =
            ConsumerSubscription(LocatorConsumerConfiguration.CONSUMER, STAGED_TOPIC, ChainWiring.SCHEMA)
        val ACTIVATED_SUBSCRIPTION =
            ConsumerSubscription(LocatorConsumerConfiguration.CONSUMER, ACTIVATED_TOPIC, ChainWiring.SCHEMA)
    }
}
