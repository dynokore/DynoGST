package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.events.MappingPackActivatedHandler
import com.dynokore.gst.submission.application.compliance.PackActivations
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.nio.file.Path
import java.time.Clock

/**
 * INV-AC-29665: the service built as TPL-18 writes it, over a lazy pool (no database), lists `MappingPackActivated` as
 * a consumed event of rules-svc and wires one inbox consumer for its topic.
 */
class PackActivationConsumerWiringTest {
    private val topic = "gst.rules.mapping-pack-activated.v1"
    private val type = "com.dynokore.gst.rules.MappingPackActivated.v1"
    private val config = PackActivationConsumer()

    private fun withContext(
        dir: Path,
        block: (ApplicationContext) -> Unit,
    ) {
        SubmissionContext.offline(dir).run { block(it) }
    }

    private fun consumer(
        context: ApplicationContext,
        catalogue: EventCatalogue,
    ): JdbcInboxConsumer =
        config.mappingPackActivatedConsumer(
            catalogue,
            context.getBean(EventLogReader::class.java),
            context.getBean(TenantScope::class.java),
            context.getBean("mappingPackActivatedHandler", EventHandler::class.java),
            context.getBean(RebuildRequiredSink::class.java),
            Clock.systemUTC(),
        )

    private fun without(context: ApplicationContext): List<CatalogueEntry> =
        context.getBean(EventCatalogue::class.java).entries().filter { it.eventType != type }

    @Test
    fun `INV-AC-29665 the catalogue lists the event on its topic with producer rules-svc only and no flag`(
        @TempDir dir: Path,
    ) = withContext(dir) { context ->
        SubmissionEvents.MAPPING_PACK_ACTIVATED_TOPIC shouldBe topic
        SubmissionEvents.MAPPING_PACK_ACTIVATED_TYPE shouldBe type
        SubmissionEvents.MAPPING_PACK_ACTIVATED_TOPIC shouldBe MappingPackActivatedHandler.TOPIC
        SubmissionEvents.MAPPING_PACK_ACTIVATED_TYPE shouldBe MappingPackActivatedHandler.EVENT_TYPE
        val catalogue = context.getBean(EventCatalogue::class.java)
        catalogue.entries().filter { it.topic == topic }.map { it.eventType } shouldBe listOf(type)
        val entry = checkNotNull(catalogue.find(type))
        entry.topic shouldBe topic
        entry.producers shouldBe setOf("rules-svc")
        entry.contentTopic shouldBe false
        entry.recordTopic shouldBe false
        entry.retainedWhileResolvable shouldBe false
        SubmissionEvents.consumed.filter { it.eventType == type }.map { it.topic } shouldBe listOf(topic)
        SubmissionEvents.entries.map { it.eventType }.contains(type) shouldBe false
    }

    @Test
    fun `INV-AC-29665 exactly one inbox consumer subscribes to the topic as submission-svc in schema submission`(
        @TempDir dir: Path,
    ) = withContext(dir) { context ->
        context.getBeansOfType(PackActivations::class.java).keys shouldBe setOf("packActivations")
        context.getBean("mappingPackActivatedHandler").shouldBeInstanceOf<EventHandler>() // traced by service-runtime
        val held = JdbcInboxConsumer::class.java.getDeclaredField("subscription").also { it.isAccessible = true }
        val subscriptions =
            context.getBeansOfType(JdbcInboxConsumer::class.java).mapValues {
                held.get(it.value) as ConsumerSubscription
            }
        val onTopic = subscriptions.filterValues { it.topic == topic }
        onTopic.keys shouldBe setOf("mappingPackActivatedConsumer")
        val subscription = onTopic.getValue("mappingPackActivatedConsumer")
        subscription.consumer shouldBe "submission-svc"
        subscription.schema shouldBe "submission"
    }

    @Test
    fun `INV-AC-29665 a catalogue listing the event on another topic or not at all makes the consumer refuse`(
        @TempDir dir: Path,
    ) = withContext(dir) { context ->
        consumer(context, context.getBean(EventCatalogue::class.java)) // the full catalogue builds
        shouldThrow<IllegalStateException> { consumer(context, EventCatalogue(without(context))) }
        val lookAlike =
            CatalogueEntry(
                type,
                "gst.rules.mapping-pack-activated.v2",
                setOf("rules-svc"),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            )
        shouldThrow<IllegalStateException> { consumer(context, EventCatalogue(without(context) + lookAlike)) }
    }
}
