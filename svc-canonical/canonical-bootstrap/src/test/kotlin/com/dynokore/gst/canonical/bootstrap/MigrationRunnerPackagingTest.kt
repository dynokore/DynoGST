package com.dynokore.gst.canonical.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/**
 * Packaging proof for the migration Job launch path (INV-T-31131): the boot jar holds the runner and
 * Flyway's Spring Boot module.
 */
class MigrationRunnerPackagingTest {
    private val launcher = "org/springframework/boot/loader/launch/PropertiesLauncher.class"
    private val runnerClasses =
        setOf(
            "com/dynokore/platform/serviceruntime/migration/MigrationRunner.class",
            "com/dynokore/platform/serviceruntime/migration/MigrationRunnerConfiguration.class",
        )
    private val flywayAutoConfiguration = "org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class"

    private fun nestedNames(
        zip: ZipFile,
        entryName: String,
    ): Set<String> {
        val bytes = zip.getInputStream(zip.getEntry(entryName)).use { it.readBytes() }
        val names = mutableSetOf<String>()
        JarInputStream(ByteArrayInputStream(bytes)).use { jin ->
            generateSequence { jin.nextJarEntry }.forEach { names += it.name }
        }
        return names
    }

    @Test
    fun `INV-AC-31130 the boot jar holds the runner, PropertiesLauncher and Flyway's Spring Boot module`() {
        val path = checkNotNull(System.getProperty("gst.boot.jar")) { "gst.boot.jar is not set" }
        ZipFile(path).use { zip ->
            val names =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            assertEquals(1, names.count { it == launcher }, "PropertiesLauncher entry")

            fun one(regex: Regex): String {
                val found = names.filter { regex.matches(it) }
                assertEquals(1, found.size, "entries matching $regex: $found")
                return found.single()
            }
            val runner = one(Regex("BOOT-INF/lib/service-runtime-\\d[^/]*\\.jar"))
            assertEquals(runnerClasses, nestedNames(zip, runner).intersect(runnerClasses), runner)
            val bootFlyway = one(Regex("BOOT-INF/lib/spring-boot-flyway-\\d[^/]*\\.jar"))
            assertNotNull(nestedNames(zip, bootFlyway).firstOrNull { it == flywayAutoConfiguration }, bootFlyway)
            val core = one(Regex("BOOT-INF/lib/flyway-core-\\d[^/]*\\.jar"))
            val pg = one(Regex("BOOT-INF/lib/flyway-database-postgresql-\\d[^/]*\\.jar"))
            println("INV-AC-31130 matched: $runner, $bootFlyway, $core, $pg")
        }
    }
}
