package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.clients.MasterdataPromotionClient
import com.dynokore.gst.consoleBff.adapters.clients.RulesPromotionClient
import com.dynokore.gst.consoleBff.application.promotion.PromotionDiff
import com.dynokore.platform.serviceruntime.resilience.ResilienceRegistry
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.web.client.RestClient
import java.time.Clock

/**
 * previewConfigurationPromotion (INV-REQ-1128 behavior 4): the use case over the two owning-service clients and its
 * controller. console-bff stores no bundle: each client reads the export of its domain and then the owning service's
 * diff of it. The clients are not component-scanned, so they are imported here; their base URLs
 * `console.rules-svc-url` and `console.masterdata-svc-url` are required properties with no default (12-factor).
 */
@Configuration(proxyBeanMethods = false)
class PromotionConfiguration {
    @Bean
    fun rulesPromotionClient(
        @Qualifier("internalRestClientBuilder") builder: RestClient.Builder,
        registry: ResilienceRegistry,
        clock: Clock,
        environment: Environment,
    ) = RulesPromotionClient(builder, registry, clock, environment)

    @Bean
    fun masterdataPromotionClient(
        @Qualifier("internalRestClientBuilder") builder: RestClient.Builder,
        registry: ResilienceRegistry,
        clock: Clock,
        environment: Environment,
    ) = MasterdataPromotionClient(builder, registry, clock, environment)

    @Bean
    fun promotionDiff(
        rules: RulesPromotionClient,
        masterdata: MasterdataPromotionClient,
    ) = PromotionDiff(rules, masterdata)

    @Bean
    fun configurationController(
        promotionDiff: PromotionDiff,
        overridesProblemMapper: OverridesProblemMapper,
    ) = ConfigurationController(promotionDiff, overridesProblemMapper)
}
