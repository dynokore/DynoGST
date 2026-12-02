package com.dynokore.gst.access.bootstrap

import com.dynokore.gst.access.adapters.persistence.JooqOperatorKeyPublication
import com.dynokore.gst.access.adapters.token.SigningKeySlots
import com.dynokore.gst.access.application.link.LinkSessionIssuer
import com.dynokore.gst.access.application.token.TokenSettings
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * `access.key-publication.*`: how often the current and the next signing key of every use are published
 * (INV-REQ-1101 behaviour 24 (b)). A value that is zero or negative stops the start (fail fast, twelve-factor).
 */
@ConfigurationProperties(prefix = "access.key-publication")
data class KeyPublicationProperties(
    val interval: Duration = Duration.ofSeconds(DEFAULT_INTERVAL_SECONDS),
) {
    init {
        require(interval.isPositive) { "access.key-publication.interval must be a positive ISO-8601 duration" }
    }

    private companion object {
        const val DEFAULT_INTERVAL_SECONDS = 60L
    }
}

/**
 * Publishes the six signing-key slots once after start (on its own thread, so readiness is not delayed) and then at
 * every [KeyPublicationProperties.interval], and records the first-current and retirement facts of behaviour 24 (c).
 * A failed run is logged and the schedule goes on. A slot that cannot be read is logged by the slot reader, without
 * key material, and leaves the other uses published.
 */
class SigningKeyPublicationLifecycle(
    private val publication: JooqOperatorKeyPublication,
    private val settings: TokenSettings,
    private val clock: Clock,
    private val properties: KeyPublicationProperties,
) : SmartLifecycle {
    private var executor: ScheduledExecutorService? = null

    override fun start() {
        val pool =
            Executors.newSingleThreadScheduledExecutor { Thread(it, "key-publication").apply { isDaemon = true } }
        val millis = properties.interval.toMillis()
        pool.scheduleWithFixedDelay({ runOnce() }, 0, millis, TimeUnit.MILLISECONDS)
        executor = pool
    }

    /** One periodic run; never throws, so the schedule goes on. */
    fun runOnce() {
        runCatching { publication.publishPeriodic(clock.instant(), windows()) }
            .onFailure { log.error("periodic signing-key publication failed: {}", it.javaClass.simpleName) }
    }

    private fun windows(): Map<String, Duration> {
        val token = settings.keyRotationInterval.plus(settings.lifetime)
        return mapOf(
            SigningKeySlots.MACHINE_ACCESS to token,
            SigningKeySlots.OPERATOR_SESSION to token,
            SigningKeySlots.LINK_SESSION to settings.keyRotationInterval.plus(LinkSessionIssuer.MAX_LIFETIME),
        )
    }

    override fun stop() {
        executor?.let {
            it.shutdownNow()
            it.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
        }
        executor = null
    }

    override fun isRunning(): Boolean = executor != null

    private companion object {
        const val STOP_WAIT_SECONDS = 10L
        val log: Logger = LoggerFactory.getLogger(SigningKeyPublicationLifecycle::class.java)
    }
}

/** TPL-18, continued: the periodic publication of the signing keys (INV-T-30976). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KeyPublicationProperties::class)
class SigningKeyPublicationConfiguration {
    @Bean
    fun signingKeyPublicationLifecycle(
        publication: JooqOperatorKeyPublication,
        settings: TokenSettings,
        clock: Clock,
        properties: KeyPublicationProperties,
    ) = SigningKeyPublicationLifecycle(publication, settings, clock, properties)
}
