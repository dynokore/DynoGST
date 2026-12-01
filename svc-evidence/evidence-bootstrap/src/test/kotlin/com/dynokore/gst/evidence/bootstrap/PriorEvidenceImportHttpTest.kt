package com.dynokore.gst.evidence.bootstrap

import com.dynokore.gst.evidence.adapters.EvidenceDb
import com.dynokore.gst.evidence.adapters.http.PermittedPriorEvidenceCall
import com.dynokore.gst.evidence.adapters.http.ReplicaPriorEvidenceAuthorizer
import com.dynokore.gst.evidence.application.migration.ImportPriorEvidence
import com.dynokore.gst.evidence.application.migration.ImportPriorEvidenceCommand
import com.dynokore.gst.evidence.application.migration.ImportResult
import com.dynokore.gst.evidence.application.migration.PriorEvidenceAuthorizer
import com.dynokore.gst.evidence.application.migration.PriorSubmissionRecordCommand
import com.dynokore.gst.evidence.retention.RetentionService
import com.dynokore.gst.evidence.retention.TestIdentity
import com.dynokore.gst.evidence.retention.WorkloadTokensOnly
import com.dynokore.platform.serviceruntime.replica.AuthorityChanged
import com.dynokore.platform.serviceruntime.replica.AuthorityRecord
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.AuthorityVerdict
import com.dynokore.platform.serviceruntime.replica.AuthorizationRequest
import com.dynokore.platform.serviceruntime.replica.CellAllowance
import com.dynokore.platform.serviceruntime.replica.FallbackResult
import com.dynokore.platform.serviceruntime.replica.GrantScope
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.serviceruntime.replica.Principal
import com.dynokore.platform.serviceruntime.replica.PrincipalKind
import com.dynokore.platform.serviceruntime.replica.ReplicaFallback
import com.dynokore.platform.serviceruntime.replica.RoleGrant
import com.dynokore.platform.serviceruntime.replica.RoleGrantState
import com.dynokore.platform.tenancykernel.TenantId
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** The recording fake that stands in the place of the authorizer bean: a fixed answer, every question kept. */
class RecordingPriorEvidenceAuthorizer : PriorEvidenceAuthorizer {
    @Volatile
    var answer = true

    @Volatile
    var failure: RuntimeException? = null

    /** The (entityRef, permission) of every question, in order. */
    val asked = CopyOnWriteArrayList<Pair<String, String>>()

    val principals = CopyOnWriteArrayList<String>()

    override fun permitted(
        tenant: TenantId,
        principal: Principal,
        entityRef: String,
        permission: String,
    ): Boolean {
        asked += entityRef to permission
        principals += principal.id
        failure?.let { throw it }
        return answer
    }
}

/**
 * Replaces the one [PriorEvidenceAuthorizer] bean by the recording fake, so the context still holds one. Active only
 * while [PriorEvidenceImportHttpTest] sets [PROPERTY]: the scan of other tests skips it.
 */
@Configuration(proxyBeanMethods = false)
@Suppress("UtilityClassWithPublicConstructor") // Spring builds the configuration class
@ConditionalOnProperty(RecordingAuthorizerBeans.PROPERTY, havingValue = "true")
class RecordingAuthorizerBeans {
    companion object {
        const val PROPERTY = "evidence.test.prior-evidence-authorizer"
        val recording = RecordingPriorEvidenceAuthorizer()

        @Bean
        @JvmStatic
        fun recordingAuthorizerProcessor(): BeanPostProcessor =
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String,
                ): Any = if (bean is PriorEvidenceAuthorizer) recording else bean
            }
    }
}

/**
 * INV-AC-28461 over HTTP: `importPriorEvidence` in the service as TPL-18 composes it, over the real PostgreSQL. The
 * caller of every request is the end user of a signed token.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass", "TooManyFunctions") // one HTTP test class for the one operation of one task
class PriorEvidenceImportHttpTest {
    private val mapper = JsonMapper.builder().build()
    private val client = HttpClient.newHttpClient()
    private val recording = RecordingAuthorizerBeans.recording
    private lateinit var dir: Path
    private lateinit var service: RetentionService

    @BeforeAll
    fun start() {
        System.setProperty(RecordingAuthorizerBeans.PROPERTY, "true")
        dir = Files.createTempDirectory("peih")
        service =
            RetentionService.start(
                dir,
                listOf(WorkloadTokensOnly::class.java, RecordingAuthorizerBeans::class.java),
            )
    }

    @AfterAll
    fun stop() {
        service.close()
        System.clearProperty(RecordingAuthorizerBeans.PROPERTY)
        dir.toFile().deleteRecursively()
    }

    @BeforeEach
    fun reset() {
        recording.answer = true
        recording.failure = null
        forget()
    }

    private val port: String
        get() = service.bean(org.springframework.core.env.Environment::class.java).getProperty("local.server.port")!!

    private class Reply(
        val status: Int,
        val body: JsonNode,
    ) {
        val code: String? get() = body.get("code")?.asString()
    }

    private fun request(
        entity: String,
        tenant: UUID?,
        body: String,
        key: String?,
    ): HttpRequest {
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/internal/v1/evidence/entities/$entity/prior-evidence"))
                .header("X-Workload-Token", "token-console-bff")
                .header("Content-Type", "application/json")
        tenant?.let { builder.header("Authorization", "Bearer ${TestIdentity.token(USER, it)}") }
        key?.let { builder.header("Idempotency-Key", it) }
        return builder.POST(HttpRequest.BodyPublishers.ofString(body)).build()
    }

    private fun reply(response: HttpResponse<String>) = Reply(response.statusCode(), mapper.readTree(response.body()))

    private fun post(
        tenant: UUID?,
        body: String,
        key: String? = UUID.randomUUID().toString(),
        entity: String = ENTITY,
    ): Reply = reply(client.send(request(entity, tenant, body, key), HttpResponse.BodyHandlers.ofString()))

    private fun record(
        document: String = "DOC-1",
        ack: String = "ACK-1",
        date: String = "2026-01-15",
    ): ObjectNode =
        mapper
            .createObjectNode()
            .put("documentNumber", document)
            .put("transactionDate", date)
            .put("acknowledgementRef", ack)

    private fun tree(vararg records: ObjectNode): ObjectNode {
        val node = mapper.createObjectNode().put("priorSolution", SOLUTION)
        val array: ArrayNode = node.putArray("records")
        records.forEach { array.add(it) }
        return node
    }

    private fun body(vararg records: ObjectNode): String = mapper.writeValueAsString(tree(*records))

    private fun oneRecord(): String = body(record())

    private fun <T> superuser(block: (Connection) -> T): T = EvidenceDb.superuser().use(block)

    private fun strings(
        sql: String,
        tenant: UUID,
    ): List<String> =
        superuser { c ->
            c.prepareStatement(sql).use { st ->
                st.setObject(1, tenant)
                st.executeQuery().use { rs ->
                    generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                }
            }
        }

    private fun execute(vararg statements: String) {
        superuser { c -> c.createStatement().use { st -> statements.forEach { st.execute(it) } } }
    }

    private fun evidenceRows(tenant: UUID): Int =
        strings("select id::text from evidence.prior_evidence where tenant_id = ?", tenant).size

    private fun outboxData(tenant: UUID): List<String> =
        strings(
            "select data::text from evidence.outbox where tenant_id = ? and type = " +
                "'com.dynokore.gst.evidence.PriorSubmissionEvidenceImported.v1' order by seq",
            tenant,
        )

    private fun keys(tenant: UUID): Int =
        strings("select idempotency_key::text from evidence.idempotency_key where tenant_id = ?", tenant).size

    /** The prior_evidence rows, the events and the stored keys of [tenant]. */
    private fun stored(tenant: UUID): Triple<Int, Int, Int> =
        Triple(evidenceRows(tenant), outboxData(tenant).size, keys(tenant))

    private fun forget() {
        recording.asked.clear()
        recording.principals.clear()
    }

    /** The authorizer was asked exactly once since the last check, for the key and the entity of the path. */
    private fun asksOnce(entity: String = ENTITY) {
        recording.asked.toList() shouldBe listOf(entity to PERMISSION)
        recording.principals.toList() shouldBe listOf(USER)
        forget()
    }

    @Test
    fun `INV-AC-28461 a valid call answers 201 with the counts and the acting user and stores one row and event`() {
        val tenant = UUID.randomUUID()
        val answer = post(tenant, oneRecord())
        withClue(answer.body) { answer.status shouldBe 201 }
        answer.body.get("importedCount").asInt() shouldBe 1
        answer.body.get("alreadyImportedCount").asInt() shouldBe 0
        answer.body.get("importedBy").asString() shouldBe USER
        answer.body.get("entityRef").asString() shouldBe ENTITY
        answer.body.get("priorSolution").asString() shouldBe SOLUTION
        val importedAt =
            strings(
                "select (extract(epoch from imported_at) * 1000000)::bigint::text " +
                    "from evidence.prior_evidence where tenant_id = ?",
                tenant,
            ).single()
        val answered = OffsetDateTime.parse(answer.body.get("importedAt").asString()).toInstant()
        (answered.epochSecond * MICROS + answered.nano / NANOS_PER_MICRO).toString() shouldBe importedAt
        strings("select imported_by from evidence.prior_evidence where tenant_id = ?", tenant) shouldBe listOf(USER)
        stored(tenant) shouldBe Triple(1, 1, 1)
        asksOnce()
    }

    @Test
    fun `INV-AC-28461 the same key and body answers 200 with the stored body and adds nothing`() {
        val tenant = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        val first = post(tenant, oneRecord(), key)
        first.status shouldBe 201
        asksOnce()
        val second = post(tenant, oneRecord(), key)
        second.status shouldBe 200
        second.body shouldBe first.body
        stored(tenant) shouldBe Triple(1, 1, 1)
        asksOnce()
    }

    @Test
    fun `INV-AC-28461 the same key with another body or another entity answers 422 SRT-009`() {
        val tenant = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        post(tenant, oneRecord(), key).status shouldBe 201
        forget()
        val otherBody = post(tenant, body(record(ack = "ACK-2")), key)
        otherBody.status shouldBe 422
        otherBody.code shouldBe "SRT-009"
        asksOnce()
        val otherEntity = post(tenant, oneRecord(), key, OTHER_ENTITY)
        otherEntity.status shouldBe 422
        otherEntity.code shouldBe "SRT-009"
        asksOnce(OTHER_ENTITY)
        stored(tenant) shouldBe Triple(1, 1, 1)
    }

    @Test
    fun `INV-AC-28461 a new key with the same records answers 201 with nothing new`() {
        val tenant = UUID.randomUUID()
        post(tenant, oneRecord()).status shouldBe 201
        val again = post(tenant, oneRecord())
        again.status shouldBe 201
        again.body.get("importedCount").asInt() shouldBe 0
        again.body.get("alreadyImportedCount").asInt() shouldBe 1
        stored(tenant) shouldBe Triple(1, 1, 2)
    }

    @Test
    fun `INV-AC-28461 a conflicting record answers 409 without a code and stores nothing, even after a new one`() {
        val tenant = UUID.randomUUID()
        post(tenant, oneRecord()).status shouldBe 201
        val conflicting = record(ack = "ACK-OTHER")
        listOf(body(conflicting), body(record("DOC-NEW", "ACK-NEW"), conflicting)).forEach {
            forget()
            val answer = post(tenant, it)
            withClue(answer.body) { answer.status shouldBe 409 }
            answer.body.has("code") shouldBe false
            answer.body.get("type").asString() shouldBe "about:blank"
            answer.body.has("correlationId") shouldBe true
            answer.body.toString().contains("ACK-OTHER") shouldBe false
            asksOnce()
            stored(tenant) shouldBe Triple(1, 1, 1)
        }
    }

    /** The retention units of [ENTITY] and quarter [period], and the members registered under them. */
    private fun unit(
        tenant: UUID,
        period: String,
    ): Pair<Int, Int> {
        val where = "r.tenant_id = ? and r.entity_ref = '$ENTITY' and r.period_from = '$period'"
        val units = strings("select r.partition_id from evidence.retention_partition r where $where", tenant)
        val members =
            strings(
                "select m.chain_table from evidence.retention_partition_member m " +
                    "join evidence.retention_partition r on r.partition_id = m.partition_id where $where",
                tenant,
            )
        return units.size to members.size
    }

    private fun partitionTables(): Int =
        superuser { c ->
            c.createStatement().use { s ->
                s
                    .executeQuery(
                        "select count(*) from pg_inherits where inhparent = 'evidence.prior_evidence'::regclass",
                    ).use {
                        it.next()
                        it.getInt(1)
                    }
            }
        }

    @Test
    fun `INV-AC-28461 a refused import rolls back the units and members it created for a new quarter`() {
        val tenant = UUID.randomUUID()
        post(tenant, oneRecord()).status shouldBe 201
        // the queries see a unit and its member where an import was committed
        unit(tenant, STORED_QUARTER) shouldBe (1 to 1)
        unit(tenant, NEW_QUARTER) shouldBe (0 to 0)
        val tables = partitionTables()
        val before = stored(tenant)
        val answer = post(tenant, body(record("DOC-NEW", "ACK-NEW", NEW_QUARTER_DATE), record(ack = "ACK-OTHER")))
        withClue(answer.body) { answer.status shouldBe 409 }
        unit(tenant, NEW_QUARTER) shouldBe (0 to 0)
        partitionTables() shouldBe tables
        stored(tenant) shouldBe before
    }

    /** Bodies with a member the schema does not have, a member it requires missing, or a size out of bounds. */
    private fun badMembers(): Map<String, String> =
        mapOf(
            "unknown member" to mapper.writeValueAsString(tree(record()).put("extra", "x")),
            "unknown record member" to body(record().put("extra", "x")),
            "look-alike member" to body(record().put("DocumentNumber", "x")),
            "empty records" to body(),
            "501 records" to body(*Array(TOO_MANY) { record("D-$it", "A-$it") }),
            "no documentNumber" to body(record().also { it.remove("documentNumber") }),
            "null record" to
                mapper.writeValueAsString(tree(record()).also { (it.get("records") as ArrayNode).addNull() }),
            "not json" to "{",
            "array body" to "[]",
        )

    /** Bodies with a value of the wrong type, form or length. */
    private fun badValues(): Map<String, String> =
        mapOf(
            "30 February" to body(record(date = "2026-02-30")),
            "date-time" to body(record(date = "2026-01-15T00:00:00Z")),
            "local date-time" to body(record(date = "2026-01-15T10:00:00")),
            "date as array" to
                body(
                    record().also {
                        it
                            .putArray("transactionDate")
                            .add(2026)
                            .add(1)
                            .add(15)
                    },
                ),
            "number as documentNumber" to body(record().put("documentNumber", 7)),
            "number as priorSolution" to mapper.writeValueAsString(tree(record()).put("priorSolution", 7)),
            "null priorDocUuid" to body(record().putNull("priorDocUuid")),
            "bad priorDocUuid" to body(record().put("priorDocUuid", "not-a-uuid")),
            "empty documentNumber" to body(record(document = "")),
            "long acknowledgementRef" to body(record(ack = "a".repeat(REF_TOO_LONG))),
        )

    @Test
    fun `INV-AC-28461 a body that breaks the request schema answers 400 SRT-001 and stores nothing`() {
        val tenant = UUID.randomUUID()
        (badMembers() + badValues()).forEach { (name, text) ->
            val answer = post(tenant, text)
            withClue("$name: ${answer.body}") {
                answer.status shouldBe 400
                answer.code shouldBe "SRT-001"
            }
        }
        val longEntity = post(tenant, oneRecord(), entity = "E".repeat(ENTITY_TOO_LONG))
        longEntity.status shouldBe 400
        longEntity.code shouldBe "SRT-001"
        stored(tenant) shouldBe Triple(0, 0, 0)
    }

    @Test
    fun `INV-AC-28461 500 records and an upper case priorDocUuid are accepted`() {
        val tenant = UUID.randomUUID()
        val records = Array(MAX_RECORDS) { record("D-$it", "A-$it") }
        records[0].put("priorDocUuid", "0A1B2C3D-0000-4000-8000-00000000ABCD")
        val answer = post(tenant, body(*records))
        withClue(answer.body) { answer.status shouldBe 201 }
        answer.body.get("importedCount").asInt() shouldBe MAX_RECORDS
        evidenceRows(tenant) shouldBe MAX_RECORDS
    }

    @Test
    fun `INV-AC-28461 a missing or malformed Idempotency-Key answers 400 SRT-002 and stores nothing`() {
        val tenant = UUID.randomUUID()
        listOf(null, "not-a-uuid").forEach {
            val answer = post(tenant, oneRecord(), it)
            answer.status shouldBe 400
            answer.code shouldBe "SRT-002"
        }
        stored(tenant) shouldBe Triple(0, 0, 0)
    }

    @Test
    fun `INV-AC-28461 no verified tenant answers 401 SRT-003`() {
        val answer = post(null, oneRecord())
        withClue(answer.body) {
            answer.status shouldBe 401
            answer.code shouldBe "SRT-003"
        }
        recording.asked.size shouldBe 0
    }

    @Test
    fun `INV-AC-28461 a denying or failing authorizer answers 403 SRT-004 and nothing is stored`() {
        val tenant = UUID.randomUUID()
        recording.answer = false
        val denied = post(tenant, oneRecord())
        denied.status shouldBe 403
        denied.code shouldBe "SRT-004"
        asksOnce()
        recording.answer = true
        recording.failure = IllegalStateException("no decision")
        val failed = post(tenant, oneRecord())
        failed.status shouldBe 403
        failed.code shouldBe "SRT-004"
        asksOnce()
        stored(tenant) shouldBe Triple(0, 0, 0)
    }

    @Test
    fun `INV-AC-28461 a revoked grant answers 403 on a replay of the key`() {
        val tenant = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        post(tenant, oneRecord(), key).status shouldBe 201
        asksOnce()
        recording.answer = false
        val replay = post(tenant, oneRecord(), key)
        replay.status shouldBe 403
        replay.code shouldBe "SRT-004"
        replay.body.has("importedCount") shouldBe false
        asksOnce()
        stored(tenant) shouldBe Triple(1, 1, 1)
    }

    @Test
    fun `INV-AC-28461 a key in flight answers 409 SRT-007`() {
        val tenant = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        val first =
            superuser { blocker ->
                blocker.autoCommit = false
                // the first call waits at its first read of the table until the blocker rolls back
                blocker.createStatement().use {
                    it.execute("lock table evidence.prior_evidence in access exclusive mode")
                }
                val running =
                    client.sendAsync(request(ENTITY, tenant, oneRecord(), key), HttpResponse.BodyHandlers.ofString())
                try {
                    awaitBlockedImport()
                    val second = post(tenant, oneRecord(), key)
                    withClue(second.body) {
                        second.status shouldBe 409
                        second.code shouldBe "SRT-007"
                    }
                } finally {
                    blocker.rollback()
                }
                running
            }
        reply(first.get(WAIT_SECONDS, TimeUnit.SECONDS)).status shouldBe 201
        stored(tenant) shouldBe Triple(1, 1, 1)
    }

    /** Returns when a session of the service waits for a lock; fails after [WAIT_SECONDS]. */
    private fun awaitBlockedImport() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        val later = CompletableFuture.delayedExecutor(POLL_MS, TimeUnit.MILLISECONDS)
        var found = false
        while (!found && System.nanoTime() < deadline) {
            found = CompletableFuture.supplyAsync({ aSessionWaits() }, later).get(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        found shouldBe true
    }

    private fun aSessionWaits(): Boolean =
        superuser { c ->
            c.createStatement().use { s ->
                s
                    .executeQuery(
                        "select 1 from pg_stat_activity " +
                            "where usename = 'evidence_runtime' and wait_event_type = 'Lock'",
                    ).use { it.next() }
            }
        }

    @Test
    fun `INV-AC-28461 the rows and the events commit or roll back together`() {
        val tenant = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        val two = body(record("DOC-1"), record("DOC-REFUSED", "ACK-2"))
        execute(
            "create function evidence.t28466_refuse() returns trigger language plpgsql as " +
                "\$\$ begin if new.data::text like '%DOC-REFUSED%' then raise exception 'refused'; " +
                "end if; return new; end \$\$",
            "create trigger t28466_refuse before insert on evidence.outbox " +
                "for each row execute function evidence.t28466_refuse()",
        )
        try {
            // the event of the second record is refused by the database: nothing of the call may remain
            val failed = client.send(request(ENTITY, tenant, two, key), HttpResponse.BodyHandlers.ofString())
            failed.statusCode() shouldBe 500
            stored(tenant) shouldBe Triple(0, 0, 0)
        } finally {
            execute("drop trigger t28466_refuse on evidence.outbox", "drop function evidence.t28466_refuse()")
        }
        post(tenant, two, key).status shouldBe 201
        stored(tenant) shouldBe Triple(2, 2, 1)
    }

    /** Fails closed: an unset property or a missing file is an error, never a skip. */
    private fun schemaText(): String {
        val contracts = checkNotNull(System.getProperty("gst.contract.dir")) { "gst.contract.dir is not set" }
        val file = File(contracts, "schemas/prior-submission-evidence-imported-payload.schema.json")
        check(file.isFile) { "schema file does not exist: $file" }
        return file.readText()
    }

    @Test
    fun `INV-AC-28461 the payload of the outbox row validates against the pinned event schema`() {
        val tenant = UUID.randomUUID()
        post(tenant, oneRecord()).status shouldBe 201
        val schema =
            SchemaRegistry
                .withDefaultDialect(SpecificationVersion.DRAFT_2020_12) {
                    it.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
                }.getSchema(schemaText())

        fun errors(node: JsonNode): List<String> = schema.validate(node).map { it.toString() }
        val data = mapper.readTree(outboxData(tenant).single()) as ObjectNode
        errors(data) shouldBe emptyList()
        data.put("transactionDate", "2026-02-30")
        errors(data).isEmpty() shouldBe false
        data.remove("transactionDate")
        errors(data).isEmpty() shouldBe false
    }

    @Test
    fun `INV-AC-28461 the use case refuses a call the decision of the request does not cover`() {
        val useCase = service.bean(ImportPriorEvidence::class.java)
        val command =
            ImportPriorEvidenceCommand(
                SOLUTION,
                listOf(PriorSubmissionRecordCommand("DOC-1", LocalDate.of(2026, 1, 15), "ACK-1")),
            )

        fun direct(): ImportResult =
            useCase.execute(TenantId(UUID.randomUUID()), Principal(USER, PrincipalKind.HUMAN), ENTITY, command)
        direct() shouldBe ImportResult.Forbidden
        post(UUID.randomUUID(), oneRecord()).status shouldBe 201
        // the decision of an answered request is not left behind for a later call
        direct() shouldBe ImportResult.Forbidden
    }

    @Test
    fun `INV-AC-28461 the decision held for the use case covers the exact question on its thread only`() {
        val call = service.bean(PermittedPriorEvidenceCall::class.java)
        val tenant = TenantId(UUID.randomUUID())
        val principal = Principal(USER, PrincipalKind.HUMAN)

        fun asks(
            asTenant: TenantId = tenant,
            asPrincipal: Principal = principal,
            entity: String = ENTITY,
            key: String = PERMISSION,
        ): Boolean = call.authorizer.permitted(asTenant, asPrincipal, entity, key)
        call.during(tenant, principal, ENTITY, PERMISSION) {
            asks() shouldBe true
            asks(asTenant = TenantId(UUID.randomUUID())) shouldBe false
            asks(asPrincipal = Principal("u-other", PrincipalKind.HUMAN)) shouldBe false
            asks(entity = OTHER_ENTITY) shouldBe false
            asks(key = "$PERMISSION.other") shouldBe false
            CompletableFuture.supplyAsync { asks() }.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe false
        }
        asks() shouldBe false
        runCatching { call.during(tenant, principal, ENTITY, PERMISSION) { error("the block fails") } }
        asks() shouldBe false
    }

    @Test
    fun `INV-AC-28461 the composed service holds one use case and the replica authorizer`(
        @TempDir mounts: Path,
    ) {
        service.beansOf(ImportPriorEvidence::class.java).size shouldBe 1
        service.beansOf(PriorEvidenceAuthorizer::class.java).size shouldBe 1
        // the same composition without the recording fake (TPL-18)
        System.clearProperty(RecordingAuthorizerBeans.PROPERTY)
        try {
            EvidenceContext.offline(mounts).run { context ->
                context.getBeansOfType(ImportPriorEvidence::class.java).size shouldBe 1
                context
                    .getBeansOfType(PriorEvidenceAuthorizer::class.java)
                    .values
                    .single()
                    .shouldBeInstanceOf<ReplicaPriorEvidenceAuthorizer>()
            }
        } finally {
            System.setProperty(RecordingAuthorizerBeans.PROPERTY, "true")
        }
    }

    /** A file at the repository root, the parent of the module the test runs in; a missing file is an error. */
    private fun rootLines(name: String): List<String> {
        val file = File(File(System.getProperty("user.dir")).parentFile, name)
        check(file.isFile) { "$file does not exist" }
        return file.readLines()
    }

    @Test
    fun `INV-AC-28461 operations tsv assigns the operation and its channel to the task and to no other row`() {
        val rows = rootLines("operations.tsv").map { it.split('\t') }
        val topic = "gst.evidence.prior-submission-evidence-imported.v1"
        rows.filter { it.getOrNull(1) == "importPriorEvidence" } shouldBe
            listOf(listOf("operation", "importPriorEvidence", TASK))
        rows.filter { it.getOrNull(1) == topic } shouldBe listOf(listOf("channel", topic, TASK))
        rows.count { it.getOrNull(2) == TASK } shouldBe 2
        rootLines("done-tasks.txt").count { it == TASK } shouldBe 1
    }

    private val tenantOfGrant = TenantId(UUID.randomUUID())
    private val caller = Principal(USER, PrincipalKind.HUMAN)
    private val fixed: Clock = Clock.fixed(Instant.parse("2026-03-10T20:00:00Z"), ZoneOffset.UTC)

    /** Only the import key has a holder, a holder of this test and no role of the product. */
    private val keyOnly =
        OperationRoleMap { if (it == PERMISSION) mapOf(HOLDER to CellAllowance.PERMITTED) else emptyMap() }

    private fun granted(replica: AuthorityReplica): AuthorityReplica {
        val grant = RoleGrant(HOLDER, GrantScope.ENTITY, ENTITY, Instant.EPOCH)
        val grantRecord = AuthorityRecord.RoleGrantRecord("grant-1", RoleGrantState.ACTIVE, grant)
        replica.accept(AuthorityChanged(tenantOfGrant, USER, 1, grantRecord))
        replica.onSnapshotComplete(1)
        replica.observeHead(1)
        return replica
    }

    @Test
    fun `INV-AC-28461 the replica authorizer permits only the granted key on the granted entity of its tenant`() {
        val authorizer = ReplicaPriorEvidenceAuthorizer(granted(AuthorityReplica(fixed, keyOnly)), fixed)
        authorizer.permitted(tenantOfGrant, caller, ENTITY, PERMISSION) shouldBe true
        authorizer.permitted(tenantOfGrant, caller, OTHER_ENTITY, PERMISSION) shouldBe false
        authorizer.permitted(tenantOfGrant, caller, ENTITY, "$PERMISSION.other") shouldBe false
        authorizer.permitted(TenantId(UUID.randomUUID()), caller, ENTITY, PERMISSION) shouldBe false
        val other = Principal("u-other", PrincipalKind.HUMAN)
        authorizer.permitted(tenantOfGrant, other, ENTITY, PERMISSION) shouldBe false
    }

    @Test
    fun `INV-AC-28461 the replica authorizer refuses an allow that is not local and a failing decision`() {
        // no version received: the replica asks the fallback, which allows; that answer is not LOCAL
        var asked = 0
        val allowing =
            ReplicaFallback<AuthorizationRequest, AuthorityVerdict> { _, _ ->
                asked++
                FallbackResult.Found(AuthorityVerdict(true))
            }
        val remote = AuthorityReplica(fixed, keyOnly, fallback = allowing)
        ReplicaPriorEvidenceAuthorizer(remote, fixed)
            .permitted(tenantOfGrant, caller, ENTITY, PERMISSION) shouldBe false
        asked shouldBe 1
        val failing = OperationRoleMap { error("the role map is not readable") }
        ReplicaPriorEvidenceAuthorizer(granted(AuthorityReplica(fixed, failing)), fixed)
            .permitted(tenantOfGrant, caller, ENTITY, PERMISSION) shouldBe false
    }

    private companion object {
        /** The expected key, written out so that another key in the production code fails the cases. */
        const val PERMISSION = "migration-cutover.record"
        const val HOLDER = "prior-evidence.test-holder"
        const val USER = "u-importer"
        const val ENTITY = "ENT-A"
        const val OTHER_ENTITY = "ENT-B"
        const val SOLUTION = "LEGACY"
        const val STORED_QUARTER = "2026-Q1"
        const val NEW_QUARTER = "2025-Q3"
        const val NEW_QUARTER_DATE = "2025-08-01"
        const val TASK = "INV-T-28466"
        const val MAX_RECORDS = 500
        const val TOO_MANY = 501
        const val REF_TOO_LONG = 101
        const val ENTITY_TOO_LONG = 41
        const val WAIT_SECONDS = 20L
        const val POLL_MS = 50L
        const val MICROS = 1_000_000L
        const val NANOS_PER_MICRO = 1_000
    }
}
