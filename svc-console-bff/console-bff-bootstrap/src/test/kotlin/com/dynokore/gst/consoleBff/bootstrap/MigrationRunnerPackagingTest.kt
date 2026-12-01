package com.dynokore.gst.consoleBff.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** The boot jar holds the launch path of the migration Job (INV-REQ-1189): library runner and Flyway's Spring Boot module. */
class MigrationRunnerPackagingTest {
    private fun nestedEntries(
        jar: ZipFile,
        name: String,
    ): Set<String> {
        val out = HashSet<String>()
        jar.getInputStream(jar.getEntry(name)).use {
            ZipInputStream(it).let { z ->
                generateSequence { z.nextEntry }.forEach { e ->
                    out +=
                        e.name
                }
            }
        }
        return out
    }

    private fun only(
        names: List<String>,
        regex: Regex,
        what: String,
    ): String {
        val hits = names.filter { regex.matches(it) }
        assertEquals(1, hits.size) { "exactly one entry must match $what, found $hits" }
        return hits.single()
    }

    @Test
    fun `INV-AC-31132 boot jar holds the PropertiesLauncher, the library runner, spring-boot-flyway and Flyway`() {
        val path = System.getProperty("gst.boot.jar") ?: fail<String>("system property gst.boot.jar is absent")
        val file = File(path)
        assertTrue(file.isFile, "the boot jar named by gst.boot.jar is missing: $path")
        ZipFile(file).use { jar ->
            val names =
                jar
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            assertTrue(
                "org/springframework/boot/loader/launch/PropertiesLauncher.class" in names,
                "PropertiesLauncher.class is missing",
            )
            val runtimeJar =
                only(names, Regex("BOOT-INF/lib/service-runtime-\\d[^/]*\\.jar"), "service-runtime-<digit>...jar")
            val runtime = nestedEntries(jar, runtimeJar)
            listOf("MigrationRunner", "MigrationRunnerConfiguration").forEach {
                assertTrue(
                    "com/dynokore/platform/serviceruntime/migration/$it.class" in runtime,
                    "$it.class missing in $runtimeJar",
                )
            }
            val flywayBoot =
                only(names, Regex("BOOT-INF/lib/spring-boot-flyway-\\d[^/]*\\.jar"), "spring-boot-flyway-<version>.jar")
            assertTrue(
                "org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class" in
                    nestedEntries(jar, flywayBoot),
                "FlywayAutoConfiguration.class missing in $flywayBoot",
            )
            val core = only(names, Regex("BOOT-INF/lib/flyway-core-\\d[^/]*\\.jar"), "flyway-core-<version>.jar")
            val pg =
                only(
                    names,
                    Regex("BOOT-INF/lib/flyway-database-postgresql-\\d[^/]*\\.jar"),
                    "flyway-database-postgresql-<version>.jar",
                )
            println("PACKAGING-PROOF $runtimeJar $flywayBoot $core $pg")
        }
    }
}
