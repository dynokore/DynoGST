package com.dynokore.gst.controlPlane.adapters

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readLines

/**
 * INV-AC-30407: the migrations run on a database prepared the way platform-release provisioning prepares one for
 * control-plane-svc, and the catalog, the privileges and the migration files hold only the derived names. The
 * preparation is that of [PostgresDb]: roles.sql, then schema.sql with the signed-binding functions, as the superuser;
 * then every migration, applied by Flyway as control_plane_migrate in the schema control_plane.
 */
class DerivedSchemaNamesIT {
    @Test
    fun `INV-AC-30407 the database is prepared as provisioning prepares it`() {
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
        val versions =
            migrationFiles()
                .filter { it.extension == "sql" }
                .map { it.name.removePrefix("V").substringBefore("__") }
                .sorted()

        versions.shouldNotBeEmpty()
        rows(
            "select version from control_plane.flyway_schema_history " +
                "where type = 'SQL' and success and installed_by = 'control_plane_migrate' order by version",
        ) shouldBe versions
        rows("select script from control_plane.flyway_schema_history where not success").shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30407 the catalog holds no schema controlplane`() {
        rows("select nspname from pg_namespace where nspname = 'controlplane'").shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30407 the catalog holds no role whose name starts with controlplane`() {
        rows("select rolname from pg_roles where starts_with(rolname, 'controlplane')").shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30407 the runtime login can write no table outside the schema control_plane`() {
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
        Files.walk(Path.of(System.getProperty("gst.migrations.dir"))).use { paths ->
            paths.filter { it.isRegularFile() }.toList()
        }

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

    /** One column of a catalog read on the prepared database, as the superuser. */
    private fun rows(sql: String): List<String> {
        prepared
        return PostgresDb.adminConnection().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    generateSequence { if (result.next()) result.getString(1) else null }.toList()
                }
            }
        }
    }

    private companion object {
        val OLD_NAME = Regex("""\bcontrolplane""")

        /** Every ordinary and partitioned table of the database. */
        const val TABLES =
            "from pg_class c join pg_namespace n on n.oid = c.relnamespace where c.relkind in ('r', 'p')"

        /** The database preparation: the first use of [PostgresDb] prepares the database and runs the migrations. */
        val prepared: Unit by lazy {
            PostgresDb.adminConnection().close()
        }
    }
}
