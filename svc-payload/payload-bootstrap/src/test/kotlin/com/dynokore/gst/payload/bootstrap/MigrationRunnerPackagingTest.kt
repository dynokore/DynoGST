package com.dynokore.gst.payload.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/** The boot jar holds the launch path of the migration Job (INV-AC-31140). Never skips: a missing input fails. */
class MigrationRunnerPackagingTest {
    private fun nestedEntries(
        zip: ZipFile,
        name: String,
    ): Set<String> {
        val entry = checkNotNull(zip.getEntry(name)) { "entry $name is missing" }
        val out = mutableSetOf<String>()
        zip.getInputStream(entry).use { raw: InputStream ->
            JarInputStream(raw).use { jar ->
                generateSequence { jar.nextEntry }.forEach { out += it.name }
            }
        }
        return out
    }

    private fun single(
        names: Set<String>,
        pattern: Regex,
    ): String {
        val hits = names.filter { pattern.matches(it) }
        assertEquals(1, hits.size, "exactly one entry must match $pattern but found $hits")
        return hits.single()
    }

    @Test
    fun `INV-AC-31140 the boot jar holds the migration launch path and Flyway's Spring Boot module`() {
        val path = checkNotNull(System.getProperty("gst.boot.jar")) { "system property gst.boot.jar is absent" }
        val file = File(path)
        check(file.isFile) { "boot jar $path is absent" }
        ZipFile(file).use { zip ->
            val names =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toSet()
            check("org/springframework/boot/loader/launch/PropertiesLauncher.class" in names) {
                "PropertiesLauncher.class is missing"
            }
            val runner = single(names, Regex("""BOOT-INF/lib/service-runtime-\d[^/]*\.jar"""))
            val runnerClasses = nestedEntries(zip, runner)
            val base = "com/dynokore/platform/serviceruntime/migration/"
            check("${base}MigrationRunner.class" in runnerClasses) { "MigrationRunner.class is missing in $runner" }
            check("${base}MigrationRunnerConfiguration.class" in runnerClasses) {
                "MigrationRunnerConfiguration.class is missing in $runner"
            }
            val flywayBoot = single(names, Regex("""BOOT-INF/lib/spring-boot-flyway-\d[^/]*\.jar"""))
            val autoConfiguration = "org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class"
            check(autoConfiguration in nestedEntries(zip, flywayBoot)) {
                "FlywayAutoConfiguration.class is missing in $flywayBoot"
            }
            val core = single(names, Regex("""BOOT-INF/lib/flyway-core-\d[^/]*\.jar"""))
            val pg = single(names, Regex("""BOOT-INF/lib/flyway-database-postgresql-\d[^/]*\.jar"""))
            println("MATCHED $runner | $flywayBoot | $core | $pg")
        }
    }
}
