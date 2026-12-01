package com.dynokore.platform.serviceruntime.binding

import com.dynokore.platform.serviceruntime.identity.EndUserIdentityProperties
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.identity.jwtEndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.nimbusds.jose.KeySourceException
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.type.AnnotatedTypeMetadata
import java.net.URI
import java.net.URISyntaxException
import java.time.Clock

/**
 * The library's [IdentityProvider] (INV-REQ-882): one binding from the two installation settings
 * [ISSUER_PROPERTY] and [JWK_SET_PROPERTY], with no default. Both addresses must be https (OpenID Connect
 * Discovery 1.0; RFC 8414 section 2), as must the `jwks_uri` of a discovery document ([discoveredKeySet]); there is
 * no loopback exception and no setting that allows another scheme. A refused value stops the start with a message
 * that names the setting and does not echo the value. A discovery document is used only when its `issuer` equals the
 * issuer setting exactly (OpenID Connect Discovery 1.0 section 4.3; RFC 8414 section 3.3).
 */
internal class ConfiguredIdentityProvider(
    issuerUri: String?,
    jwkSetUri: String?,
) : IdentityProvider {
    private val issuer: OidcIssuer

    init {
        val issuerSetting =
            checkNotNull(issuerUri) { "$JWK_SET_PROPERTY is set without $ISSUER_PROPERTY" }
        val address = httpsAddress(issuerSetting)
        check(address != null && address.rawQuery == null && address.rawFragment == null) {
            "$ISSUER_PROPERTY must be an absolute https URI with a host and no query and no fragment"
        }
        check(jwkSetUri == null || httpsAddress(jwkSetUri) != null) {
            "$JWK_SET_PROPERTY must be an absolute https URI with a host"
        }
        issuer = OidcIssuer(issuerSetting, jwkSetUri)
    }

    override fun issuer(): OidcIssuer = issuer

    /**
     * The key set address the discovery [document] of this issuer names. The document is refused unless its `issuer`
     * is a string equal to the issuer setting, with no trimming and no case or trailing-slash folding. Only then is
     * its `jwks_uri` read, and that is refused before any request unless https.
     */
    fun discoveredKeySet(document: Map<String, Any?>): URI {
        if (document["issuer"] != issuer.issuerUri) {
            throw KeySourceException("the issuer of the discovery document does not equal $ISSUER_PROPERTY")
        }
        return (document["jwks_uri"] as? String)?.let(::httpsAddress)
            ?: throw KeySourceException("the jwks_uri of the discovery document is not an absolute https URI")
    }

    private fun httpsAddress(value: String): URI? =
        try {
            URI(value).takeIf { HTTPS.equals(it.scheme, ignoreCase = true) && !it.host.isNullOrEmpty() }
        } catch (malformed: URISyntaxException) {
            null
        }

    companion object {
        const val ISSUER_PROPERTY = "gst.bindings.identity-provider-issuer-uri"
        const val JWK_SET_PROPERTY = "gst.bindings.identity-provider-jwk-set-uri"
        private const val HTTPS = "https"
    }
}

/**
 * Wires [ConfiguredIdentityProvider] when either of its settings is present and the service has no [IdentityProvider]
 * bean of its own, and the default [EndUserPrincipalResolver] when the service has no resolver of its own.
 *
 * It is an auto-configuration of its own, not part of what ServiceRuntimeConfiguration imports: Spring registers
 * auto-configurations after all user configuration, so both back-offs see every bean of the application, also a bean
 * method of the class that imports ServiceRuntimeConfiguration. The `endUserPrincipalResolver` of
 * EndUserIdentityAutoConfiguration is evaluated earlier and sees only the [IdentityProvider] beans registered before
 * it; with a setting present, the resolver here serves the service's own provider that is registered later. It is
 * ordered before L1CompositionAutoConfiguration, whose job command servlet is conditional on a resolver.
 */
@AutoConfiguration(
    afterName = ["com.dynokore.platform.serviceruntime.ServiceRuntimeConfiguration"],
    beforeName = ["com.dynokore.platform.serviceruntime.composition.L1CompositionAutoConfiguration"],
)
@Conditional(ConfiguredIdentityProviderAutoConfiguration.IdentityProviderSettingPresent::class)
class ConfiguredIdentityProviderAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(IdentityProvider::class)
    fun configuredIdentityProvider(properties: GstProperties): IdentityProvider =
        ConfiguredIdentityProvider(
            properties.bindings.identityProviderIssuerUri,
            properties.bindings.identityProviderJwkSetUri,
        )

    @Bean
    @ConditionalOnMissingBean(EndUserPrincipalResolver::class)
    fun configuredEndUserPrincipalResolver(
        identityProvider: IdentityProvider,
        properties: EndUserIdentityProperties,
        authority: AuthorityReplica,
        clock: Clock,
    ): EndUserPrincipalResolver = jwtEndUserPrincipalResolver(identityProvider, properties, authority, clock)

    /**
     * True when either setting is present with any value, so a wrong value is refused at start-up and not read as
     * unset. Read with the [Binder], as the properties are, so the environment variable names bind too.
     */
    internal class IdentityProviderSettingPresent : SpringBootCondition() {
        override fun getMatchOutcome(
            context: ConditionContext,
            metadata: AnnotatedTypeMetadata,
        ): ConditionOutcome {
            val binder = Binder.get(context.environment)
            val present =
                listOf(ConfiguredIdentityProvider.ISSUER_PROPERTY, ConfiguredIdentityProvider.JWK_SET_PROPERTY)
                    .filter { binder.bind(it, String::class.java).isBound }
            return if (present.isEmpty()) {
                ConditionOutcome.noMatch("no identity-provider setting is present")
            } else {
                ConditionOutcome.match("$present present")
            }
        }
    }
}
