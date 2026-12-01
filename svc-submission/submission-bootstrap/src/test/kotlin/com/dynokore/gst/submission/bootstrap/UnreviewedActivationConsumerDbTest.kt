package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.persistence.jooq.tables.ObligationRegisterEntry
import com.dynokore.gst.submission.application.completeness.FeedControlStates
import com.dynokore.gst.submission.application.period.PeriodRecord
import com.dynokore.gst.submission.application.period.PeriodRecordStore
import com.dynokore.gst.submission.application.readiness.PeriodEndReader
import com.dynokore.gst.submission.application.readiness.ReadinessRunResult
import com.dynokore.gst.submission.application.readiness.RunReadiness
import com.dynokore.gst.submission.application.readiness.UnreviewedActivation
import com.dynokore.gst.submission.application.readiness.UnreviewedActivationSource
import com.dynokore.gst.submission.application.startdate.ObligationStartDates
import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.CausationId
import com.dynokore.platform.outboxandqueue.ConsumerSubscription
import com.dynokore.platform.outboxandqueue.CorrelationId
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EnvelopeJson
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.EventHandler
import com.dynokore.platform.outboxandqueue.EventId
import com.dynokore.platform.outboxandqueue.EventLogReader
import com.dynokore.platform.outboxandqueue.JdbcInboxConsumer
import com.dynokore.platform.outboxandqueue.LogRecord
import com.dynokore.platform.outboxandqueue.PollResult
import com.dynokore.platform.outboxandqueue.RebuildRequiredSink
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import com.dynokore.gst.submission.adapters.persistence.jooq.tables.UnreviewedActivation as UnreviewedActivationTable

/**
 * `UnreviewedActivationRecorded` from delivery to the readiness run against a real database (INV-AC-1044, INV-REQ-952):
 * the real handler, store and `RunReadiness` beans of the bootstrap context, with the consumer wired as the bean wires
 * it over a fixed list of records. The recording by rules-svc is proved in svc-rules, so the test feeds the payload.
 * Type and topic are written as literals, so a changed constant fails here.
 */
class UnreviewedActivationConsumerDbTest {
    private val type = "com.dynokore.gst.rules.UnreviewedActivationRecorded.v1"
    private val topic = "gst.rules.unreviewed-activation-recorded.v1"

    private class ListReader(
        val records: MutableList<LogRecord> = mutableListOf(),
    ) : EventLogReader {
        override fun read(
            topic: String,
            afterOffset: Long,
            limit: Int,
        ): List<LogRecord> = records.filter { it.offset > afterOffset }.take(limit)
    }

    private inner class Kit(
        val context: ApplicationContext,
    ) {
        val tenants: TenantContext = context.getBean(TenantContext::class.java)
        val runner: TransactionRunner = context.getBean(TransactionRunner::class.java)
        val dsl: DSLContext = context.getBean(DSLContext::class.java)
        val scope: TenantScope = context.getBean(TenantScope::class.java)
        val catalogue: EventCatalogue = context.getBean(EventCatalogue::class.java)
        val a: UUID = UUID.randomUUID()
        val b: UUID = UUID.randomUUID()
        val entity = "E-${UUID.randomUUID()}".take(14)
        val period = "P-${UUID.randomUUID()}".take(14)
        private val name = "t26302-" + UUID.randomUUID()
        private val reader = ListReader()
        private var offset = 0L

        private fun consumer(): JdbcInboxConsumer =
            UnreviewedActivationConsumers().consumer(
                ConsumerSubscription(name, topic, "submission"),
                catalogue,
                reader,
                scope,
                context.getBean("unreviewedActivationRecordedHandler", EventHandler::class.java),
                RebuildRequiredSink { },
                Clock.systemUTC(),
            )

        fun envelope(
            tenant: UUID,
            data: String,
            eventType: String = type,
        ) = Envelope(
            id = EventId(UUID.randomUUID().toString()),
            source = "/gst/rules-svc",
            type = eventType,
            subject = "scenario",
            time = Instant.parse("2026-11-20T08:00:00Z"),
            tenant = TenantId(tenant),
            entity = EntityRef("E-001"),
            docUuid = null,
            transactionDate = null,
            docSequence = null,
            instanceId = "rules-svc-0",
            correlation = CorrelationId("corr-1"),
            causation = CausationId("cause-1"),
            dataJson = data,
        )

        fun deliver(e: Envelope): PollResult {
            reader.records += LogRecord(++offset, EnvelopeJson().write(e))
            return consumer().pollOnce()
        }

        fun <T> asTenant(
            tenant: UUID,
            block: () -> T,
        ): T = tenants.bind(TenantId(tenant), "svc:submission-svc") { runner.inTransaction(block) }

        /** The stored rows the readiness run of [tenant] needs for a determined verdict: one queued document. */
        fun givenPeriod(
            tenant: UUID,
            periodRef: String = period,
            end: String = "2026-12-31",
        ) = asTenant(tenant) {
            val id = TenantId(tenant)
            context.getBean(ObligationStartDates::class.java).record(id, entity, day("2026-01-01"), day("2026-01-01"))
            context.getBean(PeriodRecordStore::class.java).replace(
                id,
                entity,
                1,
                listOf(PeriodRecord(periodRef, day("2026-10-01"), day(end))),
            )
            context
                .getBean(FeedControlStates::class.java)
                .record(id, "FEED-1", entity, periodRef, "CONTROL-1", false, 1)
            val e = ObligationRegisterEntry.OBLIGATION_REGISTER_ENTRY
            dsl
                .insertInto(e)
                .set(e.TENANT_ID, tenant)
                .set(e.DOC_UUID, UUID.randomUUID().toString())
                .set(e.ENTITY_REF, entity)
                .set(e.PERIOD_REF, periodRef)
                .set(e.DUE_DATE, day("2027-01-31"))
                .set(e.IN_SCOPE, true)
                .set(e.KIND, "INVOICE")
                .set(e.TRANSACTION_DATE, day("2026-10-05"))
                .execute()
        }

        fun run(
            tenant: UUID,
            periodRef: String = period,
        ): ReadinessRunResult.Determined =
            asTenant(tenant) { context.getBean(RunReadiness::class.java).run(entity, periodRef, "U1") }
                .shouldBeInstanceOf<ReadinessRunResult.Determined>()

        fun rows(tenant: UUID): List<String> =
            asTenant(tenant) {
                val t = UnreviewedActivationTable.UNREVIEWED_ACTIVATION
                dsl.selectFrom(t).fetch().map { "${it.tenantId}|${it.packType}|${it.packVersion}|${it.effectiveFrom}" }
            }
    }

    private fun day(text: String): LocalDate = LocalDate.parse(text)

    private fun data(
        tenant: UUID,
        effectiveFrom: String = "2026-12-31",
        packVersion: String = "2026.2",
    ) = """{"tenantId":"$tenant","packType":"scenario","packVersion":"$packVersion",""" +
        """"effectiveFrom":"$effectiveFrom","reviewed":false}"""

    private fun run(
        dir: Path,
        block: Kit.() -> Unit,
    ) {
        SubmissionContext.online(dir).run { context -> Kit(context).block() }
    }

    @Test
    fun `INV-AC-1044 two deliveries of one event leave one row and the next readiness run lists the activation`(
        @TempDir dir: Path,
    ) = run(dir) {
        givenPeriod(a)
        val before = run(a)
        before.unreviewedActivations shouldBe emptyList()

        val event = envelope(a, data(a))
        deliver(event).applied shouldBe 1
        val again = deliver(event)
        again.applied shouldBe 0
        again.deadLettered shouldBe 0

        rows(a) shouldBe listOf("$a|scenario|2026.2|2026-12-31")
        val after = run(a)
        after.unreviewedActivations shouldBe listOf(UnreviewedActivation("scenario", "2026.2", day("2026-12-31")))
        after.verdict shouldBe before.verdict
        after.result shouldBe before.result
    }

    @Test
    fun `INV-AC-1044 the same activation under a new event id is ignored and adds no row`(
        @TempDir dir: Path,
    ) = run(dir) {
        deliver(envelope(a, data(a))).applied shouldBe 1
        val repeat = deliver(envelope(a, data(a, effectiveFrom = "2027-01-01")))
        repeat.deadLettered shouldBe 0
        repeat.applied shouldBe 0
        rows(a) shouldBe listOf("$a|scenario|2026.2|2026-12-31")
    }

    @Test
    fun `INV-AC-1044 the run of another tenant and of a period that ends before the effective date lists none`(
        @TempDir dir: Path,
    ) = run(dir) {
        val earlier = "P-early-${UUID.randomUUID()}".take(14)
        givenPeriod(b)
        deliver(envelope(a, data(a))).applied shouldBe 1
        run(b).unreviewedActivations shouldBe emptyList()
        givenPeriod(a, periodRef = earlier, end = "2026-12-30")
        run(a, earlier).unreviewedActivations shouldBe emptyList()
    }

    @Test
    fun `INV-AC-1044 the source asked for another tenant than the bound one answers nothing`(
        @TempDir dir: Path,
    ) = run(dir) {
        deliver(envelope(a, data(a))).applied shouldBe 1
        val source = context.getBean(UnreviewedActivationSource::class.java)
        asTenant(a) { source.upTo(TenantId(a), day("2027-01-01")) }.size shouldBe 1
        asTenant(a) { source.upTo(TenantId(b), day("2027-01-01")) } shouldBe emptyList()
        asTenant(b) { source.upTo(TenantId(a), day("2027-01-01")) } shouldBe emptyList()
    }

    @Test
    fun `INV-AC-1044 row level security hides the rows of one tenant from the runtime role bound to another`(
        @TempDir dir: Path,
    ) = run(dir) {
        deliver(envelope(a, data(a))).applied shouldBe 1
        rows(a).size shouldBe 1
        rows(b) shouldBe emptyList()
    }

    @Test
    fun `INV-AC-1044 the runtime role can neither update nor delete a recorded activation`(
        @TempDir dir: Path,
    ) = run(dir) {
        deliver(envelope(a, data(a))).applied shouldBe 1
        val t = UnreviewedActivationTable.UNREVIEWED_ACTIVATION
        val update =
            shouldThrow<DataAccessException> {
                asTenant(a) { dsl.update(t).set(t.EFFECTIVE_FROM, day("2030-01-01")).execute() }
            }
        update.sqlState() shouldBe INSUFFICIENT_PRIVILEGE
        update.message!! shouldContain "permission denied"
        val delete = shouldThrow<DataAccessException> { asTenant(a) { dsl.deleteFrom(t).execute() } }
        delete.sqlState() shouldBe INSUFFICIENT_PRIVILEGE
        rows(a) shouldBe listOf("$a|scenario|2026.2|2026-12-31")
    }

    @Test
    fun `INV-AC-1044 a payload outside the contract is dead-lettered and stores nothing`(
        @TempDir dir: Path,
    ) = run(dir) {
        val good = data(a)
        val bad =
            listOf(
                "[]",
                "{}",
                good.replace("\"reviewed\":false", "\"reviewed\":true"),
                good.replace("\"reviewed\":false", "\"reviewed\":\"false\""),
                good.replace("\"reviewed\":false", "\"reviewed\":0"),
                good.replace(",\"reviewed\":false", ""),
                good.replace("\"tenantId\":\"$a\"", "\"tenantId\":\"1-1-1-1-1\""),
                good.replace("\"tenantId\"", "\"tenantID\""),
                good.replace("\"packType\":\"scenario\"", "\"packType\":\"\""),
                good.replace("\"packType\":\"scenario\"", "\"packType\":\"${"x".repeat(41)}\""),
                good.replace("\"packVersion\":\"2026.2\"", "\"packVersion\":\"${"1".repeat(17)}\""),
                good.replace("\"packVersion\":\"2026.2\"", "\"packVersion\":2"),
                good.replace("2026-12-31", "2026-02-30"),
                good.replace("2026-12-31", "+12026-12-31"),
                good.replace("\"effectiveFrom\":\"2026-12-31\",", ""),
            )
        bad.forEach { payload ->
            val result = deliver(envelope(a, payload))
            result.deadLettered shouldBe 1
            result.applied shouldBe 0
        }
        rows(a) shouldBe emptyList()
        // the upper bounds themselves are accepted, and an unknown member is ignored (additive-only contract)
        val widest =
            good
                .replace("\"packType\":\"scenario\"", "\"packType\":\"${"x".repeat(40)}\",\"added\":1")
                .replace("\"packVersion\":\"2026.2\"", "\"packVersion\":\"${"1".repeat(16)}\"")
        deliver(envelope(a, widest)).applied shouldBe 1
        rows(a).size shouldBe 1
    }

    @Test
    fun `INV-AC-1044 only the rules type is applied, the platform namespace and look-alikes are dead-lettered`(
        @TempDir dir: Path,
    ) = run(dir) {
        listOf(
            "com.dynokore.gst.platform.UnreviewedActivationRecorded.v1",
            "com.dynokore.gst.rules.UnreviewedActivationRecordedX.v1",
            "com.dynokore.gst.platform.RulePackActivated.v1",
        ).forEach { other ->
            val result = deliver(envelope(a, data(a), other))
            result.deadLettered shouldBe 1
            result.applied shouldBe 0
        }
        rows(a) shouldBe emptyList()
        deliver(envelope(a, data(a))).applied shouldBe 1
    }

    @Test
    fun `INV-AC-1044 the period end reader returns the stored period end of the tenant entity and period reference`(
        @TempDir dir: Path,
    ) = run(dir) {
        givenPeriod(a, end = "2026-12-30")
        val reader = context.getBean(PeriodEndReader::class.java)
        context.getBeansOfType(PeriodEndReader::class.java).size shouldBe 1
        asTenant(a) { reader.periodEnd(TenantId(a), entity, period) } shouldBe day("2026-12-30")
    }

    @Test
    fun `INV-AC-1044 the period end reader returns null for a period reference that is not stored`(
        @TempDir dir: Path,
    ) = run(dir) {
        givenPeriod(a)
        val reader = context.getBean(PeriodEndReader::class.java)
        asTenant(a) { reader.periodEnd(TenantId(a), entity, "NOT-STORED") } shouldBe null
        asTenant(a) { reader.periodEnd(TenantId(a), "NOT-AN-ENTITY", period) } shouldBe null
    }

    @Test
    fun `INV-AC-1044 the period end reader returns null for the same references asked as another tenant`(
        @TempDir dir: Path,
    ) = run(dir) {
        givenPeriod(a)
        val reader = context.getBean(PeriodEndReader::class.java)
        asTenant(b) { reader.periodEnd(TenantId(b), entity, period) } shouldBe null
        asTenant(b) { reader.periodEnd(TenantId(a), entity, period) } shouldBe null
        // bound to the owner tenant, asked for the other one: only the explicit tenant predicate hides the row
        asTenant(a) { reader.periodEnd(TenantId(b), entity, period) } shouldBe null
    }

    @Test
    fun `INV-AC-1044 the context has the consumer and the consumer refuses a catalogue with another topic`(
        @TempDir dir: Path,
    ) = run(dir) {
        context.getBean("unreviewedActivationRecordedConsumer").shouldBeInstanceOf<JdbcInboxConsumer>()
        UnreviewedActivationConsumers.subscription() shouldBe
            ConsumerSubscription("submission-svc", topic, "submission")
        val entry = checkNotNull(catalogue.find(type))
        entry.topic shouldBe topic
        entry.producers shouldBe setOf("rules-svc")
        entry.contentTopic shouldBe false
        entry.recordTopic shouldBe false
        entry.retainedWhileResolvable shouldBe false

        val elsewhere =
            EventCatalogue(
                listOf(
                    CatalogueEntry(
                        type,
                        "gst.platform.unreviewed-activation-recorded.v1",
                        setOf("rules-svc"),
                        contentTopic = false,
                        recordTopic = false,
                        retainedWhileResolvable = false,
                    ),
                ),
            )
        listOf(elsewhere, EventCatalogue(emptyList())).forEach { wrong ->
            val refused =
                shouldThrow<IllegalStateException> {
                    UnreviewedActivationConsumers().consumer(
                        UnreviewedActivationConsumers.subscription(),
                        wrong,
                        ListReader(),
                        scope,
                        context.getBean("unreviewedActivationRecordedHandler", EventHandler::class.java),
                        RebuildRequiredSink { },
                        Clock.systemUTC(),
                    )
                }
            refused.message shouldBe "the event catalogue does not list $type on $topic"
        }
    }

    private companion object {
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
