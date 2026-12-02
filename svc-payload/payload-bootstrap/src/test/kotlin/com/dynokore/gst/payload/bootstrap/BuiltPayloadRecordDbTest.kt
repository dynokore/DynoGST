package com.dynokore.gst.payload.bootstrap

import com.dynokore.gst.payload.adapters.PayloadDb
import com.dynokore.gst.payload.adapters.build.ActivePackRead
import com.dynokore.gst.payload.adapters.build.BuildJobFailed
import com.dynokore.gst.payload.adapters.build.BuildPayloadJobHandler
import com.dynokore.gst.payload.adapters.build.SchematronLayerOneCheck
import com.dynokore.gst.payload.adapters.packs.JooqRulePackReplica
import com.dynokore.gst.payload.adapters.packs.RulePackEventsHandler
import com.dynokore.gst.payload.adapters.persistence.JooqBuildJobs
import com.dynokore.gst.payload.adapters.persistence.JooqCanonicalInputStore
import com.dynokore.gst.payload.adapters.persistence.JooqTypeDecisionStore
import com.dynokore.gst.payload.adapters.persistence.JooqVersionFactsStore
import com.dynokore.gst.payload.adapters.projection.MdePackOffNetworkPrefix
import com.dynokore.gst.payload.application.build.BuildPayload
import com.dynokore.gst.payload.application.build.LayerOneCheck
import com.dynokore.gst.payload.application.build.LayerOneResult
import com.dynokore.gst.payload.application.build.PayloadProjector
import com.dynokore.gst.payload.application.build.Projection
import com.dynokore.gst.payload.application.build.SpecificationFamilySource
import com.dynokore.gst.payload.domain.ClassifiedFinding
import com.dynokore.gst.payload.domain.SchematronValidator
import com.dynokore.gst.payload.domain.Severity
import com.dynokore.gst.payload.domain.ValidationOutcome
import com.dynokore.gst.payload.domain.version.VersionFacts
import com.dynokore.platform.outboxandqueue.ClaimedItem
import com.dynokore.platform.outboxandqueue.TenantScope
import com.dynokore.platform.outboxandqueue.WorkQueue
import com.dynokore.platform.tenancykernel.TenantId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * INV-AC-30262 against a real database: the full TPL-18 context, the claimed build job and the outbox rows read as
 * the database owner. The family and the active MDE pack are test beans; one case also replaces the layer-one bean.
 */
class BuiltPayloadRecordDbTest {
    /** The pack replica holds the platform tenant's rows and is shared by the cases of the JVM (INV-T-30671). */
    @AfterEach
    fun emptyPackReplica() = clearPackReplica()

    private val mapper = ObjectMapper()
    private val readyType = "com.dynokore.gst.payload.PayloadReady.v1"
    private val rejectedType = "com.dynokore.gst.payload.PayloadRejected.v1"
    private var outcomesSeen = -1
    private val transactionDate = LocalDate.of(2026, 3, 20)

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

    /**
     * Seeds one version, runs its build job once and gives the stored PayloadReady and PayloadRejected rows. A
     * [schematronVersion] is first staged and activated in the rule pack replica of the tenant.
     */
    private fun build(
        ctx: ApplicationContext,
        schematronVersion: String? = null,
        failure: Boolean = false,
    ): Triple<List<JsonNode>, List<JsonNode>, List<Map<String, String?>>> {
        val tenant = TenantId(UUID.randomUUID())
        val doc = UUID.randomUUID()
        val scope = ctx.getBean(TenantScope::class.java)
        // the packs are the platform tenant's (INV-T-30671): staged and activated under its binding, the table shared
        // by the cases of the JVM starts empty
        clearPackReplica()
        schematronVersion?.let {
            scope.bind(TenantId.PLATFORM, "svc:payload-svc") {
                scope.transactions.inTransaction {
                    val rules = ctx.getBean(JooqRulePackReplica::class.java)
                    val type = SchematronLayerOneCheck.SCHEMATRON
                    rules.stage(type, "synth-schematron", it, "{}")
                    rules.activate(type, "synth-schematron", it)
                }
            }
        }
        scope.bind(tenant, "svc:payload-svc") {
            scope.transactions.inTransaction {
                ctx.getBean(JooqVersionFactsStore::class.java).record(doc, 1, VersionFacts("E-001", null))
                ctx
                    .getBean(JooqCanonicalInputStore::class.java)
                    .store(doc, 1, DOCUMENT, "SALE", true, transactionDate)
                ctx.getBean(JooqTypeDecisionStore::class.java).store(doc, 1, "TYPE_2", null)
                ctx.getBean(JooqBuildJobs::class.java).enqueueOnce(doc, 1)
            }
        }
        val queue = OneDocQueue(ctx.getBean(WorkQueue::class.java), scope, doc)
        val handler = BuildPayloadJobHandler(queue, scope, ctx.getBean(BuildPayload::class.java))
        if (failure) {
            assertThrows(BuildJobFailed::class.java) { handler.runOnce() }
        } else {
            handler.runOnce() shouldBe true
        }
        outcomesSeen = outcomeRows(tenant.value, doc)
        return Triple(
            events(tenant.value, doc, readyType),
            events(tenant.value, doc, rejectedType),
            rows(tenant.value, doc),
        )
    }

    /** The rows of `payload.built_payload_record` of the document, as the database owner. */
    private fun rows(
        tenant: UUID,
        doc: UUID,
    ): List<Map<String, String?>> =
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement(
                    "select specification_family, specification_release, mde_pack_identifier, mde_pack_version, " +
                        "schematron_pack_version, built_sha256, version::text from payload.built_payload_record " +
                        "where tenant_id = ? and doc_uuid = ?",
                ).use { p ->
                    p.setObject(1, tenant)
                    p.setObject(2, doc)
                    p.executeQuery().use { r ->
                        buildList {
                            while (r.next()) {
                                add(
                                    listOf(
                                        "family",
                                        "release",
                                        "mdeId",
                                        "mdeVersion",
                                        "schematronVersion",
                                        "sha",
                                        "version",
                                    ).withIndex().associate { (i, k) -> k to r.getString(i + 1) },
                                )
                            }
                        }
                    }
                }
        }

    private fun outcomeRows(
        tenant: UUID,
        doc: UUID,
    ): Int =
        PayloadDb.superuser().use { c ->
            c
                .prepareStatement("select count(*) from payload.build_outcome where tenant_id = ? and doc_uuid = ?")
                .use { p ->
                    p.setObject(1, tenant)
                    p.setObject(2, doc)
                    p.executeQuery().use { r ->
                        r.next()
                        r.getInt(1)
                    }
                }
        }

    private fun sql(statement: String) =
        PayloadDb.superuser().use { c ->
            c.createStatement().use {
                it.execute(statement)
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

    private fun context(
        dir: Path,
        calendar: Boolean,
    ) = (if (calendar) PayloadContext.online(dir) else PayloadContext.online(dir, calendar = null))
        .withAllowBeanDefinitionOverriding(true)
        .withBean(
            "specificationFamilySource",
            SpecificationFamilySource::class.java,
            { SpecificationFamilySource { _ -> "PINT_SG" } },
        ).withBean(
            ActivePackOffNetworkPrefix::class.java,
            {
                ActivePackOffNetworkPrefix {
                    ActivePackRead(
                        "mde-core",
                        "DB-TEST",
                        MdePackOffNetworkPrefix("{}"),
                        MdePackRows.INVOICE_NUMBER,
                    )
                }
            },
        )

    private fun assertRowEqualsEvent(
        ready: JsonNode,
        row: Map<String, String?>,
        schematron: String?,
    ) {
        row["family"] shouldBe ready["specificationVersion"].asString()
        row["release"] shouldBe ready["regenerationKey"]["specificationVersion"].asString()
        row["sha"] shouldBe ready["payloadSha256"].asString()
        row["version"] shouldBe ready["regenerationKey"]["canonicalVersion"].asInt().toString()
        val packs =
            ready["regenerationKey"]["packVersions"].values().associate {
                it["packRef"].asString() to
                    it["version"].asString()
            }
        row["mdeVersion"] shouldBe packs["MDE"]
        row["mdeId"] shouldBe "mde-core"
        row["schematronVersion"] shouldBe schematron
        packs[RulePackEventsHandler.SCHEMATRON_PACK_TYPE] shouldBe schematron
    }

    @Test
    fun `INV-AC-30262 the stored row equals the build and the staged event without a Schematron version`(
        @TempDir dir: Path,
    ) {
        context(dir, calendar = true).run { ctx ->
            val (ready, rejected, rows) = build(ctx)
            rejected.size shouldBe 0
            assertRowEqualsEvent(ready.single(), rows.single(), null)
            rows.single()["release"] shouldBe "SYNTH-A"
            rows.single()["family"] shouldBe "PINT_SG"
        }
    }

    @Test
    fun `INV-AC-30262 the stored row equals the build and the staged event with a Schematron version`(
        @TempDir dir: Path,
    ) {
        val active = "SCH-DB-TEST"
        lateinit var replica: JooqRulePackReplica
        val noFailedAssert =
            object : SchematronValidator {
                override fun validate(
                    packVersion: String,
                    document: ByteArray,
                ) = ValidationOutcome(emptyList())
            }
        context(dir, calendar = true)
            .withBean(
                "layerOneCheckForBuildFixtures",
                LayerOneCheck::class.java,
                { SchematronLayerOneCheck(noFailedAssert) { replica.active(it) } },
                { it.isPrimary = true },
            ).run { ctx ->
                replica = ctx.getBean(JooqRulePackReplica::class.java)
                val (ready, rejected, rows) = build(ctx, active)
                rejected.size shouldBe 0
                assertRowEqualsEvent(ready.single(), rows.single(), active)
            }
    }

    @Test
    fun `INV-AC-30262 a blocked projection leaves no row`(
        @TempDir dir: Path,
    ) {
        context(dir, calendar = true)
            .withBean(
                "payloadProjector",
                PayloadProjector::class.java,
                { PayloadProjector { _, _ -> Projection.Blocked("{}", "DB-TEST") } },
            ).run { ctx ->
                val (ready, rejected, rows) = build(ctx)
                rejected.size shouldBe 1
                ready.size shouldBe 0
                rows.size shouldBe 0
            }
    }

    @Test
    fun `INV-AC-30262 a release refusal leaves no row`(
        @TempDir dir: Path,
    ) {
        context(dir, calendar = false).run { ctx ->
            val (ready, rejected, rows) = build(ctx)
            rejected.single()["code"].asString() shouldBe "PAY-020"
            ready.size shouldBe 0
            rows.size shouldBe 0
        }
    }

    @Test
    fun `INV-AC-30262 a PAY-010 rejection leaves no row`(
        @TempDir dir: Path,
    ) {
        context(dir, calendar = true)
            .withBean(
                "payloadProjector",
                PayloadProjector::class.java,
                {
                    PayloadProjector { _, _ ->
                        Projection.Built(ByteArray(10_485_761), "DB-TEST", "{}", "mde-core")
                    }
                },
            ).run { ctx ->
                val (ready, rejected, rows) = build(ctx)
                rejected.single()["code"].asString() shouldBe "PAY-010"
                ready.size shouldBe 0
                rows.size shouldBe 0
            }
    }

    @Test
    fun `INV-AC-30262 a layer-one block leaves no row`(
        @TempDir dir: Path,
    ) {
        context(dir, calendar = true)
            .withBean(
                "layerOneCheckForBuildFixtures",
                LayerOneCheck::class.java,
                {
                    LayerOneCheck { _, _ ->
                        LayerOneResult(
                            listOf(ClassifiedFinding("R-1", Severity.BLOCK, "PAY-002")),
                            emptyList(),
                            emptyList(),
                        )
                    }
                },
                { it.isPrimary = true },
            ).run { ctx ->
                val (ready, rejected, rows) = build(ctx)
                rejected.single()["code"].asString() shouldBe "PAY-002"
                ready.size shouldBe 0
                rows.size shouldBe 0
            }
    }

    @Test
    fun `INV-AC-30262 a recorder that fails leaves no PayloadReady and no build outcome`(
        @TempDir dir: Path,
    ) {
        val guard = "built_payload_record_test_refuses_every_insert"
        sql("alter table payload.built_payload_record add constraint $guard check (false) not valid")
        try {
            context(dir, calendar = true).run { ctx ->
                val (ready, rejected, rows) = build(ctx, failure = true)
                ready.size shouldBe 0
                rejected.size shouldBe 0
                rows.size shouldBe 0
                outcomesSeen shouldBe 0
            }
        } finally {
            sql("alter table payload.built_payload_record drop constraint $guard")
        }
    }

    private companion object {
        val DOCUMENT =
            """
            {"documentTypeCode":{"value":"380","classification":"NONE"},
             "parties":{"value":{
               "supplier":{"identifierScheme":"SG_UEN","identifierValue":"201912345A"},
               "buyer":{"identifierScheme":"SG_UEN","identifierValue":"201888888A"}},"classification":"IDENTIFYING"},
             "documentNumber":{"value":"INV-2026-000123","classification":"NONE"},
             "documentDate":{"value":"2026-03-20","classification":"NONE"},
             "identityTriple":{"value":{"senderId":"0195:201912345A","supplierId":"201912345A",
               "supplierGstn":"M2-1234567-8"},"classification":"IDENTIFYING"}}
            """.trimIndent()
    }
}
