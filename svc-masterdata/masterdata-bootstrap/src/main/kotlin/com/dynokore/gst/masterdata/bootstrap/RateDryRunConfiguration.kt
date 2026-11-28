package com.dynokore.gst.masterdata.bootstrap

import com.dynokore.gst.masterdata.adapters.http.RateDryRuns
import com.dynokore.gst.masterdata.adapters.http.ReviewedImports
import com.dynokore.gst.masterdata.adapters.persistence.JooqRateDryRunStore
import com.dynokore.gst.masterdata.adapters.persistence.JooqRateImportDryRunLinks
import com.dynokore.gst.masterdata.adapters.persistence.RateImportDryRunLinks
import com.dynokore.gst.masterdata.adapters.persistence.ReviewedRateImportStore
import com.dynokore.gst.masterdata.application.gapreport.LongRunner
import com.dynokore.gst.masterdata.application.permission.TenantPermission
import com.dynokore.gst.masterdata.application.rate.ApprovedRateSources
import com.dynokore.gst.masterdata.application.rate.DryRunRateImport
import com.dynokore.gst.masterdata.application.rate.ElectedRateSource
import com.dynokore.gst.masterdata.application.rate.ImportRates
import com.dynokore.gst.masterdata.application.rate.RateDryRunStore
import com.dynokore.gst.masterdata.application.rate.RateImportStore
import com.dynokore.gst.masterdata.application.rate.RateStore
import com.dynokore.gst.masterdata.application.rate.ReferenceRateLoadedPublisher
import com.dynokore.gst.masterdata.application.rate.ReviewedRateDryRun
import com.dynokore.platform.tenancykernel.TenantContext
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.ObjectMapper
import java.time.Clock

/**
 * TPL-18: the rate-file dry run and the reviewed apply (INV-T-28563, INV-REQ-506). No `ImportRates` bean exists: the
 * only apply a caller can reach is built here over [ReviewedRateImportStore], so every apply needs a reviewed dry run.
 */
@Configuration(proxyBeanMethods = false)
class RateDryRunConfiguration {
    @Bean
    fun rateDryRunStore(
        dsl: DSLContext,
        clock: Clock,
        mapper: ObjectMapper,
    ): RateDryRunStore = JooqRateDryRunStore(dsl, clock, mapper)

    @Bean
    fun rateImportDryRunLinks(dsl: DSLContext): RateImportDryRunLinks = JooqRateImportDryRunLinks(dsl)

    @Bean
    @Suppress("LongParameterList") // the ports of one use case
    fun dryRunRateImport(
        tx: TransactionRunner,
        rates: RateStore,
        elected: ElectedRateSource,
        approved: ApprovedRateSources,
        dryRuns: RateDryRunStore,
        tenants: TenantContext,
        runner: LongRunner,
    ) = DryRunRateImport(tx, rates, elected, approved, dryRuns, tenants, runner)

    @Bean
    fun reviewedRateDryRun(
        tx: TransactionRunner,
        dryRuns: RateDryRunStore,
        tenants: TenantContext,
    ) = ReviewedRateDryRun(tx, dryRuns, tenants)

    @Bean
    @Suppress("LongParameterList") // the ports of one use case
    fun reviewedImports(
        tx: TransactionRunner,
        rates: RateStore,
        elected: ElectedRateSource,
        approved: ApprovedRateSources,
        publisher: ReferenceRateLoadedPublisher,
        imports: RateImportStore,
        links: RateImportDryRunLinks,
        clock: Clock,
        runner: LongRunner,
    ) = ReviewedImports { reviewedDryRunId ->
        ImportRates(
            tx,
            rates,
            elected,
            approved,
            publisher,
            ReviewedRateImportStore(imports, links, reviewedDryRunId),
            clock,
            runner,
        )
    }

    @Bean
    @Suppress("LongParameterList") // the ports of one controller
    fun rateDryRuns(
        dryRun: DryRunRateImport,
        store: RateDryRunStore,
        tx: TransactionRunner,
        permission: TenantPermission,
        tenants: TenantContext,
        mapper: ObjectMapper,
    ) = RateDryRuns(dryRun, store, tx, permission, tenants, mapper)
}
