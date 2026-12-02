package com.dynokore.gst.aggregation.bootstrap

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/** Proves the boot jar carries the launch path of the migration Job (INV-AC-31128). */
class MigrationRunnerPackagingTest {
    private fun jar(): File {
        val path = System.getProperty("gst.boot.jar")
        check(!path.isNullOrBlank()) { "system property gst.boot.jar is absent" }
        val file = File(path)
        check(file.isFile) { "boot jar is missing: $path" }
        return file
    }

    private fun nestedEntries(
        zip: ZipFile,
        name: String,
    ): Set<String> {
        val out = HashSet<String>()
        val stream: InputStream = zip.getInputStream(zip.getEntry(name))
        JarInputStream(stream).use { jin ->
            while (true) {
                val e = jin.nextEntry ?: break
                out.add(e.name)
            }
        }
        return out
    }

    @Test
    fun `INV-AC-31128 boot jar holds the migration Job launch path`() {
        ZipFile(jar()).use { zip ->
            val names =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            assertThat(names).contains("org/springframework/boot/loader/launch/PropertiesLauncher.class")

            val lib = names.filter { it.startsWith("BOOT-INF/lib/") }

            val runtime = lib.filter { Regex("BOOT-INF/lib/service-runtime-\\d.*\\.jar").matches(it) }
            assertThat(runtime).hasSize(1)
            val runtimeEntries = nestedEntries(zip, runtime.single())
            assertThat(runtimeEntries).contains(
                "com/dynokore/platform/serviceruntime/migration/MigrationRunner.class",
                "com/dynokore/platform/serviceruntime/migration/MigrationRunnerConfiguration.class",
            )

            val bootFlyway = lib.filter { Regex("BOOT-INF/lib/spring-boot-flyway-\\d.*\\.jar").matches(it) }
            assertThat(bootFlyway).hasSize(1)
            assertThat(nestedEntries(zip, bootFlyway.single()))
                .contains("org/springframework/boot/flyway/autoconfigure/FlywayAutoConfiguration.class")

            val core = lib.filter { Regex("BOOT-INF/lib/flyway-core-\\d.*\\.jar").matches(it) }
            assertThat(core).hasSize(1)
            val pg = lib.filter { Regex("BOOT-INF/lib/flyway-database-postgresql-\\d.*\\.jar").matches(it) }
            assertThat(pg).hasSize(1)

            println("MATCHED ${runtime.single()} ${bootFlyway.single()} ${core.single()} ${pg.single()}")
        }
    }
}
