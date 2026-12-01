package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.http.OperationalReportsController
import com.dynokore.gst.submission.application.compliance.ErrorCodeOwners
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingQuery
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingSource
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.dynokore.platform.tenancykernel.TransactionRunner
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySource
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.io.ClassPathResource
import java.time.Clock

class ComplianceConfigurationTest {
    private val prefix = "inv.compliance-metrics"
    private val keys =
        mapOf(
            "many-versions-from" to "inv.compliance-metrics.many-versions-from",
            "high-at-or-above" to "inv.compliance-metrics.high-at-or-above",
            "trend-periods" to "inv.compliance-metrics.trend-periods",
        )

    private fun shipped(prefix: String = this.prefix): Map<String, Any> {
        val source = YamlPropertySourceLoader().load("application", ClassPathResource("application.yaml")).single()
        val names = (source as org.springframework.core.env.EnumerablePropertySource<*>).propertyNames
        return names.filter { it.startsWith("$prefix.") }.associateWith { source.getProperty(it)!! }
    }

    private fun bind(values: Map<String, Any>): ComplianceMetricsProperties {
        val source: ConfigurationPropertySource = MapConfigurationPropertySource(values)
        return Binder(source).bindOrCreate(prefix, Bindable.of(ComplianceMetricsProperties::class.java))
    }

    @Test
    fun `INV-AC-14179 thresholds come from the shipped yaml and a missing or zero value fails the start`() {
        val shipped = shipped()
        var bindings = 0

        val bound = bind(shipped).also { bindings++ }
        bound.manyVersionsFrom shouldBe 3
        bound.highAtOrAbove.numerator shouldBe 1
        bound.highAtOrAbove.denominator shouldBe 10
        bound.trendPeriods shouldBe 6

        keys.values.forEach { key ->
            val variant = shipped.filterKeys { it != key && !it.startsWith("$key.") }
            (variant.size < shipped.size) shouldBe true
            assertThrows<Exception> {
                bindings++
                bind(variant)
            }
        }
        listOf(
            "$prefix.many-versions-from",
            "$prefix.trend-periods",
            "$prefix.high-at-or-above.denominator",
        ).forEach { key ->
            assertThrows<Exception> {
                bindings++
                bind(shipped + (key to 0))
            }
        }
        bindings shouldBe 7
    }

    @Test
    fun `INV-AC-29778 the context of ComplianceConfiguration holds exactly one OperationalReportsController bean`() {
        val runner =
            object : TransactionRunner {
                override fun <T> inTransaction(block: () -> T): T = block()
            }
        ApplicationContextRunner()
            .withBean(DSLContext::class.java, { DSL.using(SQLDialect.POSTGRES) })
            .withBean(TransactionRunner::class.java, { runner })
            .withBean(AuthorityReplica::class.java, {
                AuthorityReplica(Clock.systemUTC(), OperationRoleMap { emptyMap() })
            })
            .withBean(Clock::class.java, { Clock.systemUTC() })
            .withPropertyValues(
                *(shipped() + shipped("inv.exception-ageing")).map { (key, value) -> "$key=$value" }.toTypedArray(),
            ).withUserConfiguration(ComplianceConfiguration::class.java)
            .run { context ->
                context.startupFailure shouldBe null
                context.getBeansOfType(OperationalReportsController::class.java).size shouldBe 1
            }
    }

    @Test
    fun `INV-AC-29878 the context holds the three ageing beans and the bands are required configuration`() {
        val ageing = shipped("inv.exception-ageing")
        ageing shouldBe
            mapOf(
                "inv.exception-ageing.first-band-last-day" to 7,
                "inv.exception-ageing.second-band-last-day" to 30,
            )
        val runner =
            object : TransactionRunner {
                override fun <T> inTransaction(block: () -> T): T = block()
            }

        fun context() =
            ApplicationContextRunner()
                .withBean(DSLContext::class.java, { DSL.using(SQLDialect.POSTGRES) })
                .withBean(TransactionRunner::class.java, { runner })
                .withBean(Clock::class.java, { Clock.systemUTC() })
                .withBean(AuthorityReplica::class.java, {
                    AuthorityReplica(Clock.systemUTC(), OperationRoleMap { emptyMap() })
                })
                .withUserConfiguration(ComplianceConfiguration::class.java)
        val metrics = shipped().map { (key, value) -> "$key=$value" }
        context().withPropertyValues(*(metrics + ageing.map { (k, v) -> "$k=$v" }).toTypedArray()).run {
            it.startupFailure shouldBe null
            it.getBeansOfType(ExceptionAgeingSource::class.java).size shouldBe 1
            it.getBeansOfType(ErrorCodeOwners::class.java).size shouldBe 1
            it.getBeansOfType(ExceptionAgeingQuery::class.java).size shouldBe 1
        }
        listOf(
            ageing.filterKeys { !it.endsWith("first-band-last-day") },
            ageing.filterKeys { !it.endsWith("second-band-last-day") },
            ageing + ("inv.exception-ageing.first-band-last-day" to 0),
            ageing + ("inv.exception-ageing.second-band-last-day" to 7),
            ageing + ("inv.exception-ageing.second-band-last-day" to 6),
            emptyMap(),
        ).forEach { variant ->
            context().withPropertyValues(*(metrics + variant.map { (k, v) -> "$k=$v" }).toTypedArray()).run {
                (it.startupFailure != null) shouldBe true
            }
        }
    }
}
