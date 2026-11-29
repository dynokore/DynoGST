package com.dynokore.gst.masterdata.adapters

import com.dynokore.gst.masterdata.adapters.persistence.JooqPendingChangeRepository
import com.dynokore.gst.masterdata.adapters.persistence.jooq.Masterdata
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
import java.util.UUID

/** One PostgreSQL migrated as the installation migrates it: provisioning, the binding functions, then Flyway. */
private class ChangeDatabase : AutoCloseable {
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
    ) = TripleVersion(ENTITY, constitution, IdentityTriple("SENDER-1", "SUPPLIER-1", "M90000001A"), effectiveFrom)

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
    }
}
