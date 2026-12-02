package com.dynokore.gst.evidence.adapters

import com.dynokore.gst.evidence.adapters.http.ChainPageCursor
import com.dynokore.gst.evidence.adapters.http.LookupController
import com.dynokore.gst.evidence.adapters.http.LookupRefusal
import com.dynokore.gst.evidence.adapters.http.LookupRefusalAdvice
import com.dynokore.gst.evidence.application.auditedread.AuditedReads
import com.dynokore.gst.evidence.application.chain.AcknowledgementLocator
import com.dynokore.gst.evidence.application.chain.AcknowledgementLocatorStore
import com.dynokore.gst.evidence.application.integrity.IntegrityFailureRow
import com.dynokore.gst.evidence.application.integrity.IntegrityRunRow
import com.dynokore.gst.evidence.application.integrity.IntegrityStatusQueryHandler
import com.dynokore.gst.evidence.application.integrity.IntegrityStore
import com.dynokore.gst.evidence.application.lookup.AcknowledgementChainLookup
import com.dynokore.gst.evidence.application.lookup.ChainCursor
import com.dynokore.gst.evidence.application.lookup.ChainItem
import com.dynokore.gst.evidence.application.lookup.ChainItemKind
import com.dynokore.gst.evidence.application.lookup.ChainRecordReader
import com.dynokore.gst.evidence.application.lookup.ChainRecords
import com.dynokore.gst.evidence.application.lookup.DecisionTraceLookup
import com.dynokore.gst.evidence.application.lookup.DecisionTraceReader
import com.dynokore.gst.evidence.application.lookup.ENQUIRY_LOOKUP_BY_ACKNOWLEDGEMENT
import com.dynokore.gst.evidence.application.lookup.ImportedChain
import com.dynokore.gst.evidence.application.lookup.ImportedGap
import com.dynokore.gst.evidence.application.lookup.PriorEvidenceChainReader
import com.dynokore.gst.evidence.application.lookup.ReverseLookup
import com.dynokore.gst.evidence.application.lookup.SubmissionIndexReader
import com.dynokore.gst.evidence.application.lookup.TransmittedVersionLookup
import com.dynokore.gst.evidence.application.lookup.TransmittedVersionReader
import com.dynokore.gst.evidence.contract.model.EvidenceChain
import com.dynokore.gst.evidence.domain.integrity.IntegrityState
import com.dynokore.gst.evidence.domain.integrity.RunCause
import com.dynokore.gst.evidence.domain.integrity.RunResult
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditedOperations
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.binding.MountedFileSecretStore
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalBindingFilter
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantId
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.ObjectProvider
import org.yaml.snakeyaml.Yaml
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/**
 * INV-AC-28463: the controller maps `imported` and `importedGaps` of the use case answer. The imported body is
 * validated against the `EvidenceChain` schema of the pinned platform-contracts bundle, as staged by evidence-contract
 * (`build/contracts-repo/.bundle/evidence/openapi.yaml`); the example `evidence-chain-imported.json` is not part of the
 * pinned bundle, so its `kind`, `reference`, `sequence`, `imported` and `importedGaps` are the literals below.
 */
class ImportedChainControllerTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-10T00:00:00Z"), ZoneOffset.UTC)
    private val tenant = TenantId(UUID.fromString("00000000-0000-0000-0000-000000000001"))
    private val doc = UUID.fromString("3fa85f64-5717-4562-b3fc-2c963f66afa6")
    private val at = Instant.parse("2026-03-20T03:10:00Z")
    private val chainEntity = "ENT-1"
    private val chainPeriod = "2026-03"
    private val importedAt = Instant.parse("2026-02-27T03:15:21Z")
    private val mapper = JsonMapper.builder().build()

    @TempDir
    lateinit var mount: Path

    @BeforeEach
    fun cursorKey() {
        val file = mount.resolve(ChainPageCursor.CURRENT_SECRET)
        Files.createDirectories(file.parent)
        Files.writeString(file, "k".repeat(32))
    }

    private fun item(
        kind: ChainItemKind,
        reference: String,
        rank: Long,
    ) = ChainItem(kind, at.plusSeconds(rank), reference, rank, ChainCursor(at.plusSeconds(rank), kind, 0))

    private inner class Locators : AcknowledgementLocatorStore {
        override fun insert(
            tenant: TenantId,
            eventId: String,
            ackId: String,
            docUuid: UUID,
            version: Int,
            recordedAt: Instant,
        ): Boolean = error("a lookup never writes")

        override fun find(
            tenant: TenantId,
            ackId: String,
        ): AcknowledgementLocator? =
            if (tenant == this@ImportedChainControllerTest.tenant && ackId == "A1") {
                AcknowledgementLocator("A1", doc, 2)
            } else {
                null
            }
    }

    private val systemRecords =
        ChainRecordReader { _, _, _, _ ->
            ChainRecords.Complete(
                listOf(
                    item(ChainItemKind.ACKNOWLEDGEMENT, "A1", 1),
                    item(ChainItemKind.PAYLOAD, "payload/$doc/v2/0", 2),
                ),
                chainEntity,
                chainPeriod,
                "MAP-1",
                "SCOPE-1",
                "SCH-1",
            )
        }

    private val priorReader =
        PriorEvidenceChainReader { t, ackId ->
            if (t == tenant && ackId == "ACK-LEGACY-0001") {
                ImportedChain("E1", "2026-Q1", "INV-100", "ACK-LEGACY-0001", null, importedAt)
            } else {
                null
            }
        }

    private inner class Integrity(
        private val state: IntegrityState,
    ) : IntegrityStore {
        override fun lock(
            tenant: TenantId,
            entityRef: String,
            period: String,
        ) = error("a lookup never writes")

        override fun failureExists(
            tenant: TenantId,
            row: IntegrityFailureRow,
        ): Boolean = error("a lookup never writes")

        override fun insertFailure(
            tenant: TenantId,
            row: IntegrityFailureRow,
        ) = error("a lookup never writes")

        override fun insertRun(
            tenant: TenantId,
            row: IntegrityRunRow,
        ) = error("a lookup never writes")

        override fun latestRun(
            tenant: TenantId,
            entityRef: String,
            period: String,
        ): IntegrityRunRow? {
            check((entityRef to period) in setOf(chainEntity to chainPeriod, "E1" to "2026-Q1")) {
                "integrity read for $entityRef/$period"
            }
            val result =
                when (state) {
                    IntegrityState.VERIFIED -> RunResult.VERIFIED
                    IntegrityState.FAILED -> RunResult.FAILED
                    IntegrityState.NEVER_RUN -> return null
                }
            return IntegrityRunRow(entityRef, period, "run-1", at, result, RunCause.VERIFICATION, 2, "digest")
        }
    }

    private class Audit : AuditedOperations {
        override fun <T> change(
            entry: AuditEntry,
            context: EventContext,
            block: () -> T,
        ): T = error("not used")

        override fun <T> read(
            entry: AuditEntry,
            context: EventContext,
            block: () -> T,
        ): T = block()
    }

    private fun replica(granted: Boolean): AuthorityReplica {
        val roles =
            OperationRoleMap {
                if (granted &&
                    it == ENQUIRY_LOOKUP_BY_ACKNOWLEDGEMENT
                ) {
                    mapOf("auditor" to CellAllowance.PERMITTED)
                } else {
                    emptyMap()
                }
            }
        val unavailable = ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { _, _ -> FallbackResult.Unavailable }
        val replica = AuthorityReplica(clock, roles, fallback = unavailable)
        val record =
            AuthorityRecord.RoleGrantRecord(
                "g1",
                RoleGrantState.ACTIVE,
                RoleGrant(
                    "auditor",
                    GrantScope.TENANT,
                    tenant.value.toString(),
                    Instant.parse("2026-01-01T00:00:00Z"),
                    null,
                ),
            )
        replica.accept(AuthorityChanged(tenant, "user-42", 1, record))
        replica.onSnapshotComplete(1)
        replica.observeHead(1)
        return replica
    }

    private fun controller(prior: PriorEvidenceChainReader = priorReader): LookupController {
        val caller = EndUserPrincipal("user-42", tenant, emptySet())
        val request =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HttpServletRequest::class.java)) { _, method, args ->
                check(method.name == "getAttribute") { "unexpected request call ${method.name}" }
                caller.takeIf { args[0] == EndUserPrincipalBindingFilter.PRINCIPAL_ATTRIBUTE }
            } as HttpServletRequest
        val lookup =
            AcknowledgementChainLookup(
                replica(true),
                Locators(),
                systemRecords,
                IntegrityStatusQueryHandler(Integrity(IntegrityState.VERIFIED)),
                AuditedReads(Audit()),
                prior,
            )
        return LookupController(
            lookup,
            ReverseLookup(
                replica(true),
                SubmissionIndexReader { _, _, _, _, _ -> error("not used") },
                IntegrityStatusQueryHandler(Integrity(IntegrityState.VERIFIED)),
                AuditedReads(Audit()),
            ),
            DecisionTraceLookup(replica(true), DecisionTraceReader { _, _, _ -> error("not used") }),
            TransmittedVersionLookup(replica(true), TransmittedVersionReader { _, _, _ -> error("not used") }),
            object : ObjectProvider<HttpServletRequest> {
                override fun getObject(): HttpServletRequest = request
            },
            ChainPageCursor(MountedFileSecretStore(mount)),
            clock,
        )
    }

    private fun json(response: org.springframework.http.ResponseEntity<*>): JsonNode =
        mapper.readTree(mapper.writeValueAsString(response.body))

    @Test
    fun `INV-AC-28463 the imported reference answers 200 with the items of the contract example and both gaps`() {
        val response = controller().getAcknowledgementChain("ACK-LEGACY-0001", 100, null)
        response.statusCode.value() shouldBe 200
        val body = json(response)
        body.get("imported").asBoolean() shouldBe true
        body.get("ackId").asString() shouldBe "ACK-LEGACY-0001"
        body.get("version").asInt() shouldBe 1
        body.get("docUuid").asString() shouldBe "00000000-0000-0000-0000-000000000000"
        body.get("importedGaps").values().map { it.asString() } shouldBe listOf("DECISION_TRACE", "PACK_VERSION")
        body.get("items").values().map { it.get("kind").asString() } shouldBe
            listOf("ACKNOWLEDGEMENT", "SOURCE_DOCUMENT_REFERENCE")
        body.get("items").values().map { it.get("reference").asString() } shouldBe listOf("ACK-LEGACY-0001", "INV-100")
        body.get("items").values().map { it.get("sequence").asInt() } shouldBe listOf(1, 2)
    }

    @Test
    fun `INV-AC-28463 the System reference answers imported false and the JSON has no importedGaps member`() {
        val response = controller().getAcknowledgementChain("A1", 100, null)
        response.statusCode.value() shouldBe 200
        val body = json(response)
        body.get("imported").asBoolean() shouldBe false
        body.has("importedGaps") shouldBe false
        response.body!!.importedGaps shouldBe null
    }

    @Test
    fun `INV-AC-28463 the gap list holds exactly the two members once each`() {
        val gaps = controller().getAcknowledgementChain("ACK-LEGACY-0001", 100, null).body!!.importedGaps!!
        gaps.size shouldBe 2
        gaps.toList() shouldBe
            listOf(EvidenceChain.ImportedGaps.DECISION_TRACE, EvidenceChain.ImportedGaps.PACK_VERSION)
        ImportedGap.entries.map { it.name } shouldBe gaps.map { it.name }
    }

    private fun schemaErrors(data: JsonNode): List<String> {
        val file = File("../evidence-contract/build/contracts-repo/.bundle/evidence/openapi.yaml")
        check(file.isFile) { "the staged contract does not exist: $file" }
        val document = mapper.valueToTree<JsonNode>(Yaml().load<Any>(file.readText()))
        val root = mapper.createObjectNode()
        root.put("\$ref", "#/components/schemas/EvidenceChain")
        root.set("components", document.get("components"))
        val schemas =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) {
                it.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
            }
        return schemas.getSchema(root.toString()).validate(data).map { it.toString() }
    }

    @Test
    fun `INV-AC-28463 the imported body validates against the pinned EvidenceChain schema, a duplicate gap does not`() {
        val body = json(controller().getAcknowledgementChain("ACK-LEGACY-0001", 100, null))
        schemaErrors(body) shouldBe emptyList()
        val system = json(controller().getAcknowledgementChain("A1", 100, null))
        schemaErrors(system) shouldBe emptyList()
        // the schema is read, not ignored: a duplicate gap and a lower-case gap are refused by it
        val duplicate = body.deepCopy() as ObjectNode
        duplicate.putArray("importedGaps").add("DECISION_TRACE").add("DECISION_TRACE")
        schemaErrors(duplicate).isEmpty() shouldBe false
        val lower = body.deepCopy() as ObjectNode
        lower.putArray("importedGaps").add("decision_trace")
        schemaErrors(lower).isEmpty() shouldBe false
    }

    @Test
    fun `INV-AC-28463 an imported reference the reader does not hold answers 404`() {
        val thrown =
            runCatching { controller().getAcknowledgementChain("ACK-LEGACY-0002", 100, null) }.exceptionOrNull()
        (thrown is LookupRefusal) shouldBe true
        LookupRefusalAdvice().refuse(thrown as LookupRefusal).statusCode.value() shouldBe 404
    }

    @Test
    fun `INV-AC-28463 a reader that fails is not answered as 200`() {
        val failing = PriorEvidenceChainReader { _, _ -> error("read failed") }
        shouldThrow<IllegalStateException> { controller(failing).getAcknowledgementChain("ACK-NEW", 100, null) }
    }
}
