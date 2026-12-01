package com.dynokore.gst.submission.bootstrap

import com.dynokore.gst.submission.adapters.catalogue.GstErrorCodeOwners
import com.dynokore.gst.submission.adapters.http.OperationalReportsController
import com.dynokore.gst.submission.adapters.persistence.ExceptionAgeingBands
import com.dynokore.gst.submission.adapters.persistence.JooqExceptionAgeing
import com.dynokore.gst.submission.adapters.persistence.JooqObligationRowSource
import com.dynokore.gst.submission.adapters.persistence.JooqPackActivationHistory
import com.dynokore.gst.submission.application.compliance.ComplianceMetricsConfig
import com.dynokore.gst.submission.application.compliance.ComplianceMetricsQuery
import com.dynokore.gst.submission.application.compliance.ErrorCodeOwners
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingQuery
import com.dynokore.gst.submission.application.compliance.ExceptionAgeingSource
import com.dynokore.gst.submission.application.compliance.ObligationRowSource
import com.dynokore.gst.submission.application.compliance.PackActivationHistoryQuery
import com.dynokore.gst.submission.application.compliance.PackActivationHistorySource
import com.dynokore.gst.submission.domain.metrics.Ratio
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/** `inv.compliance-metrics.*` of application.yaml: no default in code (thresholds are configuration). */
@ConfigurationProperties("inv.compliance-metrics")
data class ComplianceMetricsProperties(
    val manyVersionsFrom: Int,
    val highAtOrAbove: RatioProperty,
    val trendPeriods: Int,
) {
    init {
        // Spring Boot binds an absent Int as 0, so a missing key and a 0 both fail the start.
        require(manyVersionsFrom > 0) { "inv.compliance-metrics.many-versions-from must be greater than 0" }
        require(trendPeriods > 0) { "inv.compliance-metrics.trend-periods must be greater than 0" }
    }

    data class RatioProperty(
        val numerator: Int,
        val denominator: Int,
    ) {
        init {
            require(numerator > 0) { "inv.compliance-metrics.high-at-or-above.numerator must be greater than 0" }
            require(denominator > 0) { "inv.compliance-metrics.high-at-or-above.denominator must be greater than 0" }
        }
    }
}

/** `inv.exception-ageing.*` of application.yaml: the last day of the first and second age band; no default in code. */
@ConfigurationProperties("inv.exception-ageing")
data class ExceptionAgeingProperties(
    val firstBandLastDay: Int,
    val secondBandLastDay: Int,
) {
    init {
        // Spring Boot binds an absent Int as 0, so a missing key and a 0 both fail the start.
        require(firstBandLastDay > 0) { "inv.exception-ageing.first-band-last-day must be greater than 0" }
        require(secondBandLastDay > 0) { "inv.exception-ageing.second-band-last-day must be greater than 0" }
        require(secondBandLastDay > firstBandLastDay) {
            "inv.exception-ageing.second-band-last-day must be greater than the first-band-last-day"
        }
    }
}

/**
 * TPL-18 wiring of the compliance-metrics read (INV-REQ-1069, INV-REQ-1070): row source, use case and its config; and
 * of the pack activation history report (INV-REQ-980): source, use case and delegate, which serves no operation yet.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ComplianceMetricsProperties::class, ExceptionAgeingProperties::class)
class ComplianceConfiguration {
    @Bean
    fun obligationRowSource(
        dsl: DSLContext,
        runner: TransactionRunner,
    ): ObligationRowSource = JooqObligationRowSource(dsl, runner)

    @Bean
    fun complianceMetrics(
        replica: AuthorityReplica,
        rows: ObligationRowSource,
        properties: ComplianceMetricsProperties,
    ): ComplianceMetricsQuery =
        ComplianceMetricsQuery(
            replica,
            rows,
            ComplianceMetricsConfig(
                properties.manyVersionsFrom,
                Ratio(properties.highAtOrAbove.numerator, properties.highAtOrAbove.denominator),
                properties.trendPeriods,
            ),
        )

    @Bean
    fun packActivationHistorySource(
        dsl: DSLContext,
        runner: TransactionRunner,
    ): PackActivationHistorySource = JooqPackActivationHistory(dsl, runner)

    @Bean
    fun packActivationHistory(
        replica: AuthorityReplica,
        source: PackActivationHistorySource,
    ): PackActivationHistoryQuery = PackActivationHistoryQuery(replica, source)

    @Bean
    fun exceptionAgeingSource(
        dsl: DSLContext,
        runner: TransactionRunner,
        clock: Clock,
        properties: ExceptionAgeingProperties,
    ): ExceptionAgeingSource =
        JooqExceptionAgeing(
            dsl,
            runner,
            clock,
            ExceptionAgeingBands(properties.firstBandLastDay, properties.secondBandLastDay),
        )

    @Bean
    fun errorCodeOwners(): ErrorCodeOwners = GstErrorCodeOwners()

    @Bean
    fun exceptionAgeing(
        replica: AuthorityReplica,
        source: ExceptionAgeingSource,
        owners: ErrorCodeOwners,
    ): ExceptionAgeingQuery = ExceptionAgeingQuery(replica, source, owners)

    @Bean
    fun operationalReports(
        history: PackActivationHistoryQuery,
        ageing: ExceptionAgeingQuery,
    ): OperationalReportsController = OperationalReportsController(history, ageing)
}
