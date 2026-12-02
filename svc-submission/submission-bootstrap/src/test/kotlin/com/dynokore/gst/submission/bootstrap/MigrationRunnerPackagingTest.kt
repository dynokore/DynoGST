package com.dynokore.gst.submission.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** The boot jar holds the launch path of the migration Job (INV-AC-31144); matching is by whole entry name. */
class MigrationRunnerPackagingTest {
    private val libJar = "BOOT-INF/lib/"

    @Test
    fun `INV-AC-31144 boot jar holds the migration Job launch path`() {
        val path = checkNotNull(System.getProperty("gst.boot.jar")) { "system property gst.boot.jar is not set" }
        val file = File(path)
        check(file.isFile) { "boot jar $path does not exist" }
        ZipFile(file).use { jar ->
            val names =
                jar
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            assertTrue("org/springframework/boot/loader/launch/PropertiesLauncher.class" in names, "PropertiesLauncher")

            val runner = single(names, Regex("""BOOT-INF/lib/service-runtime-\d[^/]*\.jar"""))
            val runnerClasses = classesOf(jar.getInputStream(jar.getEntry(runner)))
            for (c in listOf("MigrationRunner", "MigrationRunnerConfiguration")) {
                assertTrue(
                    "com/dynokore/platform/serviceruntime/migration/$c.class" in runnerClasses,
                    "$runner lacks $c",
                )
            }

            val flywayBoot = single(names, Regex("""BOOT-INF/lib/spring-boot-flyway-\d[^/]*\.jar"""))
            assertTrue(
                "org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class" in
                    classesOf(jar.getInputStream(jar.getEntry(flywayBoot))),
                "$flywayBoot lacks FlywayAutoConfiguration",
            )
            val core = single(names, Regex("""BOOT-INF/lib/flyway-core-\d[^/]*\.jar"""))
            val pg = single(names, Regex("""BOOT-INF/lib/flyway-database-postgresql-\d[^/]*\.jar"""))
            println("INV-AC-31144 matched: $runner, $flywayBoot, $core, $pg")
        }
    }

    private fun single(
        names: List<String>,
        pattern: Regex,
    ): String {
        val hits = names.filter { it.startsWith(libJar) && pattern.matches(it) }
        assertEquals(1, hits.size, "exactly one entry must match $pattern, found $hits")
        return hits.single()
    }

    private fun classesOf(stream: InputStream): Set<String> =
        ZipInputStream(stream).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name }.toSet()
        }
}
