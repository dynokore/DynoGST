package com.dynokore.gst.rules.bootstrap

import com.dynokore.gst.rules.served.TENANT_A
import com.dynokore.gst.rules.served.USER_A_TOKEN
import com.dynokore.gst.rules.served.workloadToken
import com.dynokore.platform.productruntime.PlatformEventCatalogue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val CONSOLE = "console-bff"
private const val ALT = "-alt"
private const val USER_B_TOKEN = "Bearer token-user-b"
private const val AUDIT_PACKS = "/internal/v1/rules/mapping-packs"
private const val AUDIT_ENTITY = "E-1"
private const val ACCEPT = "acceptSourceClassEntry"
private const val ACTIVATE = "activateMappingPack"
private const val IMPORT = "importMappingSpreadsheet"
private const val HOLD_KEY = 30767
private const val HOLD_WAIT_NANOS = 20_000_000_000L
private const val HOLD_POLL_MILLIS = 50L
private const val ASYNC_SECONDS = 30L
private const val MICROS = 1_000_000L
private const val NANOS_PER_MICRO = 1_000L

/**
 * The audit entries of acceptSourceClassEntry, activateMappingPack and importMappingSpreadsheet (INV-REQ-2588,
 * INV-T-30769): over HTTP on real PostgreSQL, with the real audit writer. Same configuration as
 * [MappingPackBoundaryTest], so Spring's test context cache gives one service.
 */
@SpringBootTest(
    classes = [MappingDoubles::class, MappingAllowingPorts::class, RulesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "service-runtime.idempotency.schema=rules",
        "service-runtime.workload-identity.callers[0].service=$CONSOLE",
        "service-runtime.workload-identity.callers[0].subject=subject-of-$CONSOLE",
        "service-runtime.workload-identity.callers[1].service=$CONSOLE$ALT",
        "service-runtime.workload-identity.callers[1].subject=subject-of-$CONSOLE$ALT",
    ],
)
@Suppress("LargeClass", "TooManyFunctions") // one boundary class per task keeps the fixtures and the keys together
class RulesMappingOperationAuditTest(
    @LocalServerPort private val servicePort: Int,
) : MappingPackSupport(servicePort) {
    private val http = HttpClient.newHttpClient()
    private var counter = 0

    @BeforeEach
    fun resetProbe() = MappingPortProbe.reset()

    private fun label() = "2026.${++counter}-${UUID.randomUUID().toString().take(6)}"

    private fun hash() =
        MessageDigest
            .getInstance("SHA-256")
            .digest("audit-file-${++counter}-${UUID.randomUUID()}".toByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    /** A POST with a chosen Idempotency-Key, which the audit entry of activation and import takes as its reason. */
    private fun post(
        path: String,
        body: String,
        key: UUID = UUID.randomUUID(),
        user: String = USER_B_TOKEN,
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI("http://localhost:$servicePort$path"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key.toString())
                .header("X-Workload-Token", workloadToken(CONSOLE))
                .header("Authorization", user)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun accept(
        packId: String,
        entryId: String,
        rationale: String = "seen",
        expiresOn: String = "2099-01-01",
        user: String = USER_B_TOKEN,
    ) = post(
        "$AUDIT_PACKS/$packId/entries/$entryId/source-class-acceptance",
        """{"rationale":"$rationale","expiresOn":"$expiresOn","entityRef":"$AUDIT_ENTITY"}""",
        user = user,
    )

    private fun activateWith(
        packId: String,
        key: UUID,
        user: String = USER_B_TOKEN,
    ) = post(
        "$AUDIT_PACKS/$packId/activation",
        """{"effectiveFrom":"2026-01-01","entityRef":"$AUDIT_ENTITY"}""",
        key,
        user,
    )

    private fun importWith(
        hash: String,
        key: UUID,
        irasCode: String = "SR",
    ) = post(
        "$AUDIT_PACKS/import",
        """{"fileHash":"$hash","fileName":"mapping.csv","rowCount":1,"entityRef":"$AUDIT_ENTITY","rows":""" +
            """[{"internalTaxCode":"A1","irasCode":"$irasCode","sourceClass":"PRIMARY",""" +
            """"description":"x","rate":"0"}]}""",
        key,
        USER_A_TOKEN,
    )

    /** A DRAFT pack with one SECONDARY entry S1; returns the pack id and its version label. */
    private fun secondaryPack(): Pair<String, String> {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId, "S1", "SR", "SECONDARY"), 201)
        return packId to label
    }

    /** An APPROVED pack (a COMPLETE delta, submitted, approved by `user-b`); returns the pack id and its label. */
    private fun approvedPack(): Pair<String, String> {
        val label = label()
        val packId = draft(label)
        ok(mapCode(packId), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(packId))
        ok(approve(packId))
        return packId to label
    }

    private fun auditRows(): List<JsonNode> =
        rows(
            TENANT_A,
            "select data::text as payload from rules.outbox where tenant_id = '$TENANT_A' and type = " +
                "'${PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType}' order by seq",
        ).map { mapper.readTree(it["payload"] as String) }

    private fun entriesOf(
        action: String,
        packId: String,
    ): List<JsonNode> =
        auditRows().filter {
            it.get("action").asString() == action &&
                it.get("scope").asString().let { s ->
                    s == packId || s.startsWith("$packId:")
                }
        }

    private fun priorOf(entry: JsonNode): JsonNode? = entry.get("priorState")?.takeUnless { it.isNull }

    private fun acceptanceRow(
        label: String,
        entryId: String,
    ): Map<String, Any?> =
        rows(
            TENANT_A,
            "select rationale, expires_on::text as expires_on, accepted_by, accepted_iras_code, " +
                "accepted_source_class, (extract(epoch from accepted_at) * 1000000)::bigint as at_micros " +
                "from rules.mapping_entry_acceptance where pack_version = '$label' and entry_id = '$entryId'",
        ).single()

    /** The six members of a prior state, each equal to the value of the stored row [row]. */
    private fun shouldBeThePriorStateOf(
        priorState: JsonNode?,
        row: Map<String, Any?>,
    ) {
        val prior = checkNotNull(priorState)
        prior.get("rationale").asString() shouldBe row["rationale"]
        prior.get("expiresOn").asString() shouldBe row["expires_on"]
        prior.get("acceptedBy").asString() shouldBe row["accepted_by"]
        micros(prior.get("acceptedAt").asString()) shouldBe row["at_micros"]
        prior.get("acceptedIrasCode").asString() shouldBe row["accepted_iras_code"]
        prior.get("acceptedSourceClass").asString() shouldBe row["accepted_source_class"]
        prior.size() shouldBe 6
    }

    private fun micros(instant: String): Long =
        Instant.parse(instant).let { it.epochSecond * MICROS + it.nano / NANOS_PER_MICRO }

    private fun superuser() =
        java.sql.DriverManager
            .getConnection(PostgresRules.pg.jdbcUrl, PostgresRules.pg.username, PostgresRules.pg.password)

    private fun superuserExecute(vararg statements: String) =
        superuser().use { c -> c.createStatement().use { st -> statements.forEach { st.execute(it) } } }

    private fun seedExpiredAcceptance(
        label: String,
        entryId: String,
    ) = value(
        TENANT_A,
        "insert into rules.mapping_entry_acceptance (tenant_id, pack_type, pack_version, entry_id, rationale, " +
            "expires_on, accepted_by, accepted_at, accepted_iras_code, accepted_source_class) values " +
            "(?::uuid, 'MAPPING', ?, ?, 'old rationale', '2020-01-01', 'user-a', '2019-06-01 10:00:00.123456+00', " +
            "'SR', 'SECONDARY') returning entry_id",
        TENANT_A.toString(),
        label,
        entryId,
    )

    private fun refuseAuditOf(action: String) =
        superuserExecute(
            "create function rules.test_refuse_audit() returns trigger language plpgsql as " +
                "'begin raise exception ''the test refuses this audit row''; end'",
            "create trigger test_refuse_audit before insert on rules.outbox for each row " +
                "when (new.type = '${PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType}' " +
                "and new.data->>'action' = '$action') execute function rules.test_refuse_audit()",
        )

    private fun dropRefusal() =
        superuserExecute(
            "drop trigger if exists test_refuse_audit on rules.outbox",
            "drop function if exists rules.test_refuse_audit()",
        )

    // ---- acceptSourceClassEntry ----

    @Test
    fun `INV-AC-30767 a replacing acceptance records the replaced row member by member as the prior state`() {
        val (packId, label) = secondaryPack()
        seedExpiredAcceptance(label, "S1")
        val replaced = acceptanceRow(label, "S1")
        val rowsBefore = auditRows().size
        ok(accept(packId, "S1", "new rationale", "2098-06-01", USER_B_TOKEN))
        val replacing = acceptanceRow(label, "S1")
        // the case is only meaningful when the replacing call differs from the replaced row
        replacing["rationale"] shouldNotBe replaced["rationale"]
        replacing["expires_on"] shouldNotBe replaced["expires_on"]
        replacing["accepted_by"] shouldNotBe replaced["accepted_by"]
        replacing["at_micros"] shouldNotBe replaced["at_micros"]
        auditRows().size shouldBe rowsBefore + 1
        val entry = entriesOf(ACCEPT, packId).single()
        entry.get("actor").asString() shouldBe "user-b"
        entry.get("scope").asString() shouldBe "$packId:S1"
        entry.get("reason").asString() shouldBe "new rationale"
        shouldBeThePriorStateOf(priorOf(entry), replaced)
        entry.toString() shouldNotContain "tax.approver"
    }

    @Test
    fun `INV-AC-30767 a first acceptance, a repeat and a refused call of acceptSourceClassEntry`() {
        val (packId, label) = secondaryPack()
        val start = auditRows().size
        ok(accept(packId, "S1", "first reason"))
        val first = entriesOf(ACCEPT, packId).single()
        first.get("actor").asString() shouldBe "user-b"
        first.get("scope").asString() shouldBe "$packId:S1"
        first.get("reason").asString() shouldBe "first reason"
        priorOf(first) shouldBe null
        val stored = acceptanceRow(label, "S1")
        // a repeat stores nothing and records one entry with a null prior state, reason the given rationale
        ok(accept(packId, "S1", "second reason", "2098-06-01"))
        acceptanceRow(label, "S1") shouldBe stored
        auditRows().size shouldBe start + 2
        val repeat = entriesOf(ACCEPT, packId).last()
        repeat.get("actor").asString() shouldBe "user-b"
        repeat.get("reason").asString() shouldBe "second reason"
        repeat.get("scope").asString() shouldBe "$packId:S1"
        priorOf(repeat) shouldBe null
        // a refused call records nothing
        MappingPortProbe.denyAuthority = true
        accept(packId, "S1", "third reason").statusCode() shouldBe 403
        auditRows().size shouldBe start + 2
    }

    @Test
    fun `INV-AC-30767 acceptSourceClassEntry with a failing audit writer fails and leaves the tables as they were`() {
        val (packId, label) = secondaryPack()
        seedExpiredAcceptance(label, "S1")
        val before = snapshot()
        try {
            refuseAuditOf(ACCEPT)
            accept(packId, "S1", "never stored").statusCode() shouldBe 500
            snapshot() shouldBe before
        } finally {
            dropRefusal()
        }
        ok(accept(packId, "S1", "stored now"))
        entriesOf(ACCEPT, packId).size shouldBe 1
    }

    @Test
    fun `INV-AC-30767 two concurrent acceptances are serialised, so the later one reads the committed row`() {
        val (packId, label) = secondaryPack()
        seedExpiredAcceptance(label, "S1")
        val replaced = acceptanceRow(label, "S1")
        val blockedStatement = acceptTwiceWhileTheFirstTransactionIsOpen(packId)
        val entries = entriesOf(ACCEPT, packId)
        entries.size shouldBe 2
        val first = entries.single { it.get("reason").asString() == "first writer" }
        val second = entries.single { it.get("reason").asString() == "second writer" }
        // the first call replaced the expired row; the second read the row the first committed and left it
        shouldBeThePriorStateOf(priorOf(first), replaced)
        priorOf(second) shouldBe null
        val stored = acceptanceRow(label, "S1")["rationale"]
        stored shouldBe "first writer"
        stored shouldNotBe "second writer"
        // the second call waited on the registry row lock: a SELECT waits on a lock only where it locks rows
        // (pg_stat_activity cuts the statement before its FOR UPDATE clause)
        blockedStatement shouldStartWith "select rules.pack_registry."
        blockedStatement shouldContain " from rules.pack_registry "
    }

    /**
     * The first transaction stays open (parked at its audit insert, after its use case) while the second starts.
     * Returns the statement on which the second call waits.
     */
    private fun acceptTwiceWhileTheFirstTransactionIsOpen(packId: String): String =
        superuser().use { holder ->
            try {
                superuserExecute(
                    "create function rules.test_hold_audit() returns trigger language plpgsql as " +
                        "'begin perform pg_advisory_xact_lock($HOLD_KEY); return new; end'",
                    "create trigger test_hold_audit before insert on rules.outbox for each row " +
                        "when (new.type = '${PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType}' " +
                        "and new.data->>'action' = '$ACCEPT') execute function rules.test_hold_audit()",
                )
                holder.createStatement().use { it.execute("select pg_advisory_lock($HOLD_KEY)") }
                val firstCall = CompletableFuture.supplyAsync { accept(packId, "S1", "first writer") }
                waitFor("the first acceptance never reached its audit entry") { waiting("wait_event = 'advisory'") }
                val secondCall =
                    CompletableFuture.supplyAsync {
                        accept(
                            packId,
                            "S1",
                            "second writer",
                            user = USER_A_TOKEN,
                        )
                    }
                waitFor("the second acceptance never waited for a lock") { waiting("wait_event <> 'advisory'") }
                val blocked = blockedStatement()
                holder.createStatement().use { it.execute("select pg_advisory_unlock($HOLD_KEY)") }
                ok(firstCall.get(ASYNC_SECONDS, TimeUnit.SECONDS))
                ok(secondCall.get(ASYNC_SECONDS, TimeUnit.SECONDS))
                blocked
            } finally {
                holder.createStatement().use { it.execute("select pg_advisory_unlock_all()") }
                superuserExecute(
                    "drop trigger if exists test_hold_audit on rules.outbox",
                    "drop function if exists rules.test_hold_audit()",
                )
            }
        }

    private fun blockedStatement(): String =
        superuser().use { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "select lower(query) from pg_stat_activity where wait_event_type = 'Lock' " +
                            "and wait_event <> 'advisory'",
                    ).use { result ->
                        check(result.next()) { "no statement waits for a lock" }
                        result.getString(1).replace("\"", "")
                    }
            }
        }

    private fun waiting(predicate: String): Boolean =
        (
            value(
                TENANT_A,
                "select count(*) from pg_stat_activity where wait_event_type = 'Lock' and $predicate",
            ) as Number
        ).toInt() > 0

    private fun waitFor(
        message: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + HOLD_WAIT_NANOS
        while (System.nanoTime() < deadline && !condition()) Thread.sleep(HOLD_POLL_MILLIS)
        check(condition()) { message }
    }

    // ---- activateMappingPack ----

    @Test
    fun `INV-AC-30767 a first activation records the registry row before it as the prior state`() {
        val (packId, label) = approvedPack()
        val registry =
            rows(
                TENANT_A,
                "select status, effective_from::text as f, effective_to::text as t from rules.pack_registry " +
                    "where pack_version = '$label'",
            ).single()
        val key = UUID.randomUUID()
        val start = auditRows().size
        ok(activateWith(packId, key))
        auditRows().size shouldBe start + 1
        val entry = entriesOf(ACTIVATE, packId).single()
        entry.get("actor").asString() shouldBe "user-b"
        entry.get("scope").asString() shouldBe packId
        entry.get("reason").asString() shouldBe key.toString()
        val prior = checkNotNull(priorOf(entry))
        prior.get("status").asString() shouldBe registry["status"]
        prior.get("status").asString() shouldBe "APPROVED"
        (prior.get("effectiveFrom")?.takeUnless { it.isNull }?.asString()) shouldBe registry["f"]
        (prior.get("effectiveTo")?.takeUnless { it.isNull }?.asString()) shouldBe registry["t"]
        entry.toString() shouldNotContain "tax.approver"
    }

    @Test
    fun `INV-AC-30767 a repeated activation records one entry with a null prior state, a refused one none`() {
        val (packId, _) = approvedPack()
        ok(activateWith(packId, UUID.randomUUID()))
        val start = auditRows().size
        val key = UUID.randomUUID()
        ok(activateWith(packId, key))
        auditRows().size shouldBe start + 1
        val repeat = entriesOf(ACTIVATE, packId).last()
        repeat.get("actor").asString() shouldBe "user-b"
        repeat.get("scope").asString() shouldBe packId
        repeat.get("reason").asString() shouldBe key.toString()
        priorOf(repeat) shouldBe null
        entriesOf(ACTIVATE, packId).size shouldBe 2
        // a SUBMITTED pack is a lifecycle conflict, a denied caller is refused: neither records
        val label = label()
        val other = draft(label)
        ok(mapCode(other), 201)
        deltaRow(TENANT_A, label, "COMPLETE")
        ok(submit(other))
        activateWith(other, UUID.randomUUID()).statusCode() shouldBe 409
        MappingPortProbe.denyAuthority = true
        activateWith(packId, UUID.randomUUID()).statusCode() shouldBe 403
        entriesOf(ACTIVATE, other).size shouldBe 0
        auditRows().size shouldBe start + 1
    }

    @Test
    fun `INV-AC-30767 activateMappingPack with a failing audit writer fails and leaves the tables as they were`() {
        val (packId, _) = approvedPack()
        val before = snapshot()
        try {
            refuseAuditOf(ACTIVATE)
            activateWith(packId, UUID.randomUUID()).statusCode() shouldBe 500
            snapshot() shouldBe before
        } finally {
            dropRefusal()
        }
        ok(activateWith(packId, UUID.randomUUID()))
        entriesOf(ACTIVATE, packId).size shouldBe 1
    }

    // ---- importMappingSpreadsheet ----

    @Test
    fun `INV-AC-30767 a created import records one entry, a repeat of it one more, a rejected one none`() {
        val hash = hash()
        val key = UUID.randomUUID()
        val start = auditRows().size
        val packId = ok(importWith(hash, key), 201).get("packId").asString()
        auditRows().size shouldBe start + 1
        val entry = entriesOf(IMPORT, packId).single()
        entry.get("actor").asString() shouldBe "user-a"
        entry.get("scope").asString() shouldBe packId
        entry.get("reason").asString() shouldBe key.toString()
        priorOf(entry) shouldBe null
        // a repeat of the clean file answers the same pack and records one entry
        val again = UUID.randomUUID()
        ok(importWith(hash, again), 201).get("packId").asString() shouldBe packId
        auditRows().size shouldBe start + 2
        val repeat = entriesOf(IMPORT, packId).last()
        repeat.get("actor").asString() shouldBe "user-a"
        repeat.get("scope").asString() shouldBe packId
        repeat.get("reason").asString() shouldBe again.toString()
        priorOf(repeat) shouldBe null
        // a rejected import commits its record and records no audit entry
        importWith(hash(), UUID.randomUUID(), "ZZ").statusCode() shouldBe 422
        auditRows().size shouldBe start + 2
        // a denied caller records none
        MappingPortProbe.denyAuthority = true
        importWith(hash(), UUID.randomUUID()).statusCode() shouldBe 403
        auditRows().size shouldBe start + 2
    }

    @Test
    fun `INV-AC-30767 importMappingSpreadsheet with a failing audit writer fails and leaves the tables as they were`() {
        val before = snapshot()
        try {
            refuseAuditOf(IMPORT)
            importWith(hash(), UUID.randomUUID()).statusCode() shouldBe 500
            snapshot() shouldBe before
        } finally {
            dropRefusal()
        }
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun props(registry: DynamicPropertyRegistry) = registerCatalogue(registry)
    }
}
