package com.dynokore.platform.serviceruntime.identity

import com.dynokore.platform.serviceruntime.client.PeersProperties
import com.dynokore.platform.serviceruntime.diagnostics.SystemFlowRefusalMetrics
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TenantContext
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.io.ResourceLoader
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimValidator
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.web.client.RestClient
import java.time.Clock

/**
 * Wires STK-26's callee side (INV-AC-2200: "verified by callee") and caller
 * side (the [WorkloadTokenPropagationInterceptor] a service's own
 * `RestClient.Builder` picks up, `InternalRestClientAutoConfiguration`), which sends each called service the token
 * configured for the origin of the request and refuses a request to any other origin (INV-AC-30019).
 * [WorkloadTokenAuthenticationFilter] runs on every request by default: an
 * internal-only edge is reached only from inside the mesh in the first place
 * (SDS §18.14), so the ordinary case needs no override; a service that also
 * serves public, end-user traffic on the same port narrows its own
 * `FilterRegistrationBean` (ARC-11: differences are configuration, replacing
 * this bean, not a code branch here). It is registered on the application port
 * only: health, metrics and diagnostics are served on the separate management
 * port, which carries no token (API-33, owner ruling INV-Q-4103 A), so the
 * filter needs no exemption path.
 */
@AutoConfiguration
@EnableConfigurationProperties(WorkloadIdentityProperties::class, PeersProperties::class)
class IdentityAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(WorkloadTokenSource::class)
    fun workloadTokenSource(properties: WorkloadIdentityProperties): WorkloadTokenSource =
        ProjectedServiceAccountTokenSource(properties.calleeTokens)

    @Bean
    @ConditionalOnMissingBean(WorkloadTokenVerifier::class)
    fun workloadTokenVerifier(properties: WorkloadIdentityProperties): WorkloadTokenVerifier {
        val caBundle = properties.jwksCaBundlePath
        val tokenFile = properties.jwksBearerTokenPath
        val decoder =
            if (caBundle != null && tokenFile != null) {
                NimbusJwtDecoder
                    .withJwkSetUri(properties.jwkSetUri)
                    .restOperations(WorkloadKeySetFetch.restOperations(caBundle, tokenFile))
                    .build()
            } else {
                NimbusJwtDecoder.withJwkSetUri(properties.jwkSetUri).build()
            }
        decoder.setJwtValidator(DelegatingOAuth2TokenValidator(workloadTokenValidators(properties)))
        return JwtWorkloadTokenVerifier(decoder)
    }

    /**
     * The condition is the bean name: a condition on the declared type, `ClientHttpRequestInterceptor`, would leave
     * this bean out wherever another interceptor is registered first (`deadlinePropagationInterceptor`), and the
     * clients of `internalRestClientBuilder` would carry no workload token (INV-AC-30019).
     */
    @Bean
    @ConditionalOnMissingBean(name = ["workloadTokenPropagationInterceptor"])
    fun workloadTokenPropagationInterceptor(tokenSource: WorkloadTokenSource): ClientHttpRequestInterceptor =
        WorkloadTokenPropagationInterceptor(tokenSource)

    @Bean
    fun workloadTokenAuthenticationFilter(
        verifier: WorkloadTokenVerifier,
        properties: WorkloadIdentityProperties,
    ): FilterRegistrationBean<WorkloadTokenAuthenticationFilter> =
        FilterRegistrationBean(WorkloadTokenAuthenticationFilter(verifier, properties.callers)).apply {
            order = ORDER_WORKLOAD_AUTHENTICATION
            urlPatterns = listOf("/*")
        }

    /** The calling service of the current request (INV-AC-8251). */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnMissingBean(ServiceCaller::class)
    fun serviceCaller(): ServiceCaller = RequestAttributeServiceCaller()

    /** Refuses a verified caller the contract's `x-sync-edge` of the operation does not name (INV-AC-8455). */
    @Bean
    fun syncEdgeCallerFilter(
        resources: ResourceLoader,
        refusals: SystemFlowRefusalMetrics,
    ): FilterRegistrationBean<SyncEdgeCallerFilter> =
        FilterRegistrationBean(
            SyncEdgeCallerFilter.from(
                checkNotNull(resources.classLoader) { "no class loader to read the contract resources" },
                refusals,
            ),
        ).apply {
            order = ORDER_SYNC_EDGE_CALLER
            urlPatterns = listOf("/*")
        }

    /** The operations the contract marks `x-flow-context: required` (INV-T-9254). */
    @Bean
    @ConditionalOnMissingBean(FlowContextOperations::class)
    fun flowContextOperations(resources: ResourceLoader): FlowContextOperations =
        FlowContextOperations.from(
            checkNotNull(resources.classLoader) { "no class loader to read the contract resources" },
        )

    /**
     * Verifies a flow context with the machine-access keys the authority replica holds for access-svc tokens (owner
     * answer 2026-11-18, option A); without a replica every context is refused.
     */
    @Bean
    @ConditionalOnMissingBean(FlowContextKeys::class)
    fun flowContextKeys(authority: ObjectProvider<AuthorityReplica>): FlowContextKeys =
        AccessKeysFlowContextKeys(authority.ifAvailable)

    /**
     * The flow entry's issuer: access-svc at `service-runtime.peers.access-svc.base-url`, called through
     * `internalRestClientBuilder` (its interceptors carry the workload token and the deadline). Without the address
     * (a service with no flow entry, see [flowContextPeerCheck]) nothing can issue and every call is refused.
     */
    @Bean
    @ConditionalOnMissingBean(FlowContextIssuer::class)
    fun flowContextIssuer(
        peers: PeersProperties,
        @Qualifier("internalRestClientBuilder") builder: ObjectProvider<RestClient.Builder>,
    ): FlowContextIssuer {
        val baseUrl = peers.accessSvc.baseUrl?.takeIf { it.isNotBlank() }
        return if (baseUrl == null) {
            FlowContextIssuer { throw FlowContextUnavailableException() }
        } else {
            AccessSvcFlowContextIssuer(builder.getObject().baseUrl(baseUrl).build())
        }
    }

    /**
     * Fails the start-up of a service with a flow entry (a listed operation, so [FlowContextFilter] is active) that has
     * no `service-runtime.peers.access-svc.base-url` (fail closed; twelve-factor: fail fast on missing required config).
     * A service with no flow entry starts without it.
     */
    @Bean
    fun flowContextPeerCheck(
        operations: FlowContextOperations,
        peers: PeersProperties,
    ): FlowContextPeerCheck {
        check(operations.isEmpty() || !peers.accessSvc.baseUrl.isNullOrBlank()) {
            "a service with a flow entry needs ${PeersProperties.ACCESS_SVC_BASE_URL} (the address of access-svc)"
        }
        return FlowContextPeerCheck
    }

    /**
     * Verifies the signed flow context of a listed operation, immediately after the calling-service filter (INV-T-9254).
     * Without a [FlowContextKeys] bean every listed operation is refused (deny by default).
     */
    @Bean
    fun flowContextFilter(
        operations: FlowContextOperations,
        keys: ObjectProvider<FlowContextKeys>,
        clock: ObjectProvider<Clock>,
        tenants: ObjectProvider<TenantContext>,
        resolvers: ObjectProvider<EndUserPrincipalResolver>,
        refusals: SystemFlowRefusalMetrics,
    ): FilterRegistrationBean<FlowContextFilter> =
        FilterRegistrationBean(FlowContextFilter(operations, keys, clock, tenants, resolvers, refusals)).apply {
            order = ORDER_FLOW_CONTEXT
            urlPatterns = listOf("/*")
        }

    /** Carries the held flow context on an outbound call to a listed operation (INV-T-9254). */
    @Bean
    @ConditionalOnMissingBean(name = ["flowContextPropagationInterceptor"])
    fun flowContextPropagationInterceptor(operations: FlowContextOperations): ClientHttpRequestInterceptor =
        FlowContextPropagationInterceptor(operations)

    companion object {
        /** After the workload authentication (-90) that captures the caller, before the deadline filter (-80). */
        const val ORDER_SYNC_EDGE_CALLER = -85

        /** Immediately after the calling-service filter (-85), still before the deadline filter (-80). */
        const val ORDER_FLOW_CONTEXT = -84

        // Runs first (Spring's own FilterRegistrationBean ordering, lower first):
        // an unauthenticated caller is refused before the deadline or end-user
        // token filters do any work (`ResilienceAutoConfiguration`).
        private const val ORDER_WORKLOAD_AUTHENTICATION = -90
    }
}

/**
 * INV-AC-2200: issuer/signature/expiry are always checked, and so — unconditionally
 * — is `aud`, against [WorkloadIdentityProperties.audience]. That property is
 * mandatory ([WorkloadIdentityProperties.afterPropertiesSet] refuses to let a
 * service start without it), so a wrong- or missing-audience token is refused
 * rather than accepted by default; [checkNotNull] here is a second line of
 * defence, never the primary one.
 *
 * A top-level function, not a private method of [IdentityAutoConfiguration], so
 * it is directly testable against a hand-built [org.springframework.security.oauth2.jwt.JwtDecoder]
 * without a live JWK-set endpoint (`IdentityAutoConfiguration`'s own bean wiring
 * needs one; a unit test does not).
 */
fun workloadTokenValidators(properties: WorkloadIdentityProperties): List<OAuth2TokenValidator<Jwt>> {
    val audience =
        checkNotNull(properties.audience?.takeIf { it.isNotBlank() }) {
            "service-runtime.workload-identity.audience must be configured (INV-AC-2200)"
        }
    return buildList {
        add(properties.issuer?.let(JwtValidators::createDefaultWithIssuer) ?: JwtValidators.createDefault())
        add(
            JwtClaimValidator<Any>("aud") { claim ->
                when (claim) {
                    is Collection<*> -> claim.contains(audience)
                    else -> claim == audience
                }
            },
        )
    }
}
