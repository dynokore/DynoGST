package com.dynokore.gst.evidence.bootstrap

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/**
 * The boot jar carries the launch path of the migration Job: PropertiesLauncher, the library runner and Flyway's
 * Spring Boot module. The jar comes from the system property gst.boot.jar; an absent property or jar fails the case.
 */
class MigrationRunnerPackagingTest {
    @Test
    fun `INV-AC-31134 boot jar holds the migration runner launch path`() {
        val path = System.getProperty("gst.boot.jar")
        assertThat(path).describedAs("system property gst.boot.jar").isNotBlank()
        val jar = File(path)
        assertThat(jar).describedAs("boot jar $path").isFile()

        ZipFile(jar).use { zip ->
            val names =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            assertThat(names).contains("org/springframework/boot/loader/launch/PropertiesLauncher.class")

            fun one(regex: Regex): String {
                val hits = names.filter { regex.matches(it) }
                assertThat(hits).describedAs("entries matching $regex").hasSize(1)
                return hits.single()
            }

            fun classesOf(entry: String): Set<String> = zip.getInputStream(zip.getEntry(entry)).use { nestedNames(it) }

            val runner = one(Regex("""BOOT-INF/lib/service-runtime-\d[^/]*\.jar"""))
            assertThat(classesOf(runner)).contains(
                "com/dynokore/platform/serviceruntime/migration/MigrationRunner.class",
                "com/dynokore/platform/serviceruntime/migration/MigrationRunnerConfiguration.class",
            )
            val bootFlyway = one(Regex("""BOOT-INF/lib/spring-boot-flyway-\d[^/]*\.jar"""))
            assertThat(classesOf(bootFlyway))
                .contains("org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class")
            val core = one(Regex("""BOOT-INF/lib/flyway-core-\d[^/]*\.jar"""))
            val pg = one(Regex("""BOOT-INF/lib/flyway-database-postgresql-\d[^/]*\.jar"""))
            println("INV-AC-31134 matched entries: $runner, $bootFlyway, $core, $pg")
        }
    }

    private fun nestedNames(input: InputStream): Set<String> {
        val out = mutableSetOf<String>()
        JarInputStream(input).use { jin ->
            generateSequence { jin.nextEntry }.forEach { out += it.name }
        }
        return out
    }
}
