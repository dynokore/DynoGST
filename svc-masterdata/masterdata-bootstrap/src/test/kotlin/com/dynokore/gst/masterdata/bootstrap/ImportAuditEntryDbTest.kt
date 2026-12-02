package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.application.rate.RateStore
import com.dynokore.gst.masterdata.application.rate.SaveResult
import com.dynokore.gst.masterdata.domain.rate.ExchangeRate
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriteFailed
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.configresolver.PolicyReader
import com.dynokore.platform.configresolver.PolicyScope
import com.dynokore.platform.configresolver.PolicySource
import com.dynokore.platform.configresolver.ResolvedSetting
import com.dynokore.platform.configresolver.ScopeLevel
import com.dynokore.platform.configresolver.SelectedOption
import com.dynokore.platform.configresolver.VariationPointKey
import com.dynokore.platform.outboxandqueue.Envelope
import com.dynokore.platform.outboxandqueue.EventContext
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val IMPORT_RATES = "importRates"
private const val IMPORT_COUNTERPARTIES = "importCounterparties"
private const val SOURCE = "MAS"
private const val BIG = 5000

/** The service's own audit writer, wrapped: when armed it appends its outbox row and then fails, as an insert would. */
private class FailingAudit(
    private val delegate: AuditWriter,
    private val armed: AtomicBoolean,
) : AuditWriter {
    override fun record(
        entry: AuditEntry,
        context: EventContext,
    ): Envelope {
        val written = delegate.record(entry, context)
        if (armed.get()) throw AuditWriteFailed(IllegalStateException("audit write made to fail"))
        return written
    }
}

/** VP-24 of an entity on a date as tenancy-svc's election feed fills it; any other question goes to the real reader. */
private class AuditElectionReader(
    private val real: PolicyReader,
    private val elected: Map<String, String>,
) : PolicyReader by real {
    override fun resolve(
        key: VariationPointKey,
        scope: PolicyScope,
        at: LocalDate,
    ): ResolvedSetting {
        val source = if (key.value == "VP-24") scope.entity?.let { elected[it] } else null
        return if (source == null) {
            real.resolve(key, scope, at)
        } else {
            ResolvedSetting(
                key,
                at,
                listOf(SelectedOption("APPROVED_SOURCE", """{"source":"$source","basis":"DAILY"}""")),
                PolicySource.Override(ScopeLevel.ENTITY, scope.entity.orEmpty(), UUID.randomUUID()),
            )
        }
    }
}

/** Delays `RateStore.save` of one source, so that a load outlasts the wait of the long command (API-17). */
private class AuditDelayedStore(
    private val real: RateStore,
    private val delays: Map<String, Long>,
) : RateStore by real {
    override fun save(rate: ExchangeRate): SaveResult {
        delays[rate.source]?.let { Thread.sleep(it) }
        return real.save(rate)
    }
}

private data class ImportAuditRow(
    val subject: String,
    val data: JsonNode,
) {
    fun member(name: String): String? = data.get(name)?.asString()
}

private data class ImportReply(
    val status: Int,
    val body: String,
    val location: String?,
)

/**
 * INV-AC-30523 (INV-T-30524, INV-REQ-2588): the audit entries of `importRates` and `importCounterparties` over HTTP,
 * through the real application context, the service's own audit writer and a real PostgreSQL; the outbox, version and
 * rate rows are read from the database.
 */
@Suppress("LargeClass") // one class for the two operations of one criterion
internal class ImportAuditEntryDbTest {
    private val mapper = JsonMapper.builder().build()
    private val elections = ConcurrentHashMap<String, String>()
    private val saveDelays = ConcurrentHashMap<String, Long>()
    private val now = Instant.parse("2026-01-01T00:00:00Z")

    private val prefix = "/internal/v1/masterdata"
    private val auditFails = AtomicBoolean(false)

    private fun runAudit(block: (RegistryEnv) -> Unit) =
        runRegistry(
            customize = { it.withBean(BeanPostProcessor::class.java, { faults() }) },
        ) { env -> block(env) }

    private fun faults(): BeanPostProcessor =
        object : BeanPostProcessor {
            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any =
                when {
                    bean is AuditWriter && bean !is FailingAudit -> FailingAudit(bean, auditFails)
                    bean is PolicyReader && bean !is AuditElectionReader -> AuditElectionReader(bean, elections)
                    bean is RateStore && bean !is AuditDelayedStore -> AuditDelayedStore(bean, saveDelays)
                    else -> bean
                }
        }

    // ---- HTTP -----------------------------------------------------------------------------------------------

    private fun RegistryEnv.send(
        method: String,
        path: String,
        actor: String = OPERATOR,
        body: String? = null,
        key: String = UUID.randomUUID().toString(),
    ): ImportReply =
        ce.inTenant(actor) {
            val request =
                if (method == "POST") {
                    MockMvcRequestBuilders
                        .post(path)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body ?: "{}")
                } else {
                    MockMvcRequestBuilders.get(path)
                }
            val response =
                MockMvcBuilders
                    .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                    .build()
                    .perform(request)
                    .andReturn()
                    .response
            ImportReply(response.status, response.contentAsString, response.getHeader("Location"))
        }

    /** A call whose exception out of the dispatcher is a failed call too. */
    private fun RegistryEnv.sendOrFail(
        path: String,
        body: String,
        key: String,
    ): Int = runCatching { send("POST", path, body = body, key = key) }.getOrNull()?.status ?: 500

    private fun json(text: String): JsonNode = mapper.readTree(text)

    /** The id of a finished dry run: 200 at once, or 202 and then its stored state read until it is not RUNNING. */
    private fun RegistryEnv.settled(
        reply: ImportReply,
        path: String,
        actor: String = OPERATOR,
    ): String {
        assertThat(reply.status).describedAs(reply.body).isIn(200, 202)
        val id = json(reply.body).get("dryRunId").asString()
        repeat(WAIT_POLLS) {
            val state =
                if (reply.status == 200) {
                    "SUCCEEDED"
                } else {
                    json(send("GET", "$path/$id", actor).body).get("state").asString()
                }
            if (state != "RUNNING") {
                assertThat(state).isEqualTo("SUCCEEDED")
                return id
            }
            Thread.sleep(POLL_MILLIS)
        }
        error("the dry run did not finish")
    }

    private fun RegistryEnv.awaitFinished(reply: ImportReply): ImportReply {
        if (reply.status != 202) return reply
        val location = checkNotNull(reply.location)
        repeat(WAIT_POLLS) {
            val status = send("GET", location)
            val state = json(status.body).get("state").asString()
            if (state != "RUNNING") {
                assertThat(state).isEqualTo("SUCCEEDED")
                return reply
            }
            Thread.sleep(POLL_MILLIS)
        }
        error("the import did not finish")
    }

    // ---- database -------------------------------------------------------------------------------------------

    private fun RegistryEnv.audits(): List<ImportAuditRow> =
        BoundaryFixture.asSuperuser { c ->
            c
                .createStatement()
                .executeQuery(
                    "select subject, data::text from masterdata.outbox " +
                        "where tenant_id = '${ce.tenant}'::uuid and type like '%.AuditEntryRecorded.%' " +
                        "and data->>'action' in ('$IMPORT_RATES', '$IMPORT_COUNTERPARTIES') order by seq",
                ).use { rs ->
                    val out = mutableListOf<ImportAuditRow>()
                    while (rs.next()) out += ImportAuditRow(rs.getString(1), mapper.readTree(rs.getString(2)))
                    out
                }
        }

    private fun RegistryEnv.outboxOf(type: String): Int =
        count("select count(*) from masterdata.outbox where tenant_id = '{tenant}'::uuid and type like '%$type%'")

    private fun RegistryEnv.versions(where: String = "true"): Int =
        count("select count(*) from masterdata.counterparty_version where tenant_id = '{tenant}'::uuid and $where")

    private fun RegistryEnv.cpImports(state: String): Int =
        count(
            "select count(*) from masterdata.counterparty_import where tenant_id = '{tenant}'::uuid " +
                "and state = '$state'",
        )

    private fun RegistryEnv.rateImports(state: String): Int =
        count("select count(*) from masterdata.rate_import where tenant_id = '{tenant}'::uuid and state = '$state'")

    private fun RegistryEnv.rates(where: String = "true"): Int =
        count("select count(*) from masterdata.exchange_rate where tenant_id = '{tenant}'::uuid and $where")

    private fun assertEntry(
        row: ImportAuditRow,
        action: String,
        scope: String,
        reason: String,
        importId: String,
    ) {
        assertThat(row.member("actor")).isEqualTo(OPERATOR)
        assertThat(row.member("action")).isEqualTo(action)
        assertThat(row.member("scope")).isEqualTo(scope)
        assertThat(row.member("reason")).isEqualTo(reason)
        assertThat(row.subject).isEqualTo(importId)
    }

    // ---- counterparties -------------------------------------------------------------------------------------

    private fun hash(seed: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(seed.toByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun uen(n: Int) = "%08d".format(Locale.ROOT, n) + "X"

    private fun cpRow(
        ref: String,
        uen: String,
        name: String,
    ) = """{"counterpartyRef":"$ref","uen":"$uen","legalName":"$name","addressLine1":"1 Raffles Place",""" +
        """"postalCode":"048616"}"""

    private class Run(
        val entity: String,
        val dryRunId: String,
        val fileHash: String,
        val rows: Int,
    ) {
        fun body(entityRef: String = entity) =
            """{"entityRef":"$entityRef","dryRunId":"$dryRunId","fileHash":"$fileHash","rowCount":$rows,""" +
                """"providedBy":"MIGRATED"}"""
    }

    private fun RegistryEnv.dryRunOf(
        entity: String,
        seed: String,
        rows: List<String>,
    ): Run {
        val file = hash(seed)
        val body = """{"fileHash":"$file","rowCount":${rows.size},"rows":[${rows.joinToString(",")}]}"""
        val reply = send("POST", "$prefix/counterparties/import/dry-runs", body = body)
        val id = settled(reply, "$prefix/counterparties/import/dry-runs")
        return Run(entity, id, file, rows.size)
    }

    private fun RegistryEnv.applyCp(
        run: Run,
        key: String = UUID.randomUUID().toString(),
        entityRef: String = run.entity,
    ): ImportReply = send("POST", "$prefix/counterparties/import", body = run.body(entityRef), key = key)

    private fun importIdOf(reply: ImportReply): String =
        reply.location?.substringAfterLast('/') ?: json(reply.body).get("importId").asString()

    @Test
    fun `INV-AC-30523 importCounterparties creating records only adds one entry with no prior state`() =
        runAudit { env ->
            val entity = env.entity()
            val rows = listOf(cpRow("C-NEW-1", uen(1), "ONE"), cpRow("C-NEW-2", uen(2), "TWO"))
            val run = env.dryRunOf(entity, "create", rows)
            val reply = env.applyCp(run, key = "6F9619FF-8B86-4D01-B42D-00C04FC964FF", entityRef = "  $entity ")
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            val row = env.audits().single()
            assertEntry(row, IMPORT_COUNTERPARTIES, entity, "6f9619ff-8b86-4d01-b42d-00c04fc964ff", importIdOf(reply))
            assertThat(row.data.has("priorState")).isFalse()
            assertThat(env.versions()).isEqualTo(2)
            assertThat(env.cpImports("SUCCEEDED")).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 importCounterparties that supersedes adds one entry naming each earlier version and no name`() =
        runAudit { env ->
            val entity = env.entity()
            val firstRows = listOf(cpRow("C-OLD-1", uen(11), "FIRST NAME"), cpRow("C-NEW-9", uen(12), "FRESH"))
            val first = env.dryRunOf(entity, "s1", firstRows)
            assertThat(env.applyCp(first).status).isEqualTo(201)
            val secondRows = listOf(cpRow("C-OLD-1", uen(11), "SECOND NAME"), cpRow("C-NEW-8", uen(13), "OTHER"))
            val second = env.dryRunOf(entity, "s2", secondRows)
            val key = UUID.randomUUID().toString()
            val reply = env.applyCp(second, key)
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            assertThat(env.audits()).hasSize(2)
            val row = env.audits().last()
            assertEntry(row, IMPORT_COUNTERPARTIES, entity, key, importIdOf(reply))
            assertThat(row.data.get("priorState"))
                .isEqualTo(json("""{"previous":[{"counterparty":"C-OLD-1","version":1}]}"""))
            assertThat(row.data.toString()).doesNotContain("FIRST NAME", "SECOND NAME", "1 Raffles Place", uen(11))
            // the named earlier record is the first load, as the fixture has it
            val old = "party_ref = 'C-OLD-1' and "
            assertThat(env.versions(old + "party_version = 1 and legal_name = 'FIRST NAME'")).isEqualTo(1)
            assertThat(env.versions(old + "party_version = 2 and legal_name = 'SECOND NAME'")).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 counterparties an apply that appends no version writes one entry keyed by the import id`() =
        runAudit { env ->
            val entity = env.entity()
            val rows = listOf(cpRow("C-DUP-1", uen(21), "DUP ONE"), cpRow("C-DUP-2", uen(22), "DUP TWO"))
            assertThat(env.applyCp(env.dryRunOf(entity, "dup1", rows)).status).isEqualTo(201)
            val versionsBefore = env.versions()
            // the UENs are held under other references: every row of this dry run is a duplicate, no version appended
            val clash = listOf(cpRow("C-DUP-3", uen(21), "DUP ONE"), cpRow("C-DUP-4", uen(22), "DUP TWO"))
            val key = UUID.randomUUID().toString()
            val reply = env.applyCp(env.dryRunOf(entity, "dup2", clash), key)
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            assertThat(env.versions()).isEqualTo(versionsBefore)
            assertThat(env.audits()).hasSize(2)
            val row = env.audits().last()
            val importId = json(reply.body).get("importId").asString()
            assertEntry(row, IMPORT_COUNTERPARTIES, entity, key, importId)
            assertThat(row.subject).isEqualTo(importId)
            assertThat(row.data.has("priorState")).isFalse()
            assertThat(env.cpImports("SUCCEEDED")).isEqualTo(2)
            assertThat(
                env.count(
                    "select count(*) from masterdata.counterparty_import where tenant_id = '{tenant}'::uuid " +
                        "and import_id = '$importId' and state = 'SUCCEEDED'",
                ),
            ).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 importCounterparties of 5000 rows that each supersede adds one entry with 5000 prior items`() =
        runAudit { env ->
            val entity = env.entity()
            val tag = UUID.randomUUID().toString().take(8)

            fun rows(name: String) = (1..BIG).map { cpRow("C$tag-$it", uen(it), "$name $it") }
            assertThat(env.awaitFinished(env.applyCp(env.dryRunOf(entity, "b1", rows("OLD")))).status).isIn(201, 202)
            val second = env.dryRunOf(entity, "b2", rows("NEW"))
            val key = UUID.randomUUID().toString()
            val reply = env.awaitFinished(env.applyCp(second, key))
            assertThat(reply.status).isIn(201, 202)
            val row = env.audits().last()
            assertThat(env.audits()).hasSize(2)
            assertEntry(row, IMPORT_COUNTERPARTIES, entity, key, importIdOf(reply))
            val previous =
                row.data
                    .get("priorState")
                    .get("previous")
                    .values()
            assertThat(previous).hasSize(BIG)
            assertThat(previous.map { it.get("counterparty").asString() to it.get("version").asInt() }.toSet())
                .isEqualTo((1..BIG).map { "C$tag-$it" to 1 }.toSet())
            assertThat(env.versions("party_version = 1 and legal_name like 'OLD %'")).isEqualTo(BIG)
            assertThat(env.versions("party_version = 2 and legal_name like 'NEW %'")).isEqualTo(BIG)
        }

    @Test
    fun `INV-AC-30523 a refused importCounterparties adds no entry`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "refused", listOf(cpRow("C-R-1", uen(21), "REFUSED")))
            val noPermission = env.send("POST", "$prefix/counterparties/import", "IDN-NOBODY", run.body())
            val unknown = run.body().replace(run.dryRunId, "DRY-unknown")
            val noDryRun = env.send("POST", "$prefix/counterparties/import", body = unknown)
            val noEntity = env.send("POST", "$prefix/counterparties/import", body = run.body("  "))
            assertThat(listOf(noPermission.status, noDryRun.status, noEntity.status)).isEqualTo(listOf(403, 422, 400))
            assertThat(env.audits()).isEmpty()
            assertThat(env.versions()).isZero()
        }

    @Test
    fun `INV-AC-30523 a failing audit write in importCounterparties commits no version or event, fails the record`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "fail", listOf(cpRow("C-F-1", uen(31), "FAILING")))
            auditFails.set(true)
            try {
                assertThat(env.sendOrFail("$prefix/counterparties/import", run.body(), UUID.randomUUID().toString()))
                    .isGreaterThanOrEqualTo(500)
            } finally {
                auditFails.set(false)
            }
            assertThat(env.versions()).isZero()
            assertThat(env.outboxOf("MasterDataResolved")).isZero()
            assertThat(env.audits()).isEmpty()
            assertThat(env.cpImports("FAILED")).isEqualTo(1)
            assertThat(env.cpImports("SUCCEEDED")).isZero()
        }

    @Test
    fun `INV-AC-30523 importCounterparties answered still running adds its one entry when the load commits`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "late", listOf(cpRow("C-L-1", uen(41), "LATE")))
            ImportFault.delayMillis[entity] = LATE_MILLIS * 3
            try {
                val key = UUID.randomUUID().toString()
                val reply = env.applyCp(run, key)
                assertThat(reply.status).isEqualTo(202)
                assertThat(env.audits()).isEmpty()
                env.awaitFinished(reply)
                val row = env.audits().single()
                assertEntry(row, IMPORT_COUNTERPARTIES, entity, key, importIdOf(reply))
                assertThat(row.data.has("priorState")).isFalse()
                assertThat(env.cpImports("SUCCEEDED")).isEqualTo(1)
            } finally {
                ImportFault.delayMillis.remove(entity)
            }
        }

    @Test
    fun `INV-AC-30523 a repeat of a succeeded importCounterparties adds one entry with no prior state`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "repeat", listOf(cpRow("C-P-1", uen(51), "REPEAT")))
            val first = env.applyCp(run)
            assertThat(first.status).isEqualTo(201)
            assertThat(env.audits()).hasSize(1)
            val key = UUID.randomUUID().toString()
            val repeat = env.applyCp(run, key)
            assertThat(repeat.status).isEqualTo(201)
            assertThat(env.audits()).hasSize(2)
            val row = env.audits().last()
            assertEntry(row, IMPORT_COUNTERPARTIES, entity, key, importIdOf(first))
            assertThat(row.data.has("priorState")).isFalse()
            assertThat(env.versions()).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 a repeat of a still running importCounterparties adds one entry and the load adds its own`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "repeat-late", listOf(cpRow("C-PL-1", uen(61), "REPEAT LATE")))
            ImportFault.delayMillis[entity] = LATE_MILLIS * 3
            try {
                val first = env.applyCp(run)
                assertThat(first.status).isEqualTo(202)
                val key = UUID.randomUUID().toString()
                assertThat(env.applyCp(run, key).status).isEqualTo(202)
                assertThat(env.audits()).hasSize(1)
                assertThat(env.audits().single().member("reason")).isEqualTo(key)
                assertThat(
                    env
                        .audits()
                        .single()
                        .data
                        .has("priorState"),
                ).isFalse()
                env.awaitFinished(first)
                assertThat(env.audits()).hasSize(2)
            } finally {
                ImportFault.delayMillis.remove(entity)
            }
        }

    @Test
    fun `INV-AC-30523 a repeat of a failed importCounterparties adds no entry and keeps its error answer`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "repeat-failed", listOf(cpRow("C-PF-1", uen(71), "REPEAT FAILED")))
            ImportFault.failing += entity
            try {
                assertThat(env.applyCp(run).status).isEqualTo(500)
            } finally {
                ImportFault.failing -= entity
            }
            val repeat = env.applyCp(run)
            assertThat(repeat.status).isEqualTo(500)
            assertThat(env.audits()).isEmpty()
            assertThat(env.cpImports("FAILED")).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 a repeat whose audit write fails fails the call and leaves the import record unchanged`() =
        runAudit { env ->
            val entity = env.entity()
            val run = env.dryRunOf(entity, "repeat-audit", listOf(cpRow("C-PA-1", uen(81), "REPEAT AUDIT")))
            assertThat(env.applyCp(run).status).isEqualTo(201)
            val recordBefore =
                env.count(
                    "select count(*) from masterdata.counterparty_import where tenant_id = '{tenant}'::uuid " +
                        "and state = 'SUCCEEDED' and applied_count = 1",
                )
            auditFails.set(true)
            try {
                assertThat(env.sendOrFail("$prefix/counterparties/import", run.body(), UUID.randomUUID().toString()))
                    .isGreaterThanOrEqualTo(500)
            } finally {
                auditFails.set(false)
            }
            assertThat(env.audits()).hasSize(1)
            assertThat(recordBefore).isEqualTo(1)
            assertThat(env.cpImports("SUCCEEDED")).isEqualTo(1)
            assertThat(env.versions()).isEqualTo(1)
        }

    // ---- rates ----------------------------------------------------------------------------------------------

    private fun rateBody(
        entity: String,
        dates: List<LocalDate>,
        rate: String = "1.35",
    ): String {
        val from = dates.minOrNull() ?: LocalDate.now()
        val rows = dates.joinToString(",") { """{"currency":"USD","date":"$it","rate":$rate}""" }
        return """{"source":"$SOURCE","dateRange":{"from":"$from","to":"${dates.maxOrNull() ?: from}"},""" +
            """"currencyPairs":["USD/SGD"],"rowCount":${dates.size},"rows":[$rows],"entityRef":"$entity"}"""
    }

    private fun RegistryEnv.dryRunRates(
        body: String,
        actor: String = OPERATOR,
    ): String {
        val reply = send("POST", "$prefix/exchange-rates/import/dry-runs", actor, body)
        return settled(reply, "$prefix/exchange-rates/import/dry-runs", actor)
    }

    private fun RegistryEnv.applyRates(
        body: String,
        key: String = UUID.randomUUID().toString(),
        actor: String = OPERATOR,
        reviewed: Boolean = true,
    ): ImportReply {
        val named = if (reviewed) """{"dryRunId":"${dryRunRates(body)}",""" + body.removePrefix("{") else body
        return send("POST", "$prefix/exchange-rates/import", actor, named, key)
    }

    private fun RegistryEnv.ratesSetUp(): Pair<String, LocalDate> {
        val d0 = businessDate()
        val entity = entity()
        elections[entity] = SOURCE
        approvePlatformPack(d0, now, SOURCE)
        return entity to d0
    }

    @Test
    fun `INV-AC-30523 importRates creating records only adds one entry with no prior state`() =
        runAudit { env ->
            val (entity, d0) = env.ratesSetUp()
            val key = "6F9619FF-8B86-4D01-B42D-00C04FC964FF"
            val reply = env.applyRates(rateBody("  $entity ", listOf(d0.plusDays(1), d0.plusDays(2))), key)
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            val row = env.audits().single()
            assertEntry(row, IMPORT_RATES, entity, "6f9619ff-8b86-4d01-b42d-00c04fc964ff", importIdOf(reply))
            assertThat(row.data.has("priorState")).isFalse()
            assertThat(env.rates("source = '$SOURCE'")).isEqualTo(2)
            assertThat(env.outboxOf("ReferenceRateLoaded")).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 importRates superseding adds one entry with the lowest superseded revision per date`() =
        runAudit { env ->
            val (entity, d0) = env.ratesSetUp()
            val day1 = d0.plusDays(1)
            val day2 = d0.plusDays(2)
            assertThat(env.applyRates(rateBody(entity, listOf(day1), "1.31")).status).isEqualTo(201)
            assertThat(env.applyRates(rateBody(entity, listOf(day1), "1.32")).status).isEqualTo(201)
            val key = UUID.randomUUID().toString()
            val reply = env.applyRates(rateBody(entity, listOf(day1, day2), "1.33"), key)
            assertThat(reply.status).describedAs(reply.body).isEqualTo(201)
            assertThat(env.audits()).hasSize(3)
            val row = env.audits().last()
            assertEntry(row, IMPORT_RATES, entity, key, importIdOf(reply))
            assertThat(row.data.get("priorState"))
                .isEqualTo(json("""{"source":"$SOURCE","previous":[{"currency":"USD","date":"$day1","revision":2}]}"""))
            assertThat(row.data.toString()).doesNotContain("1.31", "1.32", "1.33")
            // the named earlier record is the revision below the stored one, with the fixture value
            assertThat(env.rates("rate_date = '$day1' and revision = 2 and rate = 1.32")).isEqualTo(1)
            assertThat(env.rates("rate_date = '$day1' and revision = 3 and rate = 1.33")).isEqualTo(1)
        }

    @Test
    fun `INV-AC-30523 importRates of 5000 rows that each supersede adds one entry with 5000 prior items`() =
        runAudit { env ->
            val (entity, d0) = env.ratesSetUp()
            val dates = (1..BIG).map { d0.plusDays(it.toLong()) }
            assertThat(env.awaitFinished(env.applyRates(rateBody(entity, dates, "1.31"))).status).isIn(201, 202)
            val key = UUID.randomUUID().toString()
            val reply = env.awaitFinished(env.applyRates(rateBody(entity, dates, "1.32"), key))
            assertThat(reply.status).isIn(201, 202)
            assertThat(env.audits()).hasSize(2)
            val row = env.audits().last()
            assertEntry(row, IMPORT_RATES, entity, key, importIdOf(reply))
            val previous =
                row.data
                    .get("priorState")
                    .get("previous")
                    .values()
            assertThat(previous).hasSize(BIG)
            assertThat(previous.map { it.get("date").asString() to it.get("revision").asInt() }.toSet())
                .isEqualTo(dates.map { it.toString() to 1 }.toSet())
            assertThat(env.rates("revision = 1 and rate = 1.31")).isEqualTo(BIG)
            assertThat(env.rates("revision = 2 and rate = 1.32")).isEqualTo(BIG)
        }

    @Test
    fun `INV-AC-30523 a refused importRates adds no entry`() =
        runAudit { env ->
            val (entity, d0) = env.ratesSetUp()
            val body = rateBody(entity, listOf(d0.plusDays(1)))
            val noPermission = env.send("POST", "$prefix/exchange-rates/import", "IDN-NOBODY", body)
            val noDryRun = env.applyRates(body, reviewed = false)
            val notElected = env.send("POST", "$prefix/exchange-rates/import", body = body.replace(SOURCE, "OTH"))
            assertThat(listOf(noPermission.status, noDryRun.status, notElected.status)).isEqualTo(listOf(403, 422, 422))
            assertThat(env.audits()).isEmpty()
            assertThat(env.rates()).isZero()
        }

    @Test
    fun `INV-AC-30523 a failing audit write during importRates commits no rate or event and fails the record`() =
        runAudit { env ->
            val (entity, d0) = env.ratesSetUp()
            val body = rateBody(entity, listOf(d0.plusDays(1)))
            val dryRunId = env.dryRunRates(body)
            auditFails.set(true)
            try {
                val named = """{"dryRunId":"$dryRunId",""" + body.removePrefix("{")
                assertThat(env.sendOrFail("$prefix/exchange-rates/import", named, UUID.randomUUID().toString()))
                    .isGreaterThanOrEqualTo(500)
            } finally {
                auditFails.set(false)
            }
            assertThat(env.rates()).isZero()
            assertThat(env.outboxOf("ReferenceRateLoaded")).isZero()
            assertThat(env.audits()).isEmpty()
            assertThat(env.rateImports("FAILED")).isEqualTo(1)
            assertThat(env.rateImports("SUCCEEDED")).isZero()
        }

    @Test
    fun `INV-AC-30523 importRates answered still running adds its one entry when the load commits`() =
        runAudit { env ->
            val (entity, d0) = env.ratesSetUp()
            saveDelays[SOURCE] = LATE_MILLIS * 3
            try {
                val key = UUID.randomUUID().toString()
                val reply = env.applyRates(rateBody(entity, listOf(d0.plusDays(1))), key)
                assertThat(reply.status).isEqualTo(202)
                assertThat(env.audits()).isEmpty()
                env.awaitFinished(reply)
                val row = env.audits().single()
                assertEntry(row, IMPORT_RATES, entity, key, importIdOf(reply))
                assertThat(row.data.has("priorState")).isFalse()
            } finally {
                saveDelays.remove(SOURCE)
            }
        }

    private companion object {
        const val WAIT_POLLS = 600
        const val POLL_MILLIS = 250L
        const val LATE_MILLIS = 3500L
    }
}
