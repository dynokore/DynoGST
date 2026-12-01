package com.dynokore.gst.notification.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/**
 * The boot jar holds the launch path of the migration Job: the loader's PropertiesLauncher, the library runner and
 * Flyway's Spring Boot module. The jar is the one `:notification-bootstrap:bootJar` builds, named by `gst.boot.jar`.
 * A missing property or jar fails the case; it never skips.
 */
class MigrationRunnerPackagingTest {
    private val runnerClasses =
        setOf(
            "com/dynokore/platform/serviceruntime/migration/MigrationRunner.class",
            "com/dynokore/platform/serviceruntime/migration/MigrationRunnerConfiguration.class",
        )
    private val flywayAutoConfiguration = "org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class"

    @Test
    fun `INV-AC-31138 the boot jar holds PropertiesLauncher, the library runner and Flyway modules`() {
        val path = System.getProperty("gst.boot.jar")
        check(!path.isNullOrBlank()) { "system property gst.boot.jar is absent" }
        val jar = File(path)
        check(jar.isFile) { "boot jar $path does not exist" }
        ZipFile(jar).use { zip ->
            val names =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            assertEquals(
                1,
                names.count { it == "org/springframework/boot/loader/launch/PropertiesLauncher.class" },
                "PropertiesLauncher entry",
            )
            val libs = names.filter { it.startsWith("BOOT-INF/lib/") }
            val runner = single(libs, "service-runtime")
            val flyway = single(libs, "spring-boot-flyway")
            val core = single(libs, "flyway-core")
            val pg = single(libs, "flyway-database-postgresql")
            assertEquals(
                runnerClasses,
                runnerClasses
                    .filter {
                        it in nestedEntries(zip, runner)
                    }.toSet(),
                "runner classes in $runner",
            )
            assertEquals(
                true,
                flywayAutoConfiguration in nestedEntries(zip, flyway),
                "FlywayAutoConfiguration in $flyway",
            )
            println("MIGRATION-PACKAGING entries: $runner $flyway $core $pg")
        }
    }

    /** The one nested jar `BOOT-INF/lib/<artifact>-<digit>...jar`, matched by whole entry name. */
    private fun single(
        libs: List<String>,
        artifact: String,
    ): String {
        val found = libs.filter { Regex("BOOT-INF/lib/" + Regex.escape(artifact) + """-[0-9][^/]*\.jar""").matches(it) }
        assertEquals(1, found.size, "$artifact jar entries: $found")
        return found.single()
    }

    private fun nestedEntries(
        zip: ZipFile,
        entry: String,
    ): Set<String> {
        val stream: InputStream = zip.getInputStream(zip.getEntry(entry))
        return stream.use { raw ->
            JarInputStream(raw).use { jin ->
                generateSequence { jin.nextJarEntry }.map { it.name }.toSet()
            }
        }
    }
}
