package com.dynokore.gst.controlPlane.adapters

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.output.MigrateResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readLines

/**
 * INV-AC-30407: the migrations run on a database prepared the way platform-release provisioning prepares one for
 * control-plane-svc (roles.sql, then schema.sql with the signed-binding functions, as the superuser; then every
 * migration as control_plane_migrate in the schema control_plane), and the catalog, the privileges and the migration
 * files hold only the derived names. The database is this class's own, so no other test adds to its catalog.
 */
class DerivedSchemaNamesIT {
    @Test
    fun `INV-AC-30407 the database is prepared as provisioning prepares it`() {
        migrated.getOrThrow()

        rows(
            "select pg_get_userbyid(nspowner) from pg_namespace where nspname = 'control_plane'",
        ) shouldBe listOf("control_plane_migrate")
        rows(
            "select has_database_privilege('control_plane_migrate', current_database(), 'CREATE')::text",
        ) shouldBe listOf("false")
        rows(
            "select rolname || ' ' || rolcanlogin::text from pg_roles " +
                "where rolname in ('control_plane_migrate', 'control_plane_runtime', 'control_plane_sys') " +
                "order by rolname",
        ) shouldBe
            listOf("control_plane_migrate true", "control_plane_runtime true", "control_plane_sys false")
        rows(
            "select pg_has_role('control_plane_migrate', 'control_plane_sys', 'MEMBER')::text",
        ) shouldBe listOf("true")
    }

    @Test
    fun `INV-AC-30407 every migration succeeds as control_plane_migrate in the schema control_plane`() {
        val result = migrated.getOrThrow()
        val files = migrationFiles().filter { it.extension == "sql" }

        files.shouldNotBeEmpty()
        result.success shouldBe true
        result.migrationsExecuted shouldBe files.size
    }

    @Test
    fun `INV-AC-30407 the catalog holds no schema controlplane`() {
        migrated.getOrThrow()

        rows("select nspname from pg_namespace where nspname = 'controlplane'").shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30407 the catalog holds no role whose name starts with controlplane`() {
        migrated.getOrThrow()

        rows("select rolname from pg_roles where starts_with(rolname, 'controlplane')").shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30407 the runtime login can write no table outside the schema control_plane`() {
        migrated.getOrThrow()

        // the same predicate finds writable tables inside the schema, and there are tables outside it to read
        rows(writableTables("n.nspname = 'control_plane'")).shouldNotBeEmpty()
        rows("select c.relname $TABLES and n.nspname <> 'control_plane'").shouldNotBeEmpty()
        rows(writableTables("n.nspname <> 'control_plane'")).shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30407 no line of a migration file names controlplane`() {
        val files = migrationFiles()

        files.shouldNotBeEmpty()
        files
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    "${file.name}:${index + 1}: $line".takeIf { OLD_NAME.containsMatchIn(line) }
                }
            }.shouldBeEmpty()
    }

    private fun migrationFiles(): List<Path> =
        Files.walk(migrations()).use { paths -> paths.filter { it.isRegularFile() }.toList() }

    /** The effective privileges of the runtime login: direct, through a role or through PUBLIC. */
    private fun writableTables(where: String): String =
        "select n.nspname || '.' || c.relname $TABLES and $where and (" +
            listOf("INSERT", "UPDATE", "DELETE", "TRUNCATE")
                .map { "has_table_privilege('control_plane_runtime', c.oid, '$it')" }
                .plus(
                    listOf("INSERT", "UPDATE")
                        .map { "has_any_column_privilege('control_plane_runtime', c.oid, '$it')" },
                ).joinToString(" or ") +
            ") order by 1"

    private fun rows(sql: String): List<String> =
        admin().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    generateSequence { if (result.next()) result.getString(1) else null }.toList()
                }
            }
        }

    companion object {
        private val OLD_NAME = Regex("""\bcontrolplane""")

        /** Every ordinary and partitioned table of the database. */
        private const val TABLES =
            "from pg_class c join pg_namespace n on n.oid = c.relnamespace where c.relkind in ('r', 'p')"
        private const val STARTUP_MINUTES = 3L
        private const val STARTUP_ATTEMPTS = 3

        private fun migrations(): Path = Path.of(System.getProperty("gst.migrations.dir"))

        private val container: PostgreSQLContainer<*> by lazy {
            PostgreSQLContainer(
                DockerImageName.parse(System.getProperty("gst.pg.image")).asCompatibleSubstituteFor("postgres"),
            ).withStartupTimeout(Duration.ofMinutes(STARTUP_MINUTES))
                .withStartupAttempts(STARTUP_ATTEMPTS)
                .withCommand(
                    "postgres",
                    "-c",
                    "fsync=off",
                    "-c",
                    "synchronous_commit=off",
                    "-c",
                    "full_page_writes=off",
                )
        }

        private var started = false

        /** The preparation and the migrations, once; a failure fails every case that reads the database. */
        private val migrated: Result<MigrateResult> by lazy { runCatching { prepare() } }

        private fun prepare(): MigrateResult {
            val sql = Path.of(System.getProperty("gst.sql.dir"))
            val script = Files.createTempFile("derived-names-init-", ".sql")
            try {
                Files.writeString(
                    script,
                    Files.readString(sql.resolve("roles.sql")) + "\n" + Files.readString(sql.resolve("schema.sql")),
                )
                container.withCopyFileToContainer(
                    MountableFile.forHostPath(script, 0b110_100_100),
                    "/docker-entrypoint-initdb.d/10-init.sql",
                )
                started = true
                container.start()
            } finally {
                Files.deleteIfExists(script)
            }
            return Flyway
                .configure()
                .dataSource(container.jdbcUrl, "control_plane_migrate", "control_plane_migrate_pw")
                .locations("filesystem:" + migrations())
                .schemas("control_plane")
                .defaultSchema("control_plane")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate()
        }

        private fun admin(): Connection =
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password)

        @JvmStatic
        @AfterAll
        fun stop() {
            if (started) container.stop()
        }
    }
}
