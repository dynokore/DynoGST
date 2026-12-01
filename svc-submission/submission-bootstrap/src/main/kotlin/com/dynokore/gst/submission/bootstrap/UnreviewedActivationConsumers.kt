package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.events.JacksonUnreviewedActivationDataReader
import com.dynokore.gst.submission.adapters.persistence.JooqPeriodEndReader
import com.dynokore.gst.submission.adapters.persistence.JooqUnreviewedActivationStore
import com.dynokore.gst.submission.application.readiness.PeriodEndReader
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationDataReader
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationLookup
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationRecordedHandler
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationSource
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationStore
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
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The unreviewed pack activations (INV-REQ-952): the store, which is also the source the readiness run reads, the
 * period end reader, the handler of `UnreviewedActivationRecorded`, the [UnreviewedActivationLookup] over the source
 * and one inbox consumer.
 * The consumer refuses to be built when the catalogue does not list the event type on exactly its topic (fail closed).
 * The replay delivery is not wired for this topic.
 */
@Configuration(proxyBeanMethods = false)
class UnreviewedActivationConsumers {
    @Bean
    fun unreviewedActivationStore(
        dsl: DSLContext,
        runner: TransactionRunner,
    ): JooqUnreviewedActivationStore = JooqUnreviewedActivationStore(dsl, runner, Clock.systemUTC())

    @Bean
    fun periodEndReader(
        dsl: DSLContext,
        runner: TransactionRunner,
    ): PeriodEndReader = JooqPeriodEndReader(dsl, runner)

    @Bean
    fun unreviewedActivationDataReader(): UnreviewedActivationDataReader = JacksonUnreviewedActivationDataReader()

    @Bean
    fun unreviewedActivationRecordedHandler(
        reader: UnreviewedActivationDataReader,
        store: UnreviewedActivationStore,
    ): UnreviewedActivationRecordedHandler = UnreviewedActivationRecordedHandler(reader, store)

    @Bean
    fun unreviewedActivationLookup(
        tenants: TenantContext,
        periods: PeriodEndReader,
        source: UnreviewedActivationSource,
    ): UnreviewedActivationLookup = UnreviewedActivationLookup(tenants, periods, source)

    @Bean
    @Suppress("LongParameterList")
    fun unreviewedActivationRecordedConsumer(
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        @Qualifier("unreviewedActivationRecordedHandler") handler: EventHandler,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
    ): JdbcInboxConsumer = consumer(subscription(), catalogue, reader, scope, handler, rebuildRequired, clock)

    /** The bean wiring: [handler] behind the exact-type guard; [subscription] is a seam for tests. */
    @Suppress("LongParameterList")
    internal fun consumer(
        subscription: ConsumerSubscription,
        catalogue: EventCatalogue,
        reader: EventLogReader,
        scope: TenantScope,
        handler: EventHandler,
        rebuildRequired: RebuildRequiredSink,
        clock: Clock,
    ): JdbcInboxConsumer {
        val type = SubmissionEvents.UNREVIEWED_ACTIVATION_RECORDED_TYPE
        val entry = catalogue.find(type)
        check(entry != null && entry.topic == subscription.topic) {
            "the event catalogue does not list $type on ${subscription.topic}"
        }
        return JdbcInboxConsumer(
            subscription,
            catalogue,
            reader,
            scope,
            TenancyJooq.dslContext(OutboxSchema.jooqTables(subscription.schema), scope.tenants, scope.transactions),
            TypeGuardedHandler(type, handler),
            rebuildRequired,
            clock,
        )
    }

    companion object {
        fun subscription(): ConsumerSubscription =
            ConsumerSubscription(
                "submission-svc",
                SubmissionEvents.UNREVIEWED_ACTIVATION_RECORDED_TOPIC,
                "submission",
            )
    }
}
