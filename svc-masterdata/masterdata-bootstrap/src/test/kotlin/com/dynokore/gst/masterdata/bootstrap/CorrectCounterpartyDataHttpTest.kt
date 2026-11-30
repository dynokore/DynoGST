package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.application.counterparty.RecordCommand
import com.dynokore.gst.masterdata.application.counterparty.RecordCounterparty
import com.dynokore.gst.masterdata.domain.counterparty.CounterpartyChange
import com.dynokore.gst.masterdata.domain.counterparty.PartyRef
import com.dynokore.gst.masterdata.domain.counterparty.PostalAddress
import com.dynokore.gst.masterdata.domain.counterparty.WriteOrigin
import com.dynokore.platform.auditlog.AuditEntry
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.EntityRef
import com.dynokore.platform.outboxandqueue.EventContext
import com.dynokore.platform.serviceruntime.http.IdempotencyStore
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipal
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TenantId
import jakarta.servlet.Filter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private val CORRECTION_TENANT = TenantId(UUID.randomUUID())
private const val OLD_NAME = "Old Legal Name Pte Ltd"
private const val NEW_NAME = "New Legal Name Pte Ltd"
private const val LATER_NAME = "Later Legal Name Pte Ltd"
private const val DEFAULT_REASON = "The data subject asked"

// the surrounding spaces prove that the text is recorded as sent
private const val FIRST_REASON = "  The registered name was misspelt at onboarding  "
private const val SECOND_REASON = "A certificate of the change of name was received"
private const val AUDIT_EVENT_TYPE = "com.dynokore.gst.platform.AuditEntryRecorded.v1"
private val CASE_ID: UUID = UUID.fromString("3f2b8c1e-5d4a-4c7e-9b1a-2e6f0a7d9c11")

/** A hook run before each audit write of the context, to fail it or hold it open (test side only). */
private object AuditHook {
    @Volatile
    var before: (() -> Unit)? = null

    fun processor(): BeanPostProcessor =
        object : BeanPostProcessor {
            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any = if (bean is AuditWriter && bean !is HookedAuditWriter) HookedAuditWriter(bean) else bean
        }
}

private class HookedAuditWriter(
    private val delegate: AuditWriter,
) : AuditWriter {
    override fun record(
        entry: AuditEntry,
        context: EventContext,
    ) = delegate.also { AuditHook.before?.invoke() }.record(entry, context)
}

/**
 * INV-AC-27116 (INV-T-27119, INV-REQ-886) at the HTTP boundary of `correctCounterpartyData`: the real context over real
 * PostgreSQL, the identity and idempotency filters of service-runtime, the permission decided per request through
 * the permission port of the replica fixture, and the audit entries captured as they append.
 */
class CorrectCounterpartyDataHttpTest {
    private val resolver =
        EndUserPrincipalResolver { header ->
            val entities = setOf(EntityRef("E-001"))
            when (header) {
                "Bearer T-OP" -> EndUserPrincipal(OPERATOR, CORRECTION_TENANT, entities)
                "Bearer T-NOKEY" -> EndUserPrincipal("IDN-NOKEY", CORRECTION_TENANT, entities)
                "Bearer T-LOOK" -> EndUserPrincipal(TestPermissions.LOOKALIKE_PRIVACY, CORRECTION_TENANT, entities)
                else -> null
            }
        }

    private fun run(block: (Env) -> Unit) {
        AuditHook.before = null
        BoundaryFixture
            .runner()
            .withBean(EndUserPrincipalResolver::class.java, { resolver })
            .withBean(BeanPostProcessor::class.java, { AuditHook.processor() })
            .withPropertyValues("service-runtime.idempotency.schema=masterdata")
            .run { context ->
                context.startupFailure?.let { throw it }
                block(Env(context))
            }
    }

    private class Env(
        val context: AssertableWebApplicationContext,
    ) {
        val captured: CapturedEvents = context.getBean(CapturedEvents::class.java)
        val party = unique("CTP-COR")
        private val mapper = JsonMapper()
        private val mvc =
            MockMvcBuilders
                .webAppContextSetup(context.sourceApplicationContext as WebApplicationContext)
                .also { it.addFilters<DefaultMockMvcBuilder>(*filters()) }
                .build()

        init {
            seed(party)
        }

        private fun filters(): Array<Filter> =
            context
                .getBeansOfType(FilterRegistrationBean::class.java)
                .filterKeys { it == "endUserPrincipalBindingFilter" || it == "entityRefScopeFilter" }
                .values
                .sortedBy { it.order }
                .map { it.filter as Filter }
                .toTypedArray()

        fun seed(ref: String) {
            val tenants = context.getBean(TenantContext::class.java)
            val change =
                CounterpartyChange(
                    identifiers = emptyList(),
                    legalName = OLD_NAME,
                    address = PostalAddress(line1 = "1 Old Road", line2 = "Unit 2", postalCode = "111111"),
                    arcsGstChargeAgreed = null,
                    approvedSchemes = null,
                )
            tenants.bind(CORRECTION_TENANT, OPERATOR) {
                context
                    .getBean(RecordCounterparty::class.java)
                    .handle(RecordCommand("E-001", PartyRef(ref), change, "EVD-1", WriteOrigin.OPERATOR))
            }
        }

        fun body(
            entity: String? = "E-001",
            case: String? = CASE_ID.toString(),
            field: String? = "legalName",
            value: String? = NEW_NAME,
            extra: String? = null,
        ): String =
            listOfNotNull(
                entity?.let { "\"entityRef\":\"$it\"" },
                case?.let { "\"caseId\":\"$it\"" },
                field?.let { "\"field\":\"$it\"" },
                value?.let { "\"correctedValue\":\"$it\"" },
                "\"reason\":\"$DEFAULT_REASON\"",
                extra,
            ).joinToString(",", "{", "}")

        /** The body of a correction of the legal name to [value] whose reason member is [reason]. */
        fun reasoned(
            reason: String,
            value: String = NEW_NAME,
        ): String = body(value = value).replace(DEFAULT_REASON, reason)

        fun correct(
            body: String,
            token: String? = "T-OP",
            key: UUID = UUID.randomUUID(),
            party: String = this.party,
        ): Pair<Int, String> {
            val request =
                MockMvcRequestBuilders
                    .post("/internal/v1/masterdata/counterparties/$party/corrections")
                    .header("Idempotency-Key", key.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body)
            if (token != null) request.header("Authorization", "Bearer $token")
            val response = mvc.perform(request).andReturn().response
            return response.status to response.contentAsString
        }

        /** The versions of the history of [party], as (version, legalName, line1, line2, postalCode). */
        fun history(party: String = this.party): List<List<String?>> {
            val response =
                mvc
                    .perform(
                        MockMvcRequestBuilders
                            .get("/internal/v1/masterdata/counterparties/$party/history")
                            .header("Authorization", "Bearer T-OP"),
                    ).andReturn()
                    .response
            check(response.status == 200) { response.contentAsString }
            val items = mapper.readTree(response.contentAsString)["items"]
            return (0 until items.size()).map { index ->
                val item = items[index]
                val held = item["counterparty"]
                val address = held["address"]
                listOf(
                    item["version"].asString(),
                    held["legalName"]?.asString(),
                    address?.get("addressLine1")?.asString(),
                    address?.get("addressLine2")?.asString(),
                    address?.get("postalCode")?.asString(),
                )
            }
        }

        fun keyRows(key: UUID): Int =
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "select count(*) from masterdata.idempotency_key where idempotency_key = '$key'",
                        ).use {
                            it.next()
                            it.getInt(1)
                        }
                }
            }

        fun lastOutboxSeq(): Long =
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use { st ->
                    st.executeQuery("select coalesce(max(seq), 0) from masterdata.outbox").use {
                        it.next()
                        it.getLong(1)
                    }
                }
            }

        /** The payloads of the audit rows the outbox of this tenant gained after [seq], in write order. */
        fun auditRowsAfter(seq: Long): List<JsonNode> =
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "select data::text from masterdata.outbox where seq > $seq " +
                                "and tenant_id = '${CORRECTION_TENANT.value}'::uuid " +
                                "and type = '$AUDIT_EVENT_TYPE' order by seq",
                        ).use { rs ->
                            val rows = mutableListOf<JsonNode>()
                            while (rs.next()) rows.add(mapper.readTree(rs.getString(1)))
                            rows
                        }
                }
            }

        fun versionOf(answer: String): Int = mapper.readTree(answer)["version"].asInt()

        fun audits() = captured.envelopes.filter { it.type.contains("Audit") && CASE_ID.toString() in it.dataJson }
    }

    @Test
    fun `INV-AC-27116 a valid call answers 200 with the new version and the history shows the corrected field`() =
        run { env ->
            val (status, answer) = env.correct(env.body())
            assertThat(status).describedAs(answer).isEqualTo(200)
            assertThat(env.versionOf(answer)).isEqualTo(2)
            assertThat(JsonMapper().readTree(answer)["counterparty"]["legalName"].asString()).isEqualTo(NEW_NAME)
            assertThat(env.history())
                .containsExactly(
                    listOf("1", OLD_NAME, "1 Old Road", "Unit 2", "111111"),
                    listOf("2", NEW_NAME, "1 Old Road", "Unit 2", "111111"),
                )
        }

    @Test
    fun `INV-AC-27116 each correctable field maps to its own address part`() =
        run { env ->
            listOf("addressLine1" to 2, "addressLine2" to 3, "postalCode" to 4).forEach { (field, version) ->
                val (status, answer) = env.correct(env.body(field = field, value = "V-$field"))
                assertThat(status).describedAs(answer).isEqualTo(200)
                assertThat(env.versionOf(answer)).isEqualTo(version)
            }
            assertThat(env.history().last())
                .isEqualTo(listOf("4", OLD_NAME, "V-addressLine1", "V-addressLine2", "V-postalCode"))
        }

    @Test
    fun `INV-AC-27116 an unknown counterparty answers 404 SRT-005`() =
        run { env ->
            val (status, answer) = env.correct(env.body(), party = unique("NOPE"))
            assertThat(status).describedAs(answer).isEqualTo(404)
            assertThat(answer).contains("SRT-005")
        }

    @Test
    fun `INV-AC-27116 an entity outside the caller's set answers 403 SRT-004`() =
        run { env ->
            listOf("E-002", "e-001").forEach { entity ->
                val (status, answer) = env.correct(env.body(entity = entity))
                assertThat(status).describedAs("$entity: $answer").isEqualTo(403)
                assertThat(answer).contains("SRT-004")
            }
            assertThat(env.history()).hasSize(1)
        }

    @Test
    fun `INV-AC-27116 a caller without privacy-request handle or with a look-alike key is refused 403`() =
        run { env ->
            listOf("T-NOKEY", "T-LOOK").forEach { token ->
                val (status, answer) = env.correct(env.body(), token = token)
                assertThat(status).describedAs("$token: $answer").isEqualTo(403)
            }
            assertThat(env.correct(env.body(), token = null).first).isEqualTo(401)
            assertThat(env.history()).hasSize(1)
            assertThat(env.audits()).isEmpty()
        }

    @Test
    fun `INV-AC-27116 an unknown field value or a missing caseId answers 400 SRT-001`() =
        run { env ->
            val bodies =
                listOf(
                    env.body(field = "legalname"),
                    env.body(field = "ADDRESS_LINE_1"),
                    env.body(case = null),
                )
            bodies.forEach { body ->
                val (status, answer) = env.correct(body)
                assertThat(status).describedAs("$body: $answer").isEqualTo(400)
                assertThat(answer).contains("SRT-001")
            }
            assertThat(env.history()).hasSize(1)
            assertThat(env.audits()).isEmpty()
        }

    @Test
    fun `INV-AC-27116 a value the use case refuses answers 400 SRT-001 and appends none`() =
        run { env ->
            val (status, answer) = env.correct(env.body(field = "postalCode", value = "1".repeat(21)))
            assertThat(status).describedAs(answer).isEqualTo(400)
            assertThat(answer).contains("SRT-001")
            assertThat(env.history()).hasSize(1)
            assertThat(env.audits()).isEmpty()
        }

    @Test
    fun `INV-AC-27116 one audit entry per applied correction holds user ID, case id and field only`() =
        run { env ->
            env.correct(env.body())
            env.correct(env.body(case = null))
            env.correct(env.body(), token = "T-NOKEY")
            val entries = env.audits()
            assertThat(entries).hasSize(1)
            val json = entries.single().dataJson
            assertThat(json).contains(OPERATOR, CASE_ID.toString(), "LEGAL_NAME")
            assertThat(json).doesNotContain(NEW_NAME, OLD_NAME, "security.officer", "entity.admin")
        }

    @Test
    fun `INV-AC-30555 each of two successive corrections records its actor reason and the superseded version`() =
        run { env ->
            val mark = env.lastOutboxSeq()
            val first = env.correct(env.reasoned(FIRST_REASON))
            assertThat(first.first).describedAs(first.second).isEqualTo(200)
            val second = env.correct(env.reasoned(SECOND_REASON, LATER_NAME))
            assertThat(second.first).describedAs(second.second).isEqualTo(200)
            assertThat(listOf(env.versionOf(first.second), env.versionOf(second.second))).containsExactly(2, 3)

            val rows = env.auditRowsAfter(mark)
            assertThat(rows).hasSize(2)
            val prefix = "privacy case 3f2b8c1e-5d4a-4c7e-9b1a-2e6f0a7d9c11: field LEGAL_NAME corrected: "
            listOf(FIRST_REASON to 1, SECOND_REASON to 2).forEachIndexed { index, (reason, superseded) ->
                val entry = rows[index]
                assertThat(entry["actor"].asString()).isEqualTo(OPERATOR)
                assertThat(entry["action"].asString()).isEqualTo("counterparty.corrected")
                assertThat(entry["scope"].asString()).isEqualTo("E-001")
                assertThat(entry["reason"].asString()).isEqualTo(prefix + reason)
                val prior = checkNotNull(entry["priorState"]) { "no prior state: $entry" }
                assertThat(prior.propertyNames()).containsExactlyInAnyOrder("previous")
                val previous = prior["previous"]
                assertThat(previous.propertyNames()).containsExactlyInAnyOrder("counterpartyRef", "version")
                assertThat(previous["counterpartyRef"].isString).isTrue()
                assertThat(previous["counterpartyRef"].asString()).isEqualTo(env.party)
                assertThat(previous["version"].isIntegralNumber).isTrue()
                assertThat(previous["version"].asInt()).isEqualTo(superseded)
                assertThat(entry["reason"].asString() + prior.toString())
                    .doesNotContain(OLD_NAME, NEW_NAME, LATER_NAME)
            }
        }

    @Test
    fun `INV-AC-30555 a repeat of the second correction with the same key and body adds no audit row`() =
        run { env ->
            val mark = env.lastOutboxSeq()
            assertThat(env.correct(env.reasoned(FIRST_REASON)).first).isEqualTo(200)
            val key = UUID.randomUUID()
            val body = env.reasoned(SECOND_REASON, LATER_NAME)
            val second = env.correct(body, key = key)
            assertThat(second.first).describedAs(second.second).isEqualTo(200)
            val written = env.auditRowsAfter(mark)
            assertThat(written).hasSize(2)

            val repeat = env.correct(body, key = key)
            assertThat(repeat.first).describedAs(repeat.second).isEqualTo(200)
            assertThat(env.versionOf(repeat.second)).isEqualTo(env.versionOf(second.second)).isEqualTo(3)
            assertThat(env.auditRowsAfter(mark)).isEqualTo(written)
        }

    @Test
    fun `INV-AC-30971 a reason holding U+0000 or an unpaired surrogate answers 400 SRT-001 and changes nothing`() =
        run { env ->
            val mark = env.lastOutboxSeq()
            val before = env.history()
            // JSON escapes written as text, so the server and not this test decodes them
            val refused =
                listOf(
                    "Zebrawood\\u0000Zebrawood",
                    "Zebrawood\\ud800",
                    "Zebrawood\\ud800x",
                    "Zebrawood\\udc00",
                    "Zebrawood\\udc00\\ud800",
                )
            refused.forEach { reason ->
                val key = UUID.randomUUID()
                val (status, answer) = env.correct(env.reasoned(reason), key = key)
                assertThat(status).describedAs("$reason: $answer").isEqualTo(400)
                assertThat(answer).contains("SRT-001").doesNotContain("Zebrawood")
                assertThat(env.history()).describedAs(reason).isEqualTo(before)
                assertThat(env.auditRowsAfter(mark)).describedAs(reason).isEmpty()
                assertThat(env.keyRows(key)).describedAs(reason).isZero()
            }
        }

    @Test
    fun `INV-AC-30971 a surrogate pair, a line feed, a tab and U+0001 are recorded unaltered`() =
        run { env ->
            val mark = env.lastOutboxSeq()
            val sent = "a\\ud83d\\ude00b\\u000ac\\u0009d\\u0001e"
            val (status, answer) = env.correct(env.reasoned(sent))
            assertThat(status).describedAs(answer).isEqualTo(200)
            assertThat(env.auditRowsAfter(mark).map { it["reason"].asString() })
                .containsExactly(
                    "privacy case 3f2b8c1e-5d4a-4c7e-9b1a-2e6f0a7d9c11: field LEGAL_NAME corrected: " +
                        "a\uD83D\uDE00b\nc\td\u0001e",
                )
        }

    @Test
    fun `INV-AC-30971 a caller without privacy-request handle sending U+0000 is answered 403 SRT-004`() =
        run { env ->
            val mark = env.lastOutboxSeq()
            val key = UUID.randomUUID()
            val body = env.reasoned("Zebrawood\\u0000Zebrawood")
            val (status, answer) = env.correct(body, token = "T-NOKEY", key = key)
            assertThat(status).describedAs(answer).isEqualTo(403)
            assertThat(answer).contains("SRT-004")
            assertThat(env.history()).hasSize(1)
            assertThat(env.auditRowsAfter(mark)).isEmpty()
            assertThat(env.keyRows(key)).isZero()
        }

    @Test
    fun `INV-AC-27116 the idempotency store of the runtime is a bean of the context`() =
        run { env -> assertThat(env.context.getBeansOfType(IdempotencyStore::class.java)).hasSize(1) }

    @Test
    fun `INV-AC-27116 the same key and body replays the same version and appends none`() =
        run { env ->
            val key = UUID.randomUUID()
            val first = env.correct(env.body(), key = key)
            val replay = env.correct(env.body(), key = key)
            assertThat(first.first).describedAs(first.second).isEqualTo(200)
            assertThat(replay.first).describedAs(replay.second).isEqualTo(200)
            assertThat(env.versionOf(replay.second)).isEqualTo(env.versionOf(first.second)).isEqualTo(2)
            assertThat(env.history()).hasSize(2)
            assertThat(env.audits()).hasSize(1)
        }

    @Test
    fun `INV-AC-27116 the same key with another body answers 422 SRT-009 and appends none`() =
        run { env ->
            val key = UUID.randomUUID()
            assertThat(env.correct(env.body(), key = key).first).isEqualTo(200)
            val (status, answer) = env.correct(env.body(value = "Another Name"), key = key)
            assertThat(status).describedAs(answer).isEqualTo(422)
            assertThat(answer).contains("SRT-009")
            assertThat(env.history()).hasSize(2)
            assertThat(env.audits()).hasSize(1)
        }

    @Test
    fun `INV-AC-27116 the same body under a different key is a further correction`() =
        run { env ->
            assertThat(env.correct(env.body()).first).isEqualTo(200)
            val (status, answer) = env.correct(env.body())
            assertThat(status).describedAs(answer).isEqualTo(200)
            assertThat(env.versionOf(answer)).isEqualTo(3)
            assertThat(env.history()).hasSize(3)
        }

    @Test
    fun `INV-AC-27116 a key in flight answers 409 SRT-007 and the first call completes`() =
        run { env ->
            val key = UUID.randomUUID()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            AuditHook.before = {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "held audit write was never released" }
            }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val first = pool.submit<Pair<Int, String>> { env.correct(env.body(), key = key) }
                assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue()
                AuditHook.before = null
                val (status, answer) = env.correct(env.body(), key = key)
                assertThat(status).describedAs(answer).isEqualTo(409)
                assertThat(answer).contains("SRT-007")
                release.countDown()
                assertThat(first.get(30, TimeUnit.SECONDS).first).isEqualTo(200)
                assertThat(env.history()).hasSize(2)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }

    @Test
    fun `INV-AC-27116 a failed audit write rolls back the version and the key record`() =
        run { env ->
            val key = UUID.randomUUID()
            AuditHook.before = { error("audit write made to fail") }
            val failed = runCatching { env.correct(env.body(), key = key) }
            AuditHook.before = null
            assertThat(failed.getOrNull()?.first ?: 500).isGreaterThanOrEqualTo(500)
            assertThat(env.history()).hasSize(1)
            assertThat(env.keyRows(key)).isZero()
            val (status, answer) = env.correct(env.body(), key = key)
            assertThat(status).describedAs(answer).isEqualTo(200)
            assertThat(env.history()).hasSize(2)
        }

    @Test
    fun `INV-AC-27116 an extra property answers 400 SRT-001, appends none and stores no key`() =
        run { env ->
            val extras = listOf("\"correctedValues\":\"x\"", "\"secondConfirmation\":true")
            extras.forEach { extra ->
                val key = UUID.randomUUID()
                val (status, answer) = env.correct(env.body(extra = extra), key = key)
                assertThat(status).describedAs("$extra: $answer").isEqualTo(400)
                assertThat(answer).contains("SRT-001")
                assertThat(env.keyRows(key)).isZero()
            }
            assertThat(env.history()).hasSize(1)
            assertThat(env.audits()).isEmpty()
            assertThat(env.correct(env.body()).first).isEqualTo(200)
        }
}
