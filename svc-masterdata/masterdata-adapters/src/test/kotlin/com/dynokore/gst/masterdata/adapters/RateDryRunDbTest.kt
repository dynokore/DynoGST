package com.dynokore.gst.masterdata.adapters

import com.dynokore.gst.catalogue.ErrorCode
import com.dynokore.gst.masterdata.adapters.events.MasterdataEventCatalogue
import com.dynokore.gst.masterdata.adapters.events.ReferenceRateLoadedOutbox
import com.dynokore.gst.masterdata.adapters.http.ApiRefusal
import com.dynokore.gst.masterdata.adapters.http.CatalogueRefusal
import com.dynokore.gst.masterdata.adapters.http.RateDryRuns
import com.dynokore.gst.masterdata.adapters.http.RateImport
import com.dynokore.gst.masterdata.adapters.http.RateImportAudit
import com.dynokore.gst.masterdata.adapters.http.ReviewedImports
import com.dynokore.gst.masterdata.adapters.persistence.JooqRateDryRunStore
import com.dynokore.gst.masterdata.adapters.persistence.JooqRateImportDryRunLinks
import com.dynokore.gst.masterdata.adapters.persistence.JooqRateImportStore
import com.dynokore.gst.masterdata.adapters.persistence.JooqRateStore
import com.dynokore.gst.masterdata.adapters.persistence.ReviewedRateImportStore
import com.dynokore.gst.masterdata.adapters.persistence.jooq.Masterdata
import com.dynokore.gst.masterdata.application.gapreport.LongRunner
import com.dynokore.gst.masterdata.application.permission.TenantPermission
import com.dynokore.gst.masterdata.application.rate.ApprovedRateSources
import com.dynokore.gst.masterdata.application.rate.DryRunRateImport
import com.dynokore.gst.masterdata.application.rate.ElectedRate
import com.dynokore.gst.masterdata.application.rate.ElectedRateSource
import com.dynokore.gst.masterdata.application.rate.ImportRates
import com.dynokore.gst.masterdata.application.rate.ReadRateImportRecord
import com.dynokore.gst.masterdata.application.rate.ReviewedRateDryRun
import com.dynokore.gst.masterdata.contract.model.ImportRatesRequest
import com.dynokore.platform.configresolver.ConfigSchema
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.outboxandqueue.OutboxSchema
import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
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
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** One PostgreSQL migrated as the installation migrates it: provisioning, the binding functions, then Flyway. */
private class RateDatabase : AutoCloseable {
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

private fun RateDatabase.superuserValue(sql: String): String =
    superuser { c ->
        c.createStatement().use { st ->
            st.executeQuery(sql).use {
                it.next()
                it.getString(1)
            }
        }
    }

/** The rows a runtime connection with nothing bound reads; a refused read is 0 rows. */
private fun RateDatabase.unboundRows(): Int =
    runtimeSource().connection.use { c ->
        try {
            c.createStatement().use { st ->
                st.executeQuery("select count(*) from masterdata.rate_import_dry_run").use {
                    it.next()
                    it.getInt(1)
                }
            }
        } catch (_: SQLException) {
            0
        }
    }

/** The SQLSTATE of a copy of one stored dry run under [actor] and a new key, or null when the table takes it. */
private fun RateDatabase.insertAsActor(actor: String): String? =
    superuser { c ->
        val insert =
            "insert into masterdata.rate_import_dry_run " +
                "select (jsonb_populate_record(r, jsonb_build_object('id', gen_random_uuid(), " +
                "'dry_run_id', left(gen_random_uuid()::text, 36), 'actor_ref', ?::text))).* " +
                "from masterdata.rate_import_dry_run r limit 1"
        try {
            c.prepareStatement(insert).use {
                it.setString(1, actor)
                check(it.executeUpdate() == 1) { "no row was copied" }
            }
            null
        } catch (e: SQLException) {
            e.sqlState
        }
    }

private fun key(): UUID = UUID.randomUUID()

/**
 * INV-T-28563, INV-REQ-506: `dryRunRateImport`, `getRateImportDryRun` and the reviewed `importRates` through their
 * HTTP handlers, the real use cases, stores and outbox writer, over a real PostgreSQL on the runtime login with
 * tenancy-kernel's signed binding, so row-level security decides what each tenant sees. The permission answer, the
 * election and the approved sources are the test's.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // one class for the rate-file operations over one database, as ImportTest is for imports
class RateDryRunDbTest {
    private val database = RateDatabase()
    private val executor = Executors.newFixedThreadPool(2)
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
    private val clock = Clock.systemUTC()
    private val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    private val rates = JooqRateStore(dsl, clock)
    private val records = JooqRateImportStore(dsl, clock, mapper)
    private val dryRunStore = JooqRateDryRunStore(dsl, clock, mapper)
    private val links = JooqRateImportDryRunLinks(dsl)
    private val elected = ElectedRateSource { _, _ -> ElectedRate("MAS", "DAILY") }
    private val approved = ApprovedRateSources { _, _, _ -> true }
    private val runner = LongRunner(tenants, executor, Duration.ofSeconds(30))
    private val publisher =
        ReferenceRateLoadedOutbox(
            JdbcOutboxWriter(
                dsl,
                "masterdata",
                "masterdata-svc",
                "masterdata-svc-0",
                MasterdataEventCatalogue.load(),
                clock,
            ),
            mapper,
            tenants,
            tx,
            records,
        )

    /** Every permission question, as (person, key). */
    private val asked = CopyOnWriteArrayList<Pair<String, String>>()
    private val permission =
        TenantPermission { person, key ->
            asked += person to key
            key in HELD[person].orEmpty()
        }
    private val reviewed = ReviewedRateDryRun(tx, dryRunStore, tenants)
    private val importRates =
        RateImport(
            ReviewedImports { id ->
                ImportRates(
                    tx,
                    rates,
                    elected,
                    approved,
                    publisher,
                    ReviewedRateImportStore(records, links, id),
                    clock,
                    runner,
                )
            },
            reviewed,
            links,
            tx,
            ReadRateImportRecord(tx, records),
            permission,
            tenants,
            mapper,
            RateImportAudit { _, _, _, _, _, _ -> },
        )
    private val dryRuns =
        RateDryRuns(
            DryRunRateImport(tx, rates, elected, approved, dryRunStore, tenants, runner),
            dryRunStore,
            tx,
            permission,
            tenants,
            mapper,
        )

    @AfterAll
    fun stop() {
        executor.shutdownNow()
        database.close()
    }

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

    private fun <T> bound(
        tenant: TenantId,
        actor: String = IMPORTER,
        block: () -> T,
    ): T = tenants.bind(tenant, actor, block)

    private fun newTenant() = TenantId(UUID.randomUUID())

    /** The rate file a test sends; the defaults are the file the dry runs review. */
    private data class RateFileBody(
        val rows: List<Pair<String, String>> = listOf(DAY_1 to "1.35000000", DAY_2 to "1.36000000"),
        val source: String = "MAS",
        val entity: String = "E-001",
        val fileHash: String? = "sha256:file-1",
        val rowCount: Int = rows.size,
        val dryRunId: String? = null,
    )

    private fun request(
        vararg rows: Pair<String, String>,
        dryRunId: String? = null,
    ) = request(
        if (rows.isEmpty()) RateFileBody(dryRunId = dryRunId) else RateFileBody(rows.toList(), dryRunId = dryRunId),
    )

    private fun request(file: RateFileBody): ImportRatesRequest {
        val json = mapper.createObjectNode()
        json.put("source", file.source)
        json.putObject("dateRange").put("from", DAY_1).put("to", DAY_2)
        json.putArray("currencyPairs").add("USD/SGD")
        json.put("entityRef", file.entity)
        file.fileHash?.let { json.put("fileHash", it) }
        json.put("rowCount", file.rowCount)
        file.dryRunId?.let { json.put("dryRunId", it) }
        val array = json.putArray("rows")
        file.rows.forEach { (date, rate) ->
            array
                .addObject()
                .put("currency", "USD")
                .put("date", date)
                .put("rate", rate)
        }
        return mapper.readValue(json.toString(), ImportRatesRequest::class.java)
    }

    private fun dryRun(
        tenant: TenantId,
        request: ImportRatesRequest = request(),
    ): String = bound(tenant) { checkNotNull(dryRuns.start(request).body).dryRunId }

    private fun count(
        table: String,
        tenant: TenantId,
    ): Int =
        database.superuser { c ->
            c.createStatement().use { st ->
                st.executeQuery("select count(*) from masterdata.$table where tenant_id = '${tenant.value}'").use {
                    it.next()
                    it.getInt(1)
                }
            }
        }

    /** What an apply writes: the rate rows, the outbox rows and the import records of [tenant]. */
    private fun written(tenant: TenantId) =
        Triple(count("exchange_rate", tenant), count("outbox", tenant), count("rate_import", tenant))

    private fun assertMdm019(
        tenant: TenantId,
        request: ImportRatesRequest,
        case: String,
    ) {
        val before = written(tenant)
        val thrown = catchThrowable { bound(tenant) { importRates.handle(request, key()) } }
        assertThat(thrown).describedAs(case).isInstanceOf(CatalogueRefusal::class.java)
        val refusal = thrown as CatalogueRefusal
        assertThat(refusal.code).describedAs(case).isEqualTo(ErrorCode.MDM_019).isNotEqualTo(ErrorCode.MDM_009)
        assertThat(refusal.status).describedAs(case).isEqualTo(UNPROCESSABLE)
        assertThat(written(tenant)).describedAs(case).isEqualTo(before)
    }

    private fun assertRefused(
        code: ClosedErrorCode,
        case: String,
        call: () -> Unit,
    ) {
        val thrown = catchThrowable(call)
        assertThat(thrown).describedAs(case).isInstanceOf(ApiRefusal::class.java)
        assertThat((thrown as ApiRefusal).code).describedAs(case).isEqualTo(code)
    }

    /** Rejects, in the database, every insert of the ReferenceRateLoaded outbox row and no other; removed after. */
    private fun <T> withRejectedOutboxInsert(block: () -> T): T {
        val setup =
            listOf(
                "create function masterdata.t30530_reject() returns trigger language plpgsql as " +
                    "\$\$ begin raise exception 'ReferenceRateLoaded insert rejected' using errcode = 'P0001'; " +
                    "end \$\$",
                "create trigger t30530_reject before insert on masterdata.outbox for each row " +
                    "when (new.type = '${ReferenceRateLoadedOutbox.EVENT_TYPE}') " +
                    "execute function masterdata.t30530_reject()",
            )
        database.superuser { c -> c.createStatement().use { st -> setup.forEach { st.execute(it) } } }
        try {
            return block()
        } finally {
            database.superuser { c ->
                c.createStatement().use {
                    it.execute("drop trigger t30530_reject on masterdata.outbox")
                    it.execute("drop function masterdata.t30530_reject()")
                }
            }
        }
    }

    private fun scalar(sql: String): List<String> =
        database.superuser { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use {
                    val out = mutableListOf<String>()
                    while (it.next()) out += it.getString(1)
                    out
                }
            }
        }

    @Test
    fun `INV-AC-30529 a rejected ReferenceRateLoaded insert fails the apply and commits no rate and no outbox row`() {
        val tenant = newTenant()
        val id = dryRun(tenant)

        val thrown =
            withRejectedOutboxInsert {
                catchThrowable { bound(tenant) { importRates.handle(request(dryRunId = id), key()) } }
            }

        assertThat(thrown).isNotNull()
        assertThat(count("exchange_rate", tenant)).isZero()
        assertThat(count("outbox", tenant)).isZero()
        assertThat(scalar("select state from masterdata.rate_import where tenant_id = '${tenant.value}'"))
            .containsExactly("FAILED")
    }

    @Test
    fun `INV-AC-30529 an accepted insert commits the rates, the SUCCEEDED record and one row in one transaction`() {
        val tenant = newTenant()
        val id = dryRun(tenant)

        val applied = bound(tenant) { importRates.handle(request(dryRunId = id), key()) }

        assertThat(applied.statusCode.value()).isEqualTo(CREATED)
        assertThat(written(tenant)).isEqualTo(Triple(2, 1, 1))
        assertThat(scalar("select state from masterdata.rate_import where tenant_id = '${tenant.value}'"))
            .containsExactly("SUCCEEDED")
        assertThat(
            scalar(
                "select count(*) from masterdata.outbox where tenant_id = '${tenant.value}' " +
                    "and type = '${ReferenceRateLoadedOutbox.EVENT_TYPE}'",
            ),
        ).containsExactly("1")
        val outboxXmin = scalar("select xmin::text from masterdata.outbox where tenant_id = '${tenant.value}'")
        val rateXmins = scalar("select xmin::text from masterdata.exchange_rate where tenant_id = '${tenant.value}'")
        assertThat(rateXmins).hasSize(2)
        assertThat(outboxXmin).hasSize(1)
        assertThat(rateXmins).containsOnly(outboxXmin.single())
    }

    @Test
    fun `INV-AC-28562 a dry run previews the file and leaves the rate table and the outbox unchanged`() {
        val tenant = newTenant()
        val first = request(DAY_1 to "1.30000000")
        bound(tenant) {
            importRates.handle(request(DAY_1 to "1.30000000", dryRunId = dryRun(tenant, first)), key())
        }
        val before = written(tenant)
        assertThat(before).isEqualTo(Triple(1, 1, 1))

        val answer = bound(tenant) { dryRuns.start(request(DAY_1 to "1.35000000", DAY_2 to "0")) }

        assertThat(answer.statusCode.value()).isEqualTo(OK)
        val result = checkNotNull(answer.body)
        assertThat(result.rowCount).isEqualTo(2)
        assertThat(result.validCount).isEqualTo(1)
        assertThat(result.rejectedRows.map { it.row to it.code }).containsExactly(2 to ErrorCode.MDM_015.code)
        assertThat(result.preview.createCount).isZero()
        assertThat(result.preview.supersedeCount).isEqualTo(1)
        assertThat(
            result.preview.changes
                .single()
                .oldRate,
        ).isEqualByComparingTo(BigDecimal("1.30"))
        assertThat(
            result.preview.changes
                .single()
                .newRate,
        ).isEqualByComparingTo(BigDecimal("1.35"))
        assertThat(written(tenant)).isEqualTo(before)
        val status = checkNotNull(bound(tenant) { dryRuns.read(result.dryRunId) }.body)
        assertThat(status.state.name).isEqualTo("SUCCEEDED")
        assertThat(status.result).isEqualTo(result)
        assertThat(written(tenant)).isEqualTo(before)
    }

    @Test
    fun `INV-AC-28562 an apply naming its matching dry run stores the rates and records the dryRunId`() {
        val tenant = newTenant()
        val id = dryRun(tenant)

        val applied = bound(tenant) { importRates.handle(request(dryRunId = id), key()) }

        assertThat(applied.statusCode.value()).isEqualTo(CREATED)
        assertThat(checkNotNull(applied.body).appliedCount).isEqualTo(2)
        assertThat(written(tenant)).isEqualTo(Triple(2, 1, 1))
        val importId = checkNotNull(applied.body).importId
        val record = bound(tenant) { checkNotNull(importRates.readRecord(importId)?.body) }
        assertThat(record.dryRunId).isEqualTo(id)
        val stored =
            database.superuser { c ->
                c.createStatement().use { st ->
                    st.executeQuery("select dry_run_id from masterdata.rate_import where import_id = '$importId'").use {
                        it.next()
                        it.getString(1)
                    }
                }
            }
        assertThat(stored).isEqualTo(id)
    }

    @Test
    fun `INV-AC-28562 an apply without a matching succeeded dry run is 422 MDM-019 and writes nothing`() {
        val tenant = newTenant()
        val id = dryRun(tenant)
        val running = "RDR-running"
        val failed = "RDR-failed"
        bound(tenant) {
            val rows = checkNotNull(tx.inTransaction { dryRunStore.find(id) }).rows
            tx.inTransaction {
                listOf(running, failed).forEach {
                    dryRunStore.insertRunning(it, tenant, "E-001", IMPORTER, "MAS", "sha256:file-1", rows)
                }
                dryRunStore.fail(failed)
            }
        }
        val cases =
            mapOf(
                "no dryRunId" to request(),
                "an empty dryRunId" to request(dryRunId = ""),
                "a blank dryRunId" to request(dryRunId = "   "),
                "an unknown dryRunId" to request(dryRunId = "RDR-unknown"),
                "the id with a trailing space" to request(dryRunId = "$id "),
                "the id in upper case" to request(dryRunId = id.uppercase()),
                "the id with a letter added" to request(dryRunId = "${id}x"),
                "a wildcard id" to request(dryRunId = "*"),
                "a RUNNING dry run" to request(dryRunId = running),
                "a FAILED dry run" to request(dryRunId = failed),
                "another entity" to request(RateFileBody(entity = "E-0012", dryRunId = id)),
                "another file hash" to request(RateFileBody(fileHash = "sha256:file-2", dryRunId = id)),
                "no file hash" to request(RateFileBody(fileHash = null, dryRunId = id)),
                "one changed rate" to request(DAY_1 to "1.35000000", DAY_2 to "1.37000000", dryRunId = id),
                "reordered rows" to request(DAY_2 to "1.36000000", DAY_1 to "1.35000000", dryRunId = id),
                "a dropped row" to request(DAY_1 to "1.35000000", dryRunId = id),
                "an added row" to
                    request(DAY_1 to "1.35000000", DAY_2 to "1.36000000", DAY_2 to "1.36000000", dryRunId = id),
            )

        cases.forEach { (case, request) -> assertMdm019(tenant, request, case) }

        assertThat(written(tenant)).isEqualTo(Triple(0, 0, 0))
        // the refusals above are the dryRunId and the file, not the fixture: the matching apply is accepted
        assertThat(bound(tenant) { importRates.handle(request(dryRunId = id), key()) }.statusCode.value())
            .isEqualTo(CREATED)
    }

    @Test
    fun `INV-AC-28562 a file the file rules refuse keeps its code on both operations and stores nothing`() {
        val tenant = newTenant()
        listOf(
            request(RateFileBody(source = "MAS2")) to ErrorCode.MDM_012,
            request(RateFileBody(rowCount = 3)) to ErrorCode.SRT_001,
        ).forEach { (request, code) ->
            listOf<() -> Unit>(
                { bound(tenant) { dryRuns.start(request) } },
                { bound(tenant) { importRates.handle(request, key()) } },
            ).forEach { call ->
                val thrown = catchThrowable(call)
                assertThat(thrown).isInstanceOf(CatalogueRefusal::class.java)
                assertThat((thrown as CatalogueRefusal).code).isEqualTo(code)
            }
        }
        assertThat(written(tenant)).isEqualTo(Triple(0, 0, 0))
        assertThat(count("rate_import_dry_run", tenant)).isZero()
    }

    @Test
    fun `INV-AC-28562 a caller without exchange-rate import is refused 403 by every rate-file operation`() {
        val tenant = newTenant()
        val id = dryRun(tenant)
        listOf("IDN-NOBODY", LOOKALIKE).forEach { person ->
            val calls =
                mapOf<String, () -> Unit>(
                    "dryRunRateImport" to { bound(tenant, person) { dryRuns.start(request()) } },
                    // refused before the entity rule: a blank entity is not what answers
                    "dryRunRateImport without entity" to {
                        bound(tenant, person) { dryRuns.start(request(RateFileBody(entity = " "))) }
                    },
                    "getRateImportDryRun" to { bound(tenant, person) { dryRuns.read(id) } },
                    "getRateImportDryRun of an unknown id" to {
                        bound(tenant, person) { dryRuns.read("RDR-unknown") }
                    },
                    "importRates" to { bound(tenant, person) { importRates.handle(request(dryRunId = id), key()) } },
                )
            calls.forEach { (case, call) ->
                asked.clear()
                assertRefused(ClosedErrorCode.ACCESS_DENIED, "$person $case", call)
                assertThat(asked).containsExactly(person to "exchange-rate.import")
            }
        }
        assertThat(count("rate_import_dry_run", tenant)).isEqualTo(1)
        assertThat(written(tenant)).isEqualTo(Triple(0, 0, 0))
        // after the permission, the entity rule of importRates
        assertRefused(ClosedErrorCode.CONTRACT_VIOLATION, "a blank entityRef") {
            bound(tenant) { dryRuns.start(request(RateFileBody(entity = " "))) }
        }
        assertThat(count("rate_import_dry_run", tenant)).isEqualTo(1)
    }

    @Test
    fun `INV-AC-28562 a dry run of another tenant or another actor is not readable and applies for no other tenant`() {
        val tenant = newTenant()
        val other = newTenant()
        val id = dryRun(tenant)
        assertThat(bound(tenant) { dryRuns.read(id) }.statusCode.value()).isEqualTo(OK)

        assertRefused(ClosedErrorCode.NOT_FOUND, "cross-tenant read") { bound(other) { dryRuns.read(id) } }
        listOf(OTHER_IMPORTER, "$IMPORTER ").forEach { person ->
            assertRefused(ClosedErrorCode.NOT_FOUND, "actor '$person'") { bound(tenant, person) { dryRuns.read(id) } }
        }
        assertRefused(ClosedErrorCode.NOT_FOUND, "unknown id") { bound(tenant) { dryRuns.read("RDR-unknown") } }
        assertMdm019(other, request(dryRunId = id), "cross-tenant apply")
        assertThat(written(other)).isEqualTo(Triple(0, 0, 0))
        assertThat(bound(other) { tx.inTransaction { dryRunStore.find(id) } }).isNull()
    }

    @Test
    fun `INV-AC-28562 the dry run table forces row security and grants the runtime login no delete`() {
        dryRun(newTenant())
        val forced =
            "select (relrowsecurity and relforcerowsecurity)::text from pg_class " +
                "where oid = 'masterdata.rate_import_dry_run'::regclass"
        assertThat(database.superuserValue(forced)).isEqualTo("true")
        // every grantee but the owner, with every privilege: exactly the runtime login, and no DELETE
        val grants =
            "select string_agg(grantee || ':' || privilege_type, ',' order by grantee, privilege_type) " +
                "from information_schema.role_table_grants where table_schema = 'masterdata' " +
                "and table_name = 'rate_import_dry_run' and grantee <> current_user"
        assertThat(database.superuserValue(grants))
            .isEqualTo("masterdata_runtime:INSERT,masterdata_runtime:SELECT,masterdata_runtime:UPDATE")
        assertThat(database.unboundRows()).isZero()
    }

    @Test
    fun `INV-AC-28562 the dry run table refuses a blank actor and one with an ISO control character`() {
        dryRun(newTenant())
        assertThat(database.insertAsActor("IDN OPERATOR")).isNull()
        listOf("", " ", "\u00A0", "\u3000", "\uFEFF", " \t ", "a\n", "IDN\u0001X", "IDN\u007FX", "IDN\u0085X")
            .forEach {
                assertThat(database.insertAsActor(it))
                    .describedAs("actor %s", it.map(Char::code))
                    .isEqualTo(CHECK_VIOLATION)
            }
    }

    private companion object {
        const val DAY_1 = "2026-03-01"
        const val DAY_2 = "2026-03-02"
        const val IMPORTER = "IDN-OPERATOR"
        const val OTHER_IMPORTER = "IDN-OPERATOR-2"
        const val LOOKALIKE = "IDN-LOOKALIKE-IMPORTER"
        const val OK = 200
        const val CREATED = 201
        const val UNPROCESSABLE = 422
        const val CHECK_VIOLATION = "23514"
        val HELD =
            mapOf(
                IMPORTER to setOf("exchange-rate.import"),
                "$IMPORTER " to setOf("exchange-rate.import"),
                OTHER_IMPORTER to setOf("exchange-rate.import"),
                LOOKALIKE to setOf("exchange-rate.imports"),
            )
    }
}
