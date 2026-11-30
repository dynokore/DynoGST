package com.dynokore.gst.access.bootstrap

import com.dynokore.gst.access.bootstrap.PlatformGrantSeedFixture.CUSTOMER
import com.dynokore.gst.access.bootstrap.PlatformGrantSeedFixture.PLATFORM
import com.dynokore.gst.access.bootstrap.PlatformGrantSeedFixture.strings
import com.dynokore.platform.outboxandqueue.InboxConsumer
import com.dynokore.platform.outboxandqueue.OutboxRelay
import com.dynokore.platform.tenancykernel.BindingKeyMigration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.scheduling.TaskScheduler
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * INV-AC-29918 (INV-REQ-862 behaviour 6, INV-T-29919): the deployment operators of a private installation, applied by
 * the entry point of the migration Job. Each database is provisioned as the installation does it; the schema migrations
 * run with the `access_migrate` login and the operator step with the `access_runtime` login, both with their passwords
 * from the mounted secrets. The assertions read every row through a superuser connection.
 */
class InstallationOperatorsStepDbTest {
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `INV-AC-29918 the live grants of the step equal the list after every run, each change published and audited`() {
        val db = migrated()
        val others = db.sql(::otherRows)
        assertThat(others).hasSize(4)

        val first = db.apply(listOf(ALICE, BOB), actor = "installer:ann", runId = runId())
        assertThat(db.live()).containsExactly(ALICE, BOB)
        db.assertChanges(first, "ACTIVE" to ALICE, "ACTIVE" to BOB)
        assertThat(db.sql(::grantShape))
            .containsExactly("TENANT/$PLATFORM/BY_HAND/installation-operators/deployment.operator/open")
        assertThat(
            db.sql { strings(it, "select grantee_kind from access.identity where identity_ref in ('$ALICE', '$BOB')") },
        ).containsExactly("STAFF", "STAFF")
        val firstRefs = db.sql(::stepRefs)

        val second = db.apply(listOf(ALICE), actor = "installer:ben", runId = runId())
        assertThat(db.live()).containsExactly(ALICE)
        db.assertChanges(second, "REMOVED" to BOB)

        val unchanged = db.sql(::everything)
        db.apply(listOf(ALICE), actor = "installer:cat", runId = runId())
        assertThat(db.sql(::everything)).isEqualTo(unchanged)

        val fourth = db.apply(emptyList(), actor = "installer:dan", runId = runId())
        assertThat(db.live()).isEmpty()
        db.assertChanges(fourth, "REMOVED" to ALICE)
        val revoked = db.sql(::revokedRows)
        assertThat(revoked).hasSize(2)

        val fifth = db.apply(listOf(ALICE, BOB), actor = "installer:eve", runId = runId())
        assertThat(db.live()).containsExactly(ALICE, BOB)
        db.assertChanges(fifth, "ACTIVE" to ALICE, "ACTIVE" to BOB)
        assertThat(db.sql(::stepRefs)).hasSize(4).containsAll(firstRefs).doesNotHaveDuplicates()
        assertThat(db.sql(::revokedRows)).isEqualTo(revoked)

        assertThat(db.sql(::otherRows)).isEqualTo(others)
        // no relay ran in the Job: every row it wrote waits in the outbox
        assertThat(db.sql { strings(it, "select count(*) from access.outbox where published_at is not null") })
            .containsExactly("0")
    }

    @Test
    fun `INV-AC-29918 an operator who already has an identity gets a grant and keeps the grant of the other source`() {
        val db = migrated()
        val others = db.sql(::otherRows)
        db.apply(listOf(SUPPORT))
        assertThat(db.live()).containsExactly(SUPPORT)
        db.apply(emptyList())
        assertThat(db.live()).isEmpty()
        assertThat(db.sql(::otherRows)).isEqualTo(others)
    }

    @Test
    fun `INV-AC-29918 with no variable nothing is written, before and after operators are granted`() {
        val db = migrated()
        val before = db.sql(::everything)
        db.job(operators = null)
        assertThat(db.sql(::everything)).isEqualTo(before)

        db.apply(listOf(ALICE))
        val granted = db.sql(::everything)
        db.job(operators = null)
        db.job(operators = null, form = "SAAS")
        db.job(operators = null, form = null)
        assertThat(db.sql(::everything)).isEqualTo(granted)
        assertThat(db.live()).containsExactly(ALICE)
    }

    @Test
    fun `INV-AC-29918 an empty list on a first install writes nothing`() {
        val db = migrated()
        val before = db.sql(::everything)
        db.apply(emptyList())
        assertThat(db.sql(::everything)).isEqualTo(before)
    }

    @Test
    fun `INV-AC-29918 a list under SAAS, no form, private or PRIVATE_HA fails the entry point and writes nothing`() {
        val db = migrated()
        val before = db.sql(::everything)
        listOf("SAAS", null, "private", "PRIVATE_HA").forEach { form ->
            val failure = catchThrowable { db.job(input(listOf(ALICE, BOB)), form) }
            assertThat(failure).describedAs("form $form").isNotNull()
            assertThat(failure.stackTraceToString()).describedAs("form $form").doesNotContain(ALICE, BOB)
            assertThat(db.sql(::everything)).describedAs("form $form").isEqualTo(before)
        }
    }

    @Test
    fun `INV-AC-29918 each invalid input fails the entry point, writes nothing and names no identityRef`() {
        val db = migrated()
        val before = db.sql(::everything)
        invalidInputs().forEach { (name, case) ->
            val failure = catchThrowable { db.job(case.text) }
            assertThat(failure).describedAs(name).isInstanceOf(IllegalArgumentException::class.java)
            val told = failure.stackTraceToString()
            (listOf(VALID_FIRST) + case.refs.filter { it.isNotBlank() }).forEach {
                assertThat(told).describedAs(name).doesNotContain(it.trim())
            }
            // the sequence is part of the snapshot: nothing was written, not even in a transaction rolled back
            assertThat(db.sql(::everything)).describedAs(name).isEqualTo(before)
        }
    }

    @Test
    fun `INV-AC-29918 the longest actor and identityRef are accepted, also beyond the basic plane`() {
        val db = migrated()
        val longest = "i".repeat(64)
        val supplementary = "\uD83D\uDE00".repeat(32)
        val actor = "a".repeat(128)
        val run = db.apply(listOf(longest, supplementary, "in ner blank"), actor = actor)
        assertThat(db.live()).containsExactlyInAnyOrder(longest, supplementary, "in ner blank")
        assertThat(db.audits(run).map { it.get("actor").stringValue() }).containsExactly(actor, actor, actor)
    }

    @Test
    fun `INV-AC-29918 when one write of the transaction fails no part of it is stored`() {
        val db = migrated()
        db.apply(listOf(ALICE))
        val before = db.sql(::durable)
        val head = "(select authority_version from access.authority_head)"
        // the run revokes alice, then grants bob and carol: each injected failure comes after earlier writes
        mapOf(
            "the grant of the last operator" to
                ("access.role_grant" to "before insert" to "new.identity_ref = '$CAROL'"),
            "the audit entry of the second change" to
                ("access.outbox" to "before insert" to "new.data ->> 'action' = 'grantRole'"),
            "the event of the second change" to
                ("access.outbox" to "before insert" to "new.data ->> 'principalRef' = '$BOB'"),
            "the head advance of the last change" to
                (
                    "access.authority_head" to "before update" to
                        "new.authority_version >= old.authority_version + 1 " +
                        "and new.authority_version >= ${db.sql { strings(it, "select $head").single() }} + 3"
                ),
        ).forEach { (name, point) ->
            val (target, condition) = point
            db.sql { failOn(it, target.first, target.second, condition) }
            val failure = catchThrowable { db.apply(listOf(BOB, CAROL)) }
            assertThat(failure).describedAs(name).hasStackTraceContaining(INJECTED)
            assertThat(db.sql(::durable)).describedAs(name).isEqualTo(before)
            db.sql { it.createStatement().use { s -> s.execute("drop trigger injected on ${target.first}") } }
        }
        db.apply(listOf(BOB, CAROL))
        assertThat(db.live()).containsExactly(BOB, CAROL)
    }

    @Test
    fun `INV-AC-29918 access_migrate has the policies and privileges it has without the step`() {
        val db = migrated()
        val without = db.sql(::privileges)
        db.apply(listOf(ALICE, BOB))
        db.apply(listOf(BOB))
        assertThat(db.sql(::privileges)).isEqualTo(without)
    }

    @Test
    fun `INV-AC-29918 the context of the step holds no web server, scheduler, consumer or relay`() {
        val db = migrated()
        InstallationOperatorsStep.start(db.arguments("PRIVATE").toTypedArray()).use { context ->
            assertThat(context).isNotInstanceOf(WebServerApplicationContext::class.java)
            listOf(TaskScheduler::class.java, OutboxRelay::class.java, InboxConsumer::class.java).forEach {
                assertThat(context.getBeanNamesForType(it)).describedAs(it.simpleName).isEmpty()
            }
        }
    }

    @Test
    fun `INV-AC-29918 the Job process ends with status 0 after a run and with another status after each failure`() {
        val db = migrated()
        val applied = db.process(input(listOf(ALICE)))
        assertThat(applied.status).describedAs(applied.output).isZero()
        assertThat(db.live()).containsExactly(ALICE)

        val refused = db.process(input(listOf(VALID_FIRST, " $BOB")))
        assertThat(refused.status).describedAs(refused.output).isNotNull().isNotZero()
        assertThat(refused.output).contains("identityRef of row 2").doesNotContain(VALID_FIRST, BOB)

        val unmigrated = db.process(null, listOf("--service-runtime.flyway.credential=db/absent"))
        assertThat(unmigrated.status).describedAs(unmigrated.output).isNotNull().isNotZero()
        assertThat(db.live()).containsExactly(ALICE)
    }

    private class Invalid(
        val text: String,
        val refs: List<String> = emptyList(),
    )

    private class Ended(
        val status: Int?,
        val output: String,
    )

    private fun runId(): String = UUID.randomUUID().toString()

    private fun row(
        identity: Any?,
        role: Any? = ROLE,
    ): Map<String, Any?> = mapOf("identityRef" to identity, "role" to role)

    private fun document(
        rows: Any?,
        actor: Any? = "installer:ann",
        runId: Any? = RUN,
    ): Map<String, Any?> = mapOf("actor" to actor, "runId" to runId, "rows" to rows)

    private fun json(value: Any?): String = mapper.writeValueAsString(value)

    private fun input(
        identities: List<String>,
        actor: String = "installer:ann",
        runId: String = RUN,
    ): String = json(document(identities.map { row(it) }, actor, runId))

    /** Every invalid input of the criterion. */
    private fun invalidInputs(): Map<String, Invalid> = invalidRows() + invalidObjects() + invalidRunIds()

    /** The invalid rows; each stands second, after a valid one. */
    private fun invalidRows(): Map<String, Invalid> {
        val cases = linkedMapOf<String, Invalid>()

        fun second(
            name: String,
            bad: Any?,
            vararg refs: String,
        ) {
            cases[name] = Invalid(json(document(listOf(row(VALID_FIRST), bad))), refs.toList())
        }

        listOf(
            "tenant.admin",
            "platform.support",
            "Deployment.Operator",
            "deployment.operator ",
            "deployment.operators",
        ).forEach { second("role '$it'", row(BOB, it), BOB) }
        second("a role that is no text", row(BOB, 1), BOB)
        second("a row without role", mapOf("identityRef" to BOB), BOB)
        second("a row without identityRef", mapOf("role" to ROLE))
        second("a row with an extra key", row(BOB) + ("note" to "x"), BOB)
        second("a row with a look-alike key", mapOf("identityref" to BOB, "role" to ROLE), BOB)
        second("a row that is no object", BOB, BOB)
        second("an empty identityRef", row(""))
        second("an identityRef of 65 characters", row("r".repeat(65)), "r".repeat(65))
        second("a control character", row("ref\u0001qzx"), "ref\u0001qzx", "qzx")
        second("33 characters of two UTF-16 units", row("\uD83D\uDE00".repeat(33)), "\uD83D\uDE00")
        second("a line feed", row("ref-line\n"), "ref-line")
        second("a NUL", row("ref\u0000nul"), "ref\u0000nul")
        second("a leading blank", row(" ref-leading"), "ref-leading")
        second("a trailing blank", row("ref-trailing "), "ref-trailing")
        second("a leading no-break space", row("\u00A0ref-nbsp"), "ref-nbsp")
        second("a trailing ideographic space", row("ref-wide\u3000"), "ref-wide")
        second("half a surrogate pair", row("ref-half\uD800"), "ref-half")
        second("an identityRef that is no text", row(4711), "4711")
        second("an identityRef that is null", row(null))
        second("an identityRef that occurs twice", row(VALID_FIRST))
        return cases
    }

    private fun invalidObjects(): Map<String, Invalid> {
        val cases = linkedMapOf<String, Invalid>()
        val rows = listOf(row(VALID_FIRST), row(BOB))

        fun whole(
            name: String,
            text: String,
        ) {
            cases[name] = Invalid(text, listOf(BOB))
        }

        listOf("actor", "runId", "rows").forEach { whole("an object without $it", json(document(rows) - it)) }
        whole("an object with an extra key", json(document(rows) + ("form" to "PRIVATE")))
        whole("a list in place of the object", json(rows))
        whole("rows that are no list", json(document(row(VALID_FIRST))))
        whole("text that is not JSON", "$VALID_FIRST,$BOB")
        whole("a cut-off JSON text", json(document(rows)).dropLast(1))
        whole("an empty text", "")
        whole("a second JSON value", json(document(rows)) + " {}")
        whole(
            "a key twice",
            json(document(rows)).replace("\"role\":\"$ROLE\"}]", "\"role\":\"tenant.admin\",\"role\":\"$ROLE\"}]"),
        )
        whole("a blank actor", json(document(rows, actor = "   ")))
        whole("an empty actor", json(document(rows, actor = "")))
        whole("an actor of 129 characters", json(document(rows, actor = "a".repeat(129))))
        whole("an actor with a control character", json(document(rows, actor = "ann\u0007")))
        whole("an actor that is no text", json(document(rows, actor = 7)))
        return cases
    }

    private fun invalidRunIds(): Map<String, Invalid> {
        val rows = listOf(row(VALID_FIRST), row(BOB))
        return listOf(
            RUN.uppercase(),
            RUN.dropLast(1),
            "${RUN}0",
            RUN.replace("-", ""),
            "g" + RUN.drop(1),
            " ${RUN.drop(1)}",
            "",
        ).associate { "runId '$it'" to Invalid(json(document(rows, runId = it)), listOf(BOB)) }
    }

    /** One migrated database of the shared container, with the rows the step must leave alone. */
    private inner class Database(
        name: String,
    ) {
        private val url =
            BoundaryFixture.container.jdbcUrl.replaceFirst("/${BoundaryFixture.container.databaseName}", "/$name")
        private val mounted: Path =
            BoundaryFixture.mount(null).also { Files.writeString(it.resolve("db/access_migrate"), MIGRATE_PASSWORD) }

        fun <T> sql(block: (Connection) -> T): T =
            DriverManager
                .getConnection(url, BoundaryFixture.container.username, BoundaryFixture.container.password)
                .use(block)

        /** The arguments the Job gets from the chart, and the baseline of a schema the installer has prepared. */
        fun arguments(form: String?): List<String> =
            listOfNotNull(
                "--spring.datasource.url=$url",
                "--spring.flyway.user=access_migrate",
                "--service-runtime.flyway.credential=db/access_migrate",
                "--gst.bindings.secret-store.mount-root=$mounted",
                "--spring.flyway.baseline-on-migrate=true",
                "--spring.flyway.baseline-version=0",
                form?.let { "--gst.form=$it" },
            )

        fun job(
            operators: String?,
            form: String? = "PRIVATE",
        ) {
            val environment = operators?.let { mapOf("ACCESS_INSTALLATION_OPERATORS" to it) }.orEmpty()
            runAccessMigrationJob(arguments(form).toTypedArray(), environment)
        }

        /** The Job as its own process, as Kubernetes runs it: the real `main` and the real environment variable. */
        fun process(
            operators: String?,
            extra: List<String> = emptyList(),
        ): Ended {
            val log = Files.createTempFile("access-migration-job", ".log")
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val overridden = extra.map { it.substringBefore('=') }
            val command =
                listOf(java, "-cp", System.getProperty("java.class.path"), JOB_CLASS) +
                    arguments("PRIVATE").filter { it.substringBefore('=') !in overridden } + extra
            val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile())
            builder.environment().remove("ACCESS_INSTALLATION_OPERATORS")
            operators?.let { builder.environment()["ACCESS_INSTALLATION_OPERATORS"] = it }
            val process = builder.start()
            val ended = process.waitFor(JOB_TIMEOUT_MINUTES, TimeUnit.MINUTES)
            if (!ended) process.destroyForcibly()
            return Ended(if (ended) process.exitValue() else null, Files.readString(log)).also { Files.delete(log) }
        }

        /** Runs the entry point with [identities] under PRIVATE and returns what the run was given. */
        fun apply(
            identities: List<String>,
            actor: String = "installer:ann",
            runId: String = runId(),
        ): Run {
            val before = sql { strings(it, "select coalesce(max(seq), 0) from access.outbox") }.single().toLong()
            job(input(identities, actor, runId))
            return Run(actor, runId, before)
        }

        fun live(): List<String> =
            sql {
                strings(
                    it,
                    "select identity_ref from access.role_grant where tenant_id = '$PLATFORM' " +
                        "and created_by = 'installation-operators' and status = 'ACTIVE' " +
                        "and role = '$ROLE' order by identity_ref collate \"C\"",
                )
            }

        private fun payloads(
            run: Run,
            type: String,
        ): List<JsonNode> =
            sql {
                strings(
                    it,
                    "select data::text from access.outbox where seq > ${run.after} and type = '$type' " +
                        "and tenant_id = '$PLATFORM' order by seq",
                )
            }.map { mapper.readTree(it) }

        fun audits(run: Run): List<JsonNode> = payloads(run, AUDIT_TYPE)

        /**
         * Each change of [run], and no other: one AuthorityChanged ROLE_GRANT event at a new version with the stored
         * state of the grant, the version in the grant row, the head not below it and one audit entry, all committed
         * by one transaction.
         */
        fun assertChanges(
            run: Run,
            vararg expected: Pair<String, String>,
        ) {
            val events = payloads(run, EVENT_TYPE)
            assertThat(events.map { it.record("state") to it.get("principalRef").stringValue() })
                .containsExactly(*expected)
            val versions = events.map { it.get("authorityVersion").asLong() }
            assertThat(versions).doesNotHaveDuplicates().isSorted()
            assertThat(sql { strings(it, "select authority_version from access.authority_head").single().toLong() })
                .isGreaterThanOrEqualTo(versions.max())
            events.forEach { event ->
                assertThat(event.get("changeKind").stringValue()).isEqualTo("ROLE_GRANT")
                assertThat(listOf("role", "scopeLevel", "scopeRef").map { event.record(it) })
                    .containsExactly(ROLE, "TENANT", PLATFORM)
                val stored =
                    "select identity_ref || '/' || status || '/' || authority_version from access.role_grant " +
                        "where tenant_id = '$PLATFORM' and grant_ref = '${event.record("grantRef")}'"
                val status = if (event.record("state") == "ACTIVE") "ACTIVE" else "REVOKED"
                assertThat(sql { strings(it, stored) }).containsExactly(
                    "${event.get("principalRef").stringValue()}/$status/${event.get("authorityVersion").asLong()}",
                )
            }
            val envelopes =
                "select subject || '/' || entity_ref from access.outbox where seq > ${run.after} " +
                    "and type = '$EVENT_TYPE' order by seq"
            assertThat(sql { strings(it, envelopes) })
                .containsExactlyElementsOf(expected.map { "${it.second}/${platformEntity()}" })

            val audits = audits(run)
            assertThat(audits.map { it.get("actor").stringValue() }).hasSize(expected.size).containsOnly(run.actor)
            assertThat(audits.map { it.get("reason").stringValue() }).allSatisfy { assertThat(it).contains(run.runId) }
            assertThat(audits.map { it.get("action").stringValue() })
                .containsExactlyElementsOf(expected.map { if (it.first == "ACTIVE") "grantRole" else "revokeGrant" })
            val refs = events.joinToString { "'${it.record("grantRef")}'" }
            val writers =
                "select xmin::text from access.outbox where seq > ${run.after} union " +
                    "select xmin::text from access.role_grant where grant_ref in ($refs) union " +
                    "select xmin::text from access.authority_head"
            assertThat(sql { strings(it, writers) }).describedAs("one transaction").hasSize(1)
            assertThat(sql { strings(it, "select count(*) from access.outbox where seq > ${run.after}") })
                .containsExactly((2 * expected.size).toString())
        }

        private fun platformEntity(): String = com.dynokore.platform.outboxandqueue.EntityRef.PLATFORM.value

        private fun JsonNode.record(key: String): String = get("roleGrantRecord").get(key).stringValue()
    }

    private class Run(
        val actor: String,
        val runId: String,
        val after: Long,
    )

    /**
     * A database provisioned as the installation does it (provisioning of platform-release): the binding functions,
     * the schema owned by the migrate login, which is a member of the sys role, and then the entry point without the
     * variable. After it, the binding key and the rows the step must not touch.
     */
    private fun migrated(): Database {
        val name = "operators_${databases.incrementAndGet()}"
        BoundaryFixture.asSuperuser { c ->
            c.createStatement().use {
                it.execute("create database $name")
                it.execute("ALTER ROLE access_migrate LOGIN PASSWORD '$MIGRATE_PASSWORD'")
                it.execute("GRANT access_sys TO access_migrate WITH INHERIT TRUE")
                it.execute("GRANT CONNECT ON DATABASE $name TO access_runtime, access_migrate")
            }
        }
        created += name
        val database = Database(name)
        database.sql { c ->
            c.createStatement().use {
                it.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto SCHEMA public")
                it.execute("CREATE SCHEMA access AUTHORIZATION access_sys")
                it.execute("SET ROLE access_sys")
                it.execute(BindingKeyMigration.ddl("access", "access_sys", "access_runtime"))
                it.execute("RESET ROLE")
                it.execute("ALTER SCHEMA access OWNER TO access_migrate")
                it.execute("GRANT USAGE ON SCHEMA access TO access_runtime")
            }
        }
        database.job(operators = null)
        database.sql { c ->
            c.createStatement().use {
                val key = TestSecrets.BINDING_KEY
                it.execute(
                    "INSERT INTO access.binding_key (slot, secret) VALUES ('current', convert_to('$key', 'UTF8'))",
                )
            }
            PlatformGrantSeedFixture.insertCustomerRows(c)
            insertSupportGrant(c)
        }
        return database
    }

    private fun insertSupportGrant(c: Connection) {
        val source = PlatformGrantSeedFixture.SEED_MIGRATION.removeSuffix(".sql")
        c.createStatement().use {
            it.execute(
                "insert into access.identity values (gen_random_uuid(), '$PLATFORM', '$SUPPORT', 'STAFF', now(), " +
                    "'$source', now(), '$source', 0)",
            )
            it.execute(
                "insert into access.role_grant values (gen_random_uuid(), '$PLATFORM', 'seed-support', '$SUPPORT', " +
                    "'platform.support', 'TENANT', '$PLATFORM', null, null, now(), null, 'ACTIVE', 'BY_HAND', " +
                    "now(), '$source', now(), '$source', 0)",
            )
        }
    }

    /** The rows of every other source, whole: those of the customer tenant and the platform.support grant. */
    private fun otherRows(c: Connection): List<String> =
        strings(
            c,
            "select g::text from access.role_grant g where created_by <> 'installation-operators' order by 1",
        ) +
            strings(
                c,
                "select i::text from access.identity i where created_by <> 'installation-operators' order by 1",
            )

    /** Every row the step may write. */
    private fun durable(c: Connection): List<String> =
        listOf("identity", "role_grant", "outbox", "outbox_sequence", "authority_head", "authority_incarnation")
            .flatMap { table -> strings(c, "select '$table ' || t::text from access.$table t order by 1") }

    /** [durable] and the authority sequence, which a rolled-back transaction moves too. */
    private fun everything(c: Connection): List<String> =
        durable(c) + strings(c, "select last_value || ' ' || is_called from access.authority_version_seq")

    private fun grantShape(c: Connection): List<String> =
        strings(
            c,
            "select distinct scope_level || '/' || scope_ref || '/' || grant_source || '/' || created_by || '/' || " +
                "role || '/' || coalesce(valid_until::text, 'open') from access.role_grant " +
                "where tenant_id = '$PLATFORM' and role = '$ROLE'",
        )

    private fun stepRefs(c: Connection): List<String> =
        strings(c, "select grant_ref from access.role_grant where created_by = 'installation-operators'")

    private fun revokedRows(c: Connection): List<String> =
        strings(c, "select g::text from access.role_grant g where status = 'REVOKED' order by 1")

    private fun privileges(c: Connection): List<String> =
        listOf(
            "select p::text from pg_policies p where schemaname = 'access'",
            "select relname || ' ' || relowner::regrole || ' ' || coalesce(relacl::text, '-') || ' ' || " +
                "relrowsecurity || relforcerowsecurity from pg_class where relnamespace = 'access'::regnamespace",
            "select attrelid::regclass || '.' || attname || ' ' || attacl::text from pg_attribute " +
                "where attacl is not null",
            "select proname || ' ' || proowner::regrole || ' ' || prosecdef || ' ' || coalesce(proacl::text, '-') " +
                "from pg_proc where pronamespace = 'access'::regnamespace",
            "select nspname || ' ' || coalesce(nspacl::text, '-') from pg_namespace where nspname = 'access'",
            "select d::text from pg_default_acl d",
            "select roleid::regrole || ' ' || member::regrole || ' ' || inherit_option || set_option || admin_option " +
                "from pg_auth_members",
            "select r::text from pg_roles r where rolname like 'access\\_%'",
        ).flatMap { strings(c, "$it order by 1") }

    private fun failOn(
        c: Connection,
        table: String,
        moment: String,
        condition: String,
    ) {
        c.createStatement().use {
            it.execute(
                "create or replace function public.injected_failure() returns trigger language plpgsql as " +
                    "\$\$ begin raise exception '$INJECTED'; end \$\$",
            )
            it.execute(
                "create trigger injected $moment on $table for each row when ($condition) " +
                    "execute function public.injected_failure()",
            )
        }
    }

    companion object {
        private const val ALICE = "operator-alice"
        private const val BOB = "operator-bob"
        private const val CAROL = "operator-carol"
        private const val SUPPORT = "operator-support"
        private const val VALID_FIRST = "operator-aaron"
        private const val ROLE = "deployment.operator"
        private const val RUN = "3f2b8c1e-5a74-4d0e-9b6a-1c2d3e4f5a6b"
        private const val INJECTED = "injected write failure"
        private const val MIGRATE_PASSWORD = "migrate-password-for-tests"
        private const val EVENT_TYPE = "com.dynokore.gst.platform.AuthorityChanged.v1"
        private const val AUDIT_TYPE = "com.dynokore.gst.platform.AuditEntryRecorded.v1"
        private const val JOB_CLASS = "com.dynokore.gst.access.bootstrap.AccessMigrationJobKt"
        private const val JOB_TIMEOUT_MINUTES = 3L
        private val databases = AtomicInteger()
        private val created = mutableListOf<String>()

        // roles are cluster-wide: restore what BoundaryFixture and PlatformGrantSeedFixture expect of the container
        @JvmStatic
        @AfterAll
        fun drop() {
            BoundaryFixture.asSuperuser { c ->
                c.createStatement().use { statement ->
                    created.forEach { statement.execute("drop database if exists $it with (force)") }
                    statement.execute("REVOKE access_sys FROM access_migrate")
                    statement.execute("ALTER ROLE access_migrate NOLOGIN PASSWORD NULL")
                }
            }
            created.clear()
        }
    }
}
