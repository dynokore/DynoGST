package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.build.BuildPayloadJobHandler
import com.dynokore.gst.payload.adapters.persistence.JooqBuildJobs
import com.dynokore.gst.payload.adapters.persistence.JooqCanonicalInputStore
import com.dynokore.gst.payload.adapters.persistence.JooqTypeDecisionStore
import com.dynokore.gst.payload.adapters.persistence.JooqVersionFactsStore
import com.dynokore.gst.payload.application.build.BuildPayload
import com.dynokore.gst.payload.application.build.SpecificationFamilySource
import com.dynokore.gst.payload.domain.version.VersionFacts
import com.dynokore.platform.outboxandqueue.ClaimedItem
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.outboxandqueue.WorkQueue
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/**
 * INV-AC-26067 against a real database (P109): the full TPL-18 context, the production build bean with its real
 * layer-two adapter, the active MDE pack read from `payload.mde_pack_replica` by the production beans and the outbox
 * rows read as the database owner. `PayloadReady` is what releases a version to transmission, so its absence is the
 * refusal at the boundary of payload-svc. The family is a test bean and layer one passes (see [PayloadContext]).
 */
class BuildPayloadMdeLayerTwoDbTest {
    /** The pack replica holds the platform tenant's rows and is shared by the cases of the JVM (INV-T-30671). */
    @AfterEach
    fun emptyPackReplica() = clearPackReplica()

    private val mapper = ObjectMapper()
    private val readyType = "com.dynokore.gst.payload.PayloadReady.v1"
    private val rejectedType = "com.dynokore.gst.payload.PayloadRejected.v1"

    /** Claims only the items of one document; a job another test left queued is completed unrun. */
    private class OneDocQueue(
        private val delegate: WorkQueue,
        private val scope: TenantScope,
        private val doc: UUID,
    ) : WorkQueue by delegate {
        override fun claimNext(): ClaimedItem? {
            while (true) {
                val item = delegate.claimNext() ?: return null
                if (item.partitionKey == doc.toString()) return item
                scope.bindWorkload(item.tenant) { scope.transactions.inTransaction { delegate.complete(item) } }
            }
        }
    }

    private fun document(note: String?): String {
        val noteMember = note?.let { """"invoiceNote":{"value":"$it","classification":"NONE"},""" }.orEmpty()
        return """
            {"documentTypeCode":{"value":"381","classification":"NONE"},
             "parties":{"value":{
               "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A"},
               "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A"}},"classification":"IDENTIFYING"},
             "documentNumber":{"value":"CN-2026-000123","classification":"NONE"},
             "documentDate":{"value":"2026-03-20","classification":"NONE"},
             $noteMember
             "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A",
               "supplierGstn":"M2-1234567-8"},"classification":"IDENTIFYING"}}
            """.trimIndent()
    }

    /** The pack is the platform tenant's (INV-T-30671): the shared table starts empty and the row is the platform's. */
    private fun activePack() {
        clearPackReplica()
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "insert into payload.mde_pack_replica" +
                        "(tenant_id, pack_identifier, pack_version, contents, active) " +
                        "values (?, 'mde-core', '4.0.0', ?::jsonb, true)",
                ).use {
                    it.setObject(1, TenantId.PLATFORM.value)
                    it.setString(2, PACK)
                    it.executeUpdate()
                }
        }
    }

    private fun events(
        tenant: UUID,
        doc: UUID,
        type: String,
    ): List<JsonNode> =
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select data::text from payload.outbox where tenant_id = ? and doc_uuid = ? and type = ?",
                ).use { p ->
                    p.setObject(1, tenant)
                    p.setObject(2, doc)
                    p.setString(3, type)
                    p.executeQuery().use { r ->
                        buildList {
                            while (r.next()) add(mapper.readTree(r.getString(1)))
                        }
                    }
                }
        }

    /** Stores one TYPE_2 version of the 381 document, runs its build job once and gives (ready, rejected) rows. */
    private fun build(
        ctx: ApplicationContext,
        note: String?,
    ): Pair<List<JsonNode>, List<JsonNode>> {
        val tenant = TenantId(UUID.randomUUID())
        val doc = UUID.randomUUID()
        activePack()
        val scope = ctx.getBean(TenantScope::class.java)
        val date = LocalDate.of(2026, 3, 20)
        scope.bind(tenant, "svc:payload-svc") {
            scope.transactions.inTransaction {
                ctx.getBean(JooqVersionFactsStore::class.java).record(doc, 1, VersionFacts("E-001", null))
                ctx
                    .getBean(JooqCanonicalInputStore::class.java)
                    .store(doc, 1, document(note), "SALE", true, date)
                ctx.getBean(JooqTypeDecisionStore::class.java).store(doc, 1, "TYPE_2", null)
                ctx.getBean(JooqBuildJobs::class.java).enqueueOnce(doc, 1)
            }
        }
        val queue = OneDocQueue(ctx.getBean(WorkQueue::class.java), scope, doc)
        BuildPayloadJobHandler(queue, scope, ctx.getBean(BuildPayload::class.java)).runOnce() shouldBe true
        return events(tenant.value, doc, readyType) to events(tenant.value, doc, rejectedType)
    }

    private fun run(
        dir: Path,
        block: (ApplicationContext) -> Unit,
    ) {
        PayloadContext
            .online(dir)
            .withAllowBeanDefinitionOverriding(true)
            .withBean(
                "specificationFamilySource",
                SpecificationFamilySource::class.java,
                { SpecificationFamilySource { _ -> "PINT_SG" } },
            ).run { ctx -> block(ctx) }
    }

    @Test
    fun `INV-AC-26067 a credit note without an invoice note is rejected with PAY-001 and not released`(
        @TempDir dir: Path,
    ) = run(dir) { ctx ->
        val (ready, rejected) = build(ctx, note = null)
        ready.size shouldBe 0
        val row = rejected.single()
        row["code"].asString() shouldBe "PAY-001"
        row["decisions"].values().map { it["code"].asString() to it["ruleId"].asString() } shouldBe
            listOf("PAY-001" to "IBT-022")
        row["packVersions"].values().map { it["packType"].asString() to it["version"].asString() } shouldBe
            listOf("MDE" to "4.0.0")
    }

    @Test
    fun `INV-AC-26067 the same credit note with an invoice note stages one PayloadReady`(
        @TempDir dir: Path,
    ) = run(dir) { ctx ->
        val (ready, rejected) = build(ctx, note = "Credit for returned goods")
        ready.size shouldBe 1
        rejected.size shouldBe 0
    }

    private companion object {
        /** IBT-022, MANDATORY for 381, bound to the release SYNTH-A that the test calendar selects. */
        const val PACK =
            """{"offNetworkEndpoint":{"prefix":"ACTPFX"},"rows":[{"businessTermId":"IBT-022",""" +
                """"documentTypeCodes":["381"],"submissionTypes":["TYPE_2"],"irasStatus":"MANDATORY",""" +
                """"specifications":[{"specificationVersion":"SYNTH-A","syntaxPath":"/Invoice/cbc:Note"}]}]}"""
    }
}
