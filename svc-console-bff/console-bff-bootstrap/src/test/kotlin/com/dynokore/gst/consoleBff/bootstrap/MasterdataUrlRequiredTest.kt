package com.dynokore.gst.consoleBff.bootstrap

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.nio.file.Path

/** INV-AC-21324: the masterdata URL of resolveGroup is required, not blank and not an unresolved placeholder. */
class MasterdataUrlRequiredTest {
    private val property = "console.masterdata-svc-url"

    @Test
    fun `INV-AC-21324 the context starts with all three owner URLs set`(
        @TempDir dir: Path,
    ) {
        ConsoleContext
            .offline(
                dir,
                "console.payload-svc-url=http://localhost:8083",
                "console.submission-svc-url=http://localhost:8084",
            ).run { (it.startupFailure == null) shouldBe true }
    }

    @Test
    fun `INV-AC-21324 the context fails when the URL is blank or an unresolved placeholder`(
        @TempDir dir: Path,
    ) {
        for (value in listOf("", "   ", "\${CONSOLE_UNSET_IN_TEST}", "http://\${HOST}")) {
            ConsoleContext.offline(dir, "$property=$value").run { (it.startupFailure != null) shouldBe true }
        }
    }

    @Test
    fun `INV-AC-21324 the context fails when the URL is absent from the configuration`(
        @TempDir dir: Path,
    ) {
        // application.yaml holds only the unresolved placeholder: with no environment value the start fails.
        val others = ConsoleContext.overrides(dir).filterNot { it.startsWith("$property=") }
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(ConsoleBffApplication::class.java)
            .withPropertyValues(*others.toTypedArray())
            .run { (it.startupFailure != null) shouldBe true }
    }

    @Test
    fun `INV-AC-21324 application yaml on the classpath gives the property no default`() {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/application.yaml")) { "application.yaml is missing" }
                .use { String(it.readBytes()) }
        val lines = text.lines().map { it.substringBefore(" #").trim() }
        lines.count { it == "masterdata-svc-url: \${CONSOLE_MASTERDATA_SVC_URL}" } shouldBe 1
    }
}
