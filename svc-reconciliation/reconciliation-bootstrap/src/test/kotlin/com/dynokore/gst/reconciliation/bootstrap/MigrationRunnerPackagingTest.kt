package com.dynokore.gst.reconciliation.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/** The boot jar holds the launch path of the migration Job (INV-AC-31142); the jar is named by gst.boot.jar. */
class MigrationRunnerPackagingTest {
    private fun jarFile(): File {
        val path = System.getProperty("gst.boot.jar")
        assertNotNull(path, "system property gst.boot.jar is absent")
        val file = File(path!!)
        assertTrue(file.isFile) { "the boot jar named by gst.boot.jar is missing: $path" }
        return file
    }

    private fun nestedEntries(stream: InputStream): Set<String> {
        val names = mutableSetOf<String>()
        JarInputStream(stream).use { jar ->
            generateSequence { jar.nextJarEntry }.forEach { names += it.name }
        }
        return names
    }

    @Test
    fun `INV-AC-31142 boot jar holds the migration runner launch path and Flyway Spring Boot module`() {
        ZipFile(jarFile()).use { zip ->
            val outer =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toSet()
            assertTrue(
                "org/springframework/boot/loader/launch/PropertiesLauncher.class" in outer,
                "PropertiesLauncher.class is missing",
            )

            fun single(regex: Regex): String {
                val hits = outer.filter { regex.matches(it) }
                assertEquals(1, hits.size, "expected exactly one entry matching $regex, found $hits")
                return hits.single()
            }

            fun classesOf(entry: String): Set<String> = nestedEntries(zip.getInputStream(zip.getEntry(entry)))

            val runner = single(Regex("""BOOT-INF/lib/service-runtime-\d[^/]*\.jar"""))
            val runnerClasses = classesOf(runner)
            val base = "com/dynokore/platform/serviceruntime/migration/"
            assertTrue("${base}MigrationRunner.class" in runnerClasses, "MigrationRunner.class missing in $runner")
            assertTrue(
                "${base}MigrationRunnerConfiguration.class" in runnerClasses,
                "MigrationRunnerConfiguration.class missing in $runner",
            )

            val flywayBoot = single(Regex("""BOOT-INF/lib/spring-boot-flyway-\d[^/]*\.jar"""))
            assertTrue(
                "org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class" in classesOf(flywayBoot),
                "FlywayAutoConfiguration.class missing in $flywayBoot",
            )
            val core = single(Regex("""BOOT-INF/lib/flyway-core-\d[^/]*\.jar"""))
            val pg = single(Regex("""BOOT-INF/lib/flyway-database-postgresql-\d[^/]*\.jar"""))
            println("INV-AC-31142 matched: $runner, $flywayBoot, $core, $pg")
        }
    }
}
