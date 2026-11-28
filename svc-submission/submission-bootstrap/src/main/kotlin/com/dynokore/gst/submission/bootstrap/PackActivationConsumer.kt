package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.events.MappingPackActivatedHandler
import com.dynokore.gst.submission.adapters.persistence.JooqPackActivations
import com.dynokore.gst.submission.application.compliance.PackActivations
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.OutboxSchema
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancyjooq.TenancyJooq
import com.dynokore.platform.tenancykernel.TenantContext
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The consumer of `MappingPackActivated` (INV-AC-29665): the jOOQ pack activation history (INV-REQ-980), the handler
 * and one `JdbcInboxConsumer` the event loop polls, the way [PriorEvidenceImportedConsumer] declares its own. The
 * consumer refuses to be built when the catalogue does not list the event on exactly this topic (fail closed).
 */
@Configuration(proxyBeanMethods = false)
class PackActivationConsumer {
    @Bean
    fun packActivations(dsl: DSLContext): PackActivations = JooqPackActivations(dsl)

    @Bean
    fun mappingPackActivatedHandler(
        tenants: TenantContext,
        activations: PackActivations,
    ): MappingPackActivatedHandler = MappingPackActivatedHandler(tenants, activations)

    @Bean
    @Suppress("LongParameterList")
    fun mappingPackActivatedConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        @Qualifier("mappingPackActivatedHandler") handler: EventHandler,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
    ): JdbcInboxConsumer {
        val subscription = subscription()
        val entry = catalogue.find(SubmissionEvents.MAPPING_PACK_ACTIVATED_TYPE)
        check(entry != null && entry.topic == SubmissionEvents.MAPPING_PACK_ACTIVATED_TOPIC) {
            "the event catalogue does not list ${SubmissionEvents.MAPPING_PACK_ACTIVATED_TYPE} on " +
                SubmissionEvents.MAPPING_PACK_ACTIVATED_TOPIC
        }
        return JdbcInboxConsumer(
            subscription,
            catalogue,
            reader,
            scope,
            TenancyJooq.dslContext(OutboxSchema.jooqTables(subscription.schema), scope.tenants, scope.transactions),
            handler,
            rebuildRequired,
            clock,
        )
    }

    companion object {
        private const val CONSUMER = "submission-svc"
        private const val SCHEMA = "submission"

        /** Not a bean (see [ExtensionConsumerConfiguration.subscription]). */
        fun subscription(): ConsumerSubscription =
            ConsumerSubscription(CONSUMER, SubmissionEvents.MAPPING_PACK_ACTIVATED_TOPIC, SCHEMA)
    }
}
