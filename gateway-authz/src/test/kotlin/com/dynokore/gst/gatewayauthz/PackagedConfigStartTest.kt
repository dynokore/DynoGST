package com.dynokore.gst.gatewayauthz

import com.dynokore.gst.gatewayauthz.refresh.KeyMaterialSource
import com.dynokore.gst.gatewayauthz.refresh.StubAccessSvc
import com.dynokore.platform.serviceruntime.ServiceRuntimeConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.config.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/**
 * INV-T-31807: the context is built as GatewayAuthzApplication composes it, with the packaged application.yaml loaded
 * and no property set, so the image starts on its packaged configuration alone (twelve-factor III).
 */
class PackagedConfigStartTest {
    private val runner =
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ServiceRuntimeConfiguration::class.java))
            .withUserConfiguration(GatewayAuthzConfiguration::class.java)
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withBean(KeyMaterialSource::class.java, { StubAccessSvc() })

    private fun failureMessage(failure: Throwable?) =
        generateSequence(failure) { it.cause }.joinToString { it.message.orEmpty() }

    @Test
    fun `INV-AC-31806 the packaged configuration alone starts with the chart mount path as directory`() {
        runner.run { context ->
            context.startupFailure shouldBe null
            context.getBean(GatewayAuthzProperties::class.java).workloadTokens.directory shouldBe
                "/var/run/secrets/backend-tokens"
        }
    }

    @Test
    fun `INV-AC-31806 an explicit directory overrides the packaged default`() {
        runner.withPropertyValues("gateway-authz.workload-tokens.directory=/x/tokens").run { context ->
            context.startupFailure shouldBe null
            context.getBean(GatewayAuthzProperties::class.java).workloadTokens.directory shouldBe "/x/tokens"
        }
    }

    @Test
    fun `INV-AC-31806 an explicit blank directory fails start-up naming the property`() {
        listOf("", "   ").forEach { blank ->
            runner.withPropertyValues("gateway-authz.workload-tokens.directory=$blank").run { context ->
                (context.startupFailure != null) shouldBe true
                failureMessage(context.startupFailure) shouldContain "gateway-authz.workload-tokens.directory"
            }
        }
    }
}
