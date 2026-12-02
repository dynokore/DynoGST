package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.events.AccessPointRouteChangedHandler
import com.dynokore.gst.payload.adapters.persistence.JooqEntityConnections
import com.dynokore.gst.payload.application.apcheck.EntityConnections
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.TenantContext
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The subscription of payload-svc to `AccessPointRouteChanged` and the replica of the entity-to-connection lists it
 * fills. The consumer name stays `payload-svc`: the offset is keyed by (consumer, topic). The replay route of the
 * type is declared in [SubmissionTypeDecidedConsumerConfiguration.replayDelivery].
 */
@Configuration(proxyBeanMethods = false)
class AccessPointRouteChangedConsumerConfiguration {
    /** One bean, also the port [EntityConnections] the pre-issuance check reads. */
    @Bean
    fun entityConnections(
        dsl: DSLContext,
        tenants: TenantContext,
    ): JooqEntityConnections = JooqEntityConnections(dsl) { tenants.current().value }

    @Bean
    @Suppress("LongParameterList")
    fun accessPointRouteChangedConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
        dsl: DSLContext,
        connections: JooqEntityConnections,
    ): JdbcInboxConsumer =
        JdbcInboxConsumer(
            ConsumerSubscription(CONSUMER, TOPIC, SCHEMA),
            catalogue,
            reader,
            scope,
            dsl,
            AccessPointRouteChangedHandler(connections),
            rebuildRequired,
            clock,
        )

    companion object {
        const val CONSUMER = "payload-svc"
        const val TOPIC = "gst.transport.access-point-route-changed.v1"
        const val TYPE = "com.dynokore.gst.transport.AccessPointRouteChanged.v1"
        const val SCHEMA = "payload"
    }
}
