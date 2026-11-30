package com.dynokore.gst.masterdata.adapters

import com.dynokore.gst.masterdata.adapters.persistence.JooqPendingChangeRepository
import com.dynokore.gst.masterdata.adapters.persistence.jooq.Masterdata
import com.dynokore.gst.masterdata.application.identity.ConcurrentProposalConflict
import com.dynokore.gst.masterdata.application.identity.ProposalOutcome
import com.dynokore.gst.masterdata.domain.identity.ChangeState
import com.dynokore.gst.masterdata.domain.identity.Constitution
import com.dynokore.gst.masterdata.domain.identity.EntityRef
import com.dynokore.gst.masterdata.domain.identity.IdentityTriple
import com.dynokore.gst.masterdata.domain.identity.PersonRef
import com.dynokore.gst.masterdata.domain.identity.TripleVersion
import com.dynokore.platform.configresolver.ConfigSchema
import com.dynokore.platform.outboxandqueue.OutboxSchema
import com.dynokore.platform.serviceruntime.jobs.JobSchema
import com.dynokore.platform.tenancyjooq.TableClasses
import com.dynokore.platform.tenancyjooq.TenancyJooq
import com.dynokore.platform.tenancykernel.BindingKeyMigration
import com.dynokore.platform.tenancykernel.BindingKeySource
import com.dynokore.platform.tenancykernel.TenantAwareDataSource
import com.dynokore.platform.tenancykernel.TenantContextImpl
import com.dynokore.platform.tenancykernel.TenantId
import com.dynokore.platform.tenancykernel.TransactionRunnerImpl
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.flywaydb.core.Flyway
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DefaultConfiguration
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** One PostgreSQL migrated as the installation migrates it: provisioning, the binding functions, then Flyway. */
private class ChangeDatabase(
    target: String = "latest",
) : AutoCloseable {
    private class Postgres(
        image: DockerImageName,
    ) : PostgreSQLContainer<Postgres>(image)

    private val container =
        Postgres(DockerImageName.parse(PG17).asCompatibleSubstituteFor("postgres"))
            .withStartupTimeout(Duration.ofMinutes(START_MINUTES))
            .withStartupAttempts(START_ATTEMPTS)

    val key = ByteArray(KEY_BYTES) { 'k'.code.toByte() }

    init {
        container.start()
        runFile(Path.of("src", "test", "resources", "db", "provisioning.sql"))
        val binding = Files.createTempFile("masterdata-binding", ".sql")
        Files.writeString(
            binding,
            "CREATE EXTENSION IF NOT EXISTS pgcrypto SCHEMA public;\n" +
                "CREATE SCHEMA IF NOT EXISTS masterdata AUTHORIZATION masterdata_sys;\n" +
                "SET ROLE masterdata_sys;\n" +
                BindingKeyMigration.ddl("masterdata", "masterdata_sys", "masterdata_runtime") +
                "\nRESET ROLE;\n",
        )
        try {
            runFile(binding)
        } finally {
            Files.delete(binding)
        }
        Flyway
            .configure()
            .dataSource(container.jdbcUrl, container.username, container.password)
            .schemas("masterdata")
            .defaultSchema("masterdata")
            .locations("filesystem:" + Path.of("src", "main", "resources", "db", "migration").toAbsolutePath())
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .target(target)
            .load()
            .migrate()
        superuser { c ->
            c.createStatement().use {
                it.execute("ALTER ROLE masterdata_runtime LOGIN PASSWORD '$PASSWORD'")
                it.execute("GRANT USAGE ON SCHEMA masterdata TO masterdata_runtime")
                it.execute(
                    "INSERT INTO masterdata.binding_key (slot, secret) " +
                        "VALUES ('current', convert_to('${String(key)}', 'UTF8'))",
                )
            }
        }
    }

    fun execute(vararg statements: String) =
        superuser { c -> c.createStatement().use { st -> statements.forEach { st.execute(it) } } }

    /** Every row of the one-column result of [sql], read by the superuser, past row-level security. */
    fun strings(sql: String): List<String> =
        superuser { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { result ->
                    generateSequence { if (result.next()) result.getString(1) else null }.toList()
                }
            }
        }

    private fun runFile(file: Path) {
        val target = "/tmp/${file.fileName}"
        container.copyFileToContainer(MountableFile.forHostPath(file, READABLE), target)
        val result =
            container.execInContainer(
                "psql",
                "-v",
                "ON_ERROR_STOP=1",
                "-U",
                container.username,
                "-d",
                container.databaseName,
                "-f",
                target,
            )
        check(result.exitCode == 0) { "$file failed: ${result.stderr}" }
    }

    fun runtimeSource() =
        PGSimpleDataSource().also {
            it.setURL(container.jdbcUrl)
            it.user = "masterdata_runtime"
            it.password = PASSWORD
        }

    fun <T> superuser(block: (Connection) -> T): T =
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use(block)

    override fun close() = container.stop()

    private companion object {
        /** platform-libs' testcontainers pin of PostgreSQL 17 (INV-T-5604), as the bootstrap tests use it. */
        const val PG17 = "postgres:17@sha256:2d2b8998d31037bf721cfdf764d76ba74171b4fab3431b7f72c27c56ddbdf9e3"
        const val PASSWORD = "runtime-password-for-tests"
        const val KEY_BYTES = 32
        const val START_MINUTES = 3L
        const val START_ATTEMPTS = 3
        const val READABLE = 292 // 0444
    }
}

/**
 * INV-AC-30132, INV-REQ-1007: what `JooqPendingChangeRepository.propose` reports as superseded, over a real PostgreSQL
 * on the runtime login with tenancy-kernel's signed binding, so row-level security decides what each tenant sees.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PendingChangeSupersedeDbTest {
    private val database = ChangeDatabase()
    private val tenants = TenantContextImpl()
    private val keys =
        object : BindingKeySource {
            override fun currentKey() = database.key.copyOf()

            override fun previousKey(): ByteArray? = null
        }
    private val tx = TransactionRunnerImpl(TenantAwareDataSource(database.runtimeSource()), tenants, null, keys)
    private val dsl =
        DSL.using(
            TenancyJooq.configure(
                DefaultConfiguration().set(SQLDialect.POSTGRES),
                tables(),
                tenants,
                tx,
            ),
        )
    private val changes = JooqPendingChangeRepository(dsl, Clock.systemUTC())

    @AfterAll
    fun stop() = database.close()

    private fun tables() =
        Masterdata.MASTERDATA.let { schema ->
            val present = schema.tables.map { "${schema.name}.${it.name}" }.toSet()
            val definerFunctions =
                listOf(
                    "write_installation_setting",
                    "config_purge_tenant",
                    "stale_record_tenants",
                    "connection_expiry_tenants",
                ).map { "masterdata.$it" }
            TableClasses
                .of(
                    platformScoped =
                        (
                            definerFunctions +
                                ConfigSchema.platformScopedTables("masterdata") +
                                OutboxSchema.platformScopedTables("masterdata") +
                                JobSchema.platformScopedTables("masterdata")
                        ).distinct().filter { it in present },
                    reference = emptyList(),
                ).verify(listOf(schema))
        }

    private fun newTenant() = TenantId(UUID.randomUUID())

    private fun <T> inTenant(
        tenant: TenantId,
        block: () -> T,
    ): T = tenants.bind(tenant, PROPOSER.value) { tx.inTransaction { block() } }

    private fun version(
        constitution: Constitution = COMPANY,
        effectiveFrom: LocalDate = DATE,
        entity: EntityRef = ENTITY,
    ) = TripleVersion(entity, constitution, IdentityTriple("SENDER-1", "SUPPLIER-1", "M90000001A"), effectiveFrom)

    private fun propose(
        tenant: TenantId,
        version: TripleVersion = version(),
    ): ProposalOutcome = inTenant(tenant) { changes.propose(version, PROPOSER) }

    private fun state(
        tenant: TenantId,
        outcome: ProposalOutcome,
    ) = inTenant(tenant) { checkNotNull(changes.find(ENTITY, outcome.change.changeRef)).state }

    @Test
    fun `INV-AC-30132 a first proposal reports no superseded change`() {
        val tenant = newTenant()

        val first = propose(tenant)

        assertThat(first.supersededChangeRef).isNull()
        assertThat(first.change.state).isEqualTo(ChangeState.PENDING_CONFIRMATION)
        assertThat(inTenant(tenant) { changes.find(ENTITY, first.change.changeRef) }).isEqualTo(first.change)
    }

    @Test
    fun `INV-AC-30132 a second proposal of the same key names the change it superseded`() {
        val tenant = newTenant()
        val first = propose(tenant)

        val second = propose(tenant)

        assertThat(second.supersededChangeRef).isEqualTo(first.change.changeRef)
        assertThat(second.change.changeRef).isNotEqualTo(first.change.changeRef)
        assertThat(state(tenant, first)).isEqualTo(ChangeState.SUPERSEDED)
        assertThat(state(tenant, second)).isEqualTo(ChangeState.PENDING_CONFIRMATION)
        assertThat(inTenant(tenant) { changes.find(ENTITY, second.change.changeRef) }).isEqualTo(second.change)

        // The next one names only the change still pending, not the one superseded before.
        assertThat(propose(tenant).supersededChangeRef).isEqualTo(second.change.changeRef)
    }

    @Test
    fun `INV-AC-30132 another effective date supersedes nothing`() {
        val tenant = newTenant()
        val first = propose(tenant)

        val other = propose(tenant, version(effectiveFrom = DATE.plusDays(1)))

        assertThat(other.supersededChangeRef).isNull()
        assertThat(state(tenant, first)).isEqualTo(ChangeState.PENDING_CONFIRMATION)
    }

    @Test
    fun `INV-AC-30132 another constitution supersedes nothing`() {
        val tenant = newTenant()
        val first = propose(tenant)

        val other = propose(tenant, version(constitution = PARTNERSHIP))

        assertThat(other.supersededChangeRef).isNull()
        assertThat(state(tenant, first)).isEqualTo(ChangeState.PENDING_CONFIRMATION)
    }

    @Test
    fun `INV-AC-30132 a confirmed change of the same key is not superseded`() {
        val tenant = newTenant()
        val first = propose(tenant)
        assertThat(inTenant(tenant) { changes.markConfirmed(first.change, CONFIRMER) }).isTrue()

        val next = propose(tenant)

        assertThat(next.supersededChangeRef).isNull()
        assertThat(state(tenant, first)).isEqualTo(ChangeState.CONFIRMED)
    }

    @Test
    fun `INV-AC-30132 a pending change of the same key in another tenant is not superseded`() {
        val tenant = newTenant()
        val first = propose(tenant)

        val other = propose(newTenant())

        assertThat(other.supersededChangeRef).isNull()
        assertThat(state(tenant, first)).isEqualTo(ChangeState.PENDING_CONFIRMATION)
    }

    @Test
    fun `INV-AC-30132 a proposal that would supersede two pending changes throws and stores nothing`() {
        val tenant = newTenant()
        val first = propose(tenant)
        // The repository never stores two pending rows of one key one after the other, so the second is copied in.
        val definition =
            database
                .strings("select indexdef from pg_indexes where schemaname = 'masterdata' and indexname = '$INDEX'")
                .single()
        database.execute("drop index masterdata.$INDEX")
        try {
            database.superuser { c ->
                c.createStatement().use {
                    val copied =
                        it.executeUpdate(
                            "insert into masterdata.identity_triple_change " +
                                "select (jsonb_populate_record(r, jsonb_build_object('id', gen_random_uuid(), " +
                                "'change_ref', 'ITC-COPY'))).* from masterdata.identity_triple_change r " +
                                "where r.change_ref = '${first.change.changeRef}'",
                        )
                    check(copied == 1) { "no row was copied" }
                }
            }
            val before = rows(tenant)

            assertThatThrownBy { propose(tenant) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("at most one pending change")

            assertThat(rows(tenant)).isEqualTo(before).hasSize(2)
        } finally {
            database.execute(
                "delete from masterdata.identity_triple_change " +
                    "where tenant_id = '${tenant.value}' and change_ref = 'ITC-COPY'",
                definition,
            )
        }
    }

    @Test
    fun `INV-AC-30132 another entity supersedes nothing`() {
        val tenant = newTenant()
        val first = propose(tenant)

        val other = propose(tenant, version(entity = EntityRef("E-002")))

        assertThat(other.supersededChangeRef).isNull()
        assertThat(state(tenant, first)).isEqualTo(ChangeState.PENDING_CONFIRMATION)
    }

    @Test
    fun `INV-AC-30694 of two overlapping first proposals the second is a conflict and stores nothing`() {
        val tenant = newTenant()

        val (first, second) = overlapping(tenant)

        assertThat(second.exceptionOrNull()).isInstanceOf(ConcurrentProposalConflict::class.java)
        assertThat(rows(tenant)).containsExactly(Triple(first.change.changeRef, "PENDING_CONFIRMATION", 0L))
    }

    @Test
    fun `INV-AC-30694 an overlapping proposal over a pending change loses and a later one succeeds`() {
        val tenant = newTenant()
        val pending = propose(tenant)

        val (first, second) = overlapping(tenant)

        assertThat(first.supersededChangeRef).isEqualTo(pending.change.changeRef)
        assertThat(second.exceptionOrNull()).isInstanceOf(ConcurrentProposalConflict::class.java)
        assertThat(rows(tenant)).containsExactlyInAnyOrder(
            Triple(pending.change.changeRef, "SUPERSEDED", 1L),
            Triple(first.change.changeRef, "PENDING_CONFIRMATION", 0L),
        )

        val later = propose(tenant)

        assertThat(later.supersededChangeRef).isEqualTo(first.change.changeRef)
        assertThat(rows(tenant)).containsExactlyInAnyOrder(
            Triple(pending.change.changeRef, "SUPERSEDED", 1L),
            Triple(first.change.changeRef, "SUPERSEDED", 1L),
            Triple(later.change.changeRef, "PENDING_CONFIRMATION", 0L),
        )
    }

    @Test
    fun `INV-AC-30694 the violation of an index with a longer name is not a concurrent proposal conflict`() {
        val tenant = newTenant()
        propose(tenant)
        // One pending change per entity and constitution, in this tenant only: another effective date violates it.
        database.execute(
            "create unique index ${INDEX}_probe on masterdata.identity_triple_change " +
                "(tenant_id, entity_ref, constitution) " +
                "where state = 'PENDING_CONFIRMATION' and tenant_id = '${tenant.value}'",
        )
        try {
            val thrown = catchThrowable { propose(tenant, version(effectiveFrom = DATE.plusDays(1))) }

            assertThat(thrown)
                .isNotInstanceOf(ConcurrentProposalConflict::class.java)
                .hasStackTraceContaining("\"${INDEX}_probe\"")
            assertThat(rows(tenant)).hasSize(1)
        } finally {
            database.execute("drop index masterdata.${INDEX}_probe")
        }
    }

    /**
     * Two proposals of one key on two runtime connections: the first one's transaction stays open until the second one
     * waits on a lock. Returns the first outcome, committed, and what became of the second.
     */
    private fun overlapping(tenant: TenantId): Pair<ProposalOutcome, Result<ProposalOutcome>> {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val (first, second) =
                inTenant(tenant) {
                    val first = changes.propose(version(), PROPOSER)
                    val second = executor.submit(Callable { runCatching { propose(tenant) } })
                    awaitLockWait(second)
                    first to second
                }
            return first to second.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun awaitLockWait(second: Future<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        val waiting =
            "select count(*) from pg_stat_activity " +
                "where usename = 'masterdata_runtime' and wait_event_type = 'Lock'"
        while (database.strings(waiting).single() != "1") {
            check(!second.isDone) { "the second proposal ended without waiting on a lock" }
            check(System.nanoTime() < deadline) { "the second proposal never waited on a lock" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** Every stored change of [tenant] as (changeRef, state, version), read past row-level security. */
    private fun rows(tenant: TenantId): List<Triple<String, String, Long>> =
        database.superuser { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "select change_ref, state, version from masterdata.identity_triple_change " +
                            "where tenant_id = '${tenant.value}' order by change_ref",
                    ).use { result ->
                        generateSequence {
                            if (result.next()) {
                                Triple(result.getString(1), result.getString(2), result.getLong(3))
                            } else {
                                null
                            }
                        }.toList()
                    }
            }
        }

    private companion object {
        val ENTITY = EntityRef("E-001")
        val COMPANY = Constitution("COMPANY")
        val PARTNERSHIP = Constitution("PARTNERSHIP")
        val DATE: LocalDate = LocalDate.of(2026, 1, 1)
        val PROPOSER = PersonRef("person-proposer")
        val CONFIRMER = PersonRef("person-confirmer")
        const val INDEX = "identity_triple_change_one_pending"
        const val WAIT_SECONDS = 30L
        const val POLL_MILLIS = 20L
    }
}

/**
 * INV-AC-30694: the migration over rows that already break the rule, run as it runs in an installation, by the table's
 * owner `masterdata_migrate` under forced row-level security and with no tenant bound. The superuser stores the rows
 * and reads them back.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PendingChangeMigrationDbTest {
    private val database = ChangeDatabase(target = "202611290900")

    @AfterAll
    fun stop() = database.close()

    /** One row to store; [key] is (entity, constitution, effective date) and [minute] places `created_at`. */
    private data class Stored(
        val tenant: UUID,
        val id: Int,
        val minute: Int,
        val key: Triple<String, String, String> = KEY,
        val state: String = "PENDING_CONFIRMATION",
    )

    private fun uuid(number: Int) = "00000000-0000-7000-8000-%012d".format(Locale.ROOT, number)

    private fun store(row: Stored) {
        val confirmedBy = if (row.state == "CONFIRMED") "'person-confirmer'" else "null"
        val at = "timestamptz '2026-01-01 00:00:00+00' + interval '${row.minute} minutes'"
        database.execute(
            "insert into masterdata.identity_triple_change (id, tenant_id, change_ref, entity_ref, constitution, " +
                "sender_id, supplier_id, supplier_gstn, effective_from, state, proposed_by, confirmed_by, " +
                "created_at, updated_at, version) values ('${uuid(row.id)}', '${row.tenant}', 'ITC-${row.id}', " +
                "'${row.key.first}', '${row.key.second}', 'SENDER-1', 'SUPPLIER-1', 'M90000001A', " +
                "'${row.key.third}', '${row.state}', 'person-proposer', $confirmedBy, $at, $at, 3)",
        )
    }

    /** Every stored row by id: (state, version, updated_at). */
    private fun stored(): Map<String, Triple<String, String, String>> =
        database
            .strings(
                "select id || '|' || state || '|' || version || '|' || updated_at " +
                    "from masterdata.identity_triple_change",
            ).map { it.split('|') }
            .associate { it[0] to Triple(it[1], it[2], it[3]) }

    /** The SQL of the new file in one transaction under `SET ROLE masterdata_migrate`; returns its `now()`. */
    private fun migrateAsOwner(): String {
        database.execute(
            "grant usage, create on schema masterdata to masterdata_migrate",
            "alter table masterdata.identity_triple_change owner to masterdata_migrate",
        )
        val sql = Files.readString(Path.of("src", "main", "resources", "db", "migration", MIGRATION))
        return database.superuser { c ->
            c.autoCommit = false
            c.createStatement().use { st ->
                st.execute("set local role masterdata_migrate")
                st.execute(sql)
                val now =
                    st.executeQuery("select now()::text").use {
                        it.next()
                        it.getString(1)
                    }
                c.commit()
                now
            }
        }
    }

    private fun smallerId(key: Int) = FIRST_TIED_ID + 2 * key

    /**
     * [TIED_KEYS] further keys of [tenant], each two pending rows tied on `created_at`: SQL fixes no order among ties,
     * so one key alone may keep the right row by chance. The greater id is stored first for even keys, last for odd.
     */
    private fun tiedKeys(tenant: UUID): List<Stored> =
        (0 until TIED_KEYS).flatMap { number ->
            val key = KEY.copy(first = "E-T%02d".format(Locale.ROOT, number))
            val ascending = listOf(smallerId(number), smallerId(number) + 1)
            val ids = if (number % 2 == 0) ascending.reversed() else ascending
            ids.map { Stored(tenant, it, 2, key) }
        }

    @Test
    fun `INV-AC-30694 the migration keeps the latest pending change of each key and changes no other row`() {
        val one = UUID.fromString(TENANT_ONE)
        val two = UUID.fromString(TENANT_TWO)
        // Tenant one, key K: an older row and two of the same latest created_at, the greater id stored first.
        val tenantOne = listOf(Stored(one, 11, 1), Stored(one, 13, 2), Stored(one, 12, 2))
        // Tenant two, the same K, every row later than tenant one's; here the greater id is stored last.
        val tenantTwo = listOf(Stored(two, 21, 11), Stored(two, 22, 12), Stored(two, 23, 12))
        // Each differs from K in one column only and is later than every row of tenant one under K.
        val neighbours =
            listOf(
                Stored(one, 31, 5, KEY.copy(first = "E-002")),
                Stored(one, 32, 6, KEY.copy(second = "PARTNERSHIP")),
                Stored(one, 33, 7, KEY.copy(third = "2026-01-02")),
            )
        val settled = listOf(Stored(one, 41, 3, state = "CONFIRMED"), Stored(one, 42, 4, state = "SUPERSEDED"))
        (tenantOne + tenantTwo + neighbours + settled + tiedKeys(one)).forEach(::store)
        val before = stored()
        assertThat(before).hasSize(NAMED_ROWS + 2 * TIED_KEYS)

        val migratedAt = migrateAsOwner()

        val tied = 0 until TIED_KEYS
        val superseded = (listOf(11, 12, 21, 22) + tied.map(::smallerId)).map(::uuid)
        val expected =
            before.mapValues { (id, row) ->
                if (id in superseded) Triple("SUPERSEDED", "4", migratedAt) else row
            }
        assertThat(stored()).containsExactlyInAnyOrderEntriesOf(expected)
        val kept = listOf(13, 23) + tied.map { smallerId(it) + 1 }
        assertThat(kept.map { stored().getValue(uuid(it)).first })
            .containsOnly("PENDING_CONFIRMATION")
        assertThat(
            database.strings(
                "select count(*) from pg_indexes " +
                    "where schemaname = 'masterdata' and indexname = 'identity_triple_change_one_pending'",
            ),
        ).containsExactly("1")
        assertThat(
            database.strings(
                "select relrowsecurity::text || ',' || relforcerowsecurity::text from pg_class " +
                    "where oid = 'masterdata.identity_triple_change'::regclass",
            ),
        ).containsExactly("true,true")
    }

    private companion object {
        const val MIGRATION = "V202611300900__one_pending_identity_triple_change.sql"
        const val TENANT_ONE = "00000000-0000-7000-9000-000000000001"
        const val TENANT_TWO = "00000000-0000-7000-9000-000000000002"
        const val NAMED_ROWS = 11
        const val TIED_KEYS = 32
        const val FIRST_TIED_ID = 1001
        val KEY = Triple("E-001", "COMPANY", "2026-01-01")
    }
}
