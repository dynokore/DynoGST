package com.dynokore.gst.transport.bootstrap

import com.dynokore.gst.transport.adapters.TransportDb
import com.dynokore.gst.transport.adapters.ap.IrasEnvironment
import com.dynokore.platform.serviceruntime.jobs.JobRuntime
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.nio.file.Path
import java.time.Duration

/** INV-AC-31351: each polling adapter is polled at its own interval (INV-REQ-539, INV-REQ-1101 behaviour 29 (f)). */
class ApPerAdapterPollIntervalTest {
    private fun adapter(
        id: String,
        own: String?,
        mode: NotificationMode = NotificationMode.POLLING,
    ) = ApProperties.Adapter(id, "primary", mode, own?.let(Duration::parse))

    private fun props(
        global: String?,
        vararg adapters: ApProperties.Adapter,
    ) = ApProperties(
        environment = IrasEnvironment.SANDBOX,
        adapters = adapters.toList(),
        pollInterval = global?.let(Duration::parse),
    )

    private fun failure(block: () -> Unit) = shouldThrow<IllegalArgumentException> { block() }.message.orEmpty()

    @Test
    fun `INV-AC-31351 two own intervals and no installation-wide interval start`() {
        val p = props(null, adapter("ap-a", "PT1M"), adapter("ap-b", "PT5M"))
        p.effectiveInterval(p.adapters[0]) shouldBe Duration.ofMinutes(1)
        p.effectiveInterval(p.adapters[1]) shouldBe Duration.ofMinutes(5)
    }

    @Test
    fun `INV-AC-31351 an adapter without its own interval uses the installation-wide one`() {
        val p = props("PT1H", adapter("ap-a", "PT1M"), adapter("ap-b", null))
        p.effectiveInterval(p.adapters[0]) shouldBe Duration.ofMinutes(1)
        p.effectiveInterval(p.adapters[1]) shouldBe Duration.ofHours(1)
    }

    @Test
    fun `INV-AC-31351 a polling adapter with neither interval stops the start naming the property`() {
        failure { props(null, adapter("ap-a", "PT1M"), adapter("ap-b", null)) } shouldContain
            "transport.ap.poll-interval"
        failure { props(null, adapter("ap-b", null)) } shouldContain "transport.ap.adapters[0].poll-interval"
    }

    @Test
    fun `INV-AC-31351 an own interval of PT30S or PT7M stops the start naming the own property and value`() {
        listOf("PT30S", "PT7M").forEach {
            val m = failure { props("PT1H", adapter("ap-a", "PT1M"), adapter("ap-b", it)) }
            m shouldContain "transport.ap.adapters[1].poll-interval"
            m shouldContain it
        }
    }

    @Test
    fun `INV-AC-31351 the checks run on the effective interval and a refused installation-wide one is named`() {
        val m = failure { props("PT7M", adapter("ap-a", "PT1M"), adapter("ap-b", null)) }
        m shouldContain "transport.ap.poll-interval"
        m shouldContain "PT7M"
        // the installation-wide value is not checked when every polling adapter has its own
        props("PT7M", adapter("ap-a", "PT1M"))
    }

    @Test
    fun `INV-AC-31351 an own interval on a CALLBACK adapter stops the start naming the property`() {
        failure { props(null, adapter("ap-a", "PT1M", NotificationMode.CALLBACK)) } shouldContain
            "transport.ap.adapters[0].poll-interval"
        failure { props("PT1H", adapter("ap-a", null), adapter("cb", "PT1M", NotificationMode.CALLBACK)) } shouldContain
            "transport.ap.adapters[1].poll-interval"
    }

    @Test
    fun `INV-AC-31351 the system environment variable TRANSPORT_AP_ADAPTERS_0_POLLINTERVAL binds the member`() {
        val env =
            mapOf<String, Any>(
                "TRANSPORT_AP_ENVIRONMENT" to "SANDBOX",
                "TRANSPORT_AP_ADAPTERS_0_ID" to "ap-a",
                "TRANSPORT_AP_ADAPTERS_0_PATH" to "primary",
                "TRANSPORT_AP_ADAPTERS_0_NOTIFICATIONS" to "POLLING",
                "TRANSPORT_AP_ADAPTERS_0_POLLINTERVAL" to "PT1M",
                "TRANSPORT_AP_ADAPTERS_1_ID" to "ap-b",
                "TRANSPORT_AP_ADAPTERS_1_PATH" to "secondary",
                "TRANSPORT_AP_ADAPTERS_1_NOTIFICATIONS" to "POLLING",
                "TRANSPORT_AP_ADAPTERS_1_POLLINTERVAL" to "PT5M",
            )
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(
            SystemEnvironmentPropertySource("test-" + StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env),
        )
        val bound =
            Binder(ConfigurationPropertySources.get(environment)).bind("transport.ap", ApProperties::class.java).get()
        bound.adapters.map { it.pollInterval } shouldBe listOf(Duration.ofMinutes(1), Duration.ofMinutes(5))
    }

    @Test
    fun `INV-AC-31351 each job has the schedule, tolerance and firing period of its own adapter`(
        @TempDir dir: Path,
    ) {
        TransportDb.superuser().use { c ->
            c.createStatement().use {
                it.execute(
                    "insert into transport.job_retention (id, job_window) values (true, interval '2592000 seconds') " +
                        "on conflict do nothing",
                )
            }
        }
        TransportContext
            .online(
                dir,
                "transport.ap.sandbox-endpoint=${ApSimulator.baseUrl}",
                "transport.ap.adapters[0].id=ap-a",
                "transport.ap.adapters[0].path=primary",
                "transport.ap.adapters[0].notifications=POLLING",
                "transport.ap.adapters[0].poll-interval=PT1M",
                "transport.ap.adapters[1].id=ap-b",
                "transport.ap.adapters[1].path=secondary",
                "transport.ap.adapters[1].notifications=POLLING",
                "transport.ap.adapters[1].poll-interval=PT5M",
            ).run { c ->
                check(c.startupFailure == null) { "context failed to start: ${c.startupFailure}" }
                val defs = c.getBean(JobRuntime::class.java).registered().associateBy { it.name }
                defs.getValue("ap-poll-ap-a").schedule.cron shouldBe "0 */1 * * * *"
                defs.getValue("ap-poll-ap-a").tolerance shouldBe Duration.ofMinutes(2)
                defs.getValue("ap-poll-ap-b").schedule.cron shouldBe "0 */5 * * * *"
                defs.getValue("ap-poll-ap-b").tolerance shouldBe Duration.ofMinutes(10)
                c.getBean(ApPollJobs::class.java).firingPeriods shouldBe
                    mapOf("ap-poll-ap-a" to Duration.ofMinutes(1), "ap-poll-ap-b" to Duration.ofMinutes(5))
            }
    }
}
