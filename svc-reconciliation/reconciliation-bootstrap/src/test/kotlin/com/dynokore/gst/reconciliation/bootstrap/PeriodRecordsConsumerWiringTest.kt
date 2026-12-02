package com.dynokore.gst.reconciliation.bootstrap

import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.InboxConsumer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * INV-AC-27451 through the composed service (TPL-18, P109): the context holds the bean `periodRecordsConsumer` and
 * the catalogue entry of `PeriodRecordsChanged`; the look-alike topic is not subscribed.
 */
class PeriodRecordsConsumerWiringTest {
    @Test
    fun `INV-AC-27451 the context holds periodRecordsConsumer and the catalogue entry with its producer`(
        @TempDir dir: Path,
    ) {
        ReconciliationContext.offline(dir).run { context ->
            context.startupFailure shouldBe null
            val beans = context.getBeansOfType(InboxConsumer::class.java)
            beans.containsKey("periodRecordsConsumer") shouldBe true
            val entry =
                context
                    .getBean(EventCatalogue::class.java)
                    .entries()
                    .single { it.topic == "gst.tenancy.period-records-changed.v1" }
            entry.eventType shouldBe "com.dynokore.gst.tenancy.PeriodRecordsChanged.v1"
            entry.producers shouldBe setOf("tenancy-svc")
            entry.isProducedBy("reconciliation-svc") shouldBe false
        }
    }

    @Test
    fun `INV-AC-27451 the look-alike topic is not subscribed or catalogued`(
        @TempDir dir: Path,
    ) {
        val lookAlike = "gst.tenancy.period-record-changed.v1"
        PeriodRecordsConsumerConfiguration.PERIOD_RECORDS_CHANGED.topic shouldBe "gst.tenancy.period-records-changed.v1"
        RunReadModelConsumerConfiguration.SUBSCRIPTIONS.none { it.topic == lookAlike } shouldBe true
        ReconciliationContext.offline(dir).run { context ->
            context.getBean(EventCatalogue::class.java).entries().none { it.topic == lookAlike } shouldBe true
            context.getBean(EventCatalogue::class.java).topic(lookAlike) shouldBe null
        }
    }
}
