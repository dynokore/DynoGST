package com.dynokore.platform.serviceruntime.identity

import org.springframework.beans.factory.InitializingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * STK-26. [calleeTokens] lists, for each service this one calls, the base URL of it and the file of the projected
 * service-account token made for its audience, the same shape in both deployment forms (ARC-11). The origin of a
 * request chooses the entry, and a request whose origin has no entry is refused and not sent (INV-AC-30019). The
 * default is the empty list: every outbound call is refused. [afterPropertiesSet] fails the start for an entry whose
 * base URL is not an absolute http or https URI with a host, has user information, a query or a fragment, whose token
 * path is blank, or whose origin equals that of another entry. [jwkSetUri] and
 * [issuer] point at the cluster's own service-account OIDC issuer — never the
 * customer's/platform's end-user `IdentityProvider` (STK-27), a different,
 * narrower trust root entirely.
 *
 * [audience] is mandatory (INV-AC-2200): it is checked against the token's own
 * `aud` claim (Kubernetes bound service-account tokens support one), so a
 * workload token minted for a different callee is refused rather than merely
 * signature/issuer/expiry-checked and waved through. Neither the standards
 * (STK-26) nor Keel define a platform-wide default — each service is its own
 * audience — so [afterPropertiesSet] refuses to let a service start without
 * one configured, rather than silently accepting any caller's token.
 *
 * [jwksCaBundlePath] and [jwksBearerTokenPath] are two optional properties, both without a default value, used only
 * for the fetch of the key set at [jwkSetUri] (INV-AC-30104): the PEM file of the certificate authority the key-set
 * server's certificate must chain to (the only trust of that fetch) and the file of the pod's service-account token
 * sent as `Authorization: Bearer`, each read again on every fetch (see [WorkloadKeySetFetch]). They are set together
 * or not at all; [afterPropertiesSet] fails the start, naming the property and never a file's content, when only one
 * is set, one is blank or not a readable file, the bundle holds no certificate, or [jwkSetUri] does not have the
 * scheme https. The cluster token must never go to an external key-set address: set the pair only for the cluster's
 * own issuer.
 *
 * [callers] maps the subject of a verified workload token to the name of the calling service (INV-AC-8251): a
 * Kubernetes subject is `system:serviceaccount:<namespace>:<name>` and the name of the account is not the name of the
 * service, so the map is explicit configuration. The default is the empty list: no caller is mapped.
 */
@ConfigurationProperties(prefix = "service-runtime.workload-identity")
data class WorkloadIdentityProperties(
    val calleeTokens: List<CalleeToken> = emptyList(),
    val jwkSetUri: String = "https://kubernetes.default.svc/openid/v1/jwks",
    val issuer: String? = null,
    val audience: String? = null,
    val callers: List<WorkloadCaller> = emptyList(),
    val jwksCaBundlePath: String? = null,
    val jwksBearerTokenPath: String? = null,
) : InitializingBean {
    override fun afterPropertiesSet() {
        checkKeySetFetch()
        check(!audience.isNullOrBlank()) {
            "service-runtime.workload-identity.audience must be configured (INV-AC-2200): " +
                "each service names its own workload-token audience so a token minted for a " +
                "different callee is refused rather than accepted by default."
        }
        callers.forEach {
            check(SERVICE_NAME.matches(it.service)) {
                "service-runtime.workload-identity.callers: a service name must match ${SERVICE_NAME.pattern}"
            }
            check(it.subject.isNotBlank() && it.subject != UNKNOWN_SUBJECT) {
                "service-runtime.workload-identity.callers: the subject of '${it.service}' is blank or unknown"
            }
        }
        check(callers.map { it.service }.toSet().size == callers.size) {
            "service-runtime.workload-identity.callers: two entries have the same service"
        }
        check(callers.map { it.subject }.toSet().size == callers.size) {
            "service-runtime.workload-identity.callers: two entries have the same subject"
        }
        checkCalleeTokens()
    }

    private fun checkKeySetFetch() {
        if (jwksCaBundlePath == null && jwksBearerTokenPath == null) return
        check(jwksCaBundlePath != null && jwksBearerTokenPath != null) {
            "service-runtime.workload-identity.jwks-ca-bundle-path and jwks-bearer-token-path are set together or " +
                "not at all: ${if (jwksCaBundlePath == null) "jwks-ca-bundle-path" else "jwks-bearer-token-path"} is missing"
        }
        val files = listOf("jwks-ca-bundle-path" to jwksCaBundlePath, "jwks-bearer-token-path" to jwksBearerTokenPath)
        files.forEach { (name, value) ->
            check(value.isNotBlank()) { "service-runtime.workload-identity.$name is blank" }
            val readable =
                try {
                    Files.isRegularFile(Path.of(value)) && Files.isReadable(Path.of(value))
                } catch (_: InvalidPathException) {
                    false
                }
            check(readable) { "service-runtime.workload-identity.$name does not name a readable file" }
        }
        check(WorkloadKeySetFetch.certificates(Path.of(jwksCaBundlePath)).isNotEmpty()) {
            "service-runtime.workload-identity.jwks-ca-bundle-path: the file holds no certificate"
        }
        val scheme =
            try {
                URI(jwkSetUri).scheme
            } catch (_: URISyntaxException) {
                null
            }
        check(scheme.equals("https", ignoreCase = true)) {
            "service-runtime.workload-identity.jwk-set-uri must have the scheme https when the key set is fetched " +
                "with jwks-ca-bundle-path and jwks-bearer-token-path"
        }
    }

    /** The messages name an entry by its index: a refused base URL may hold user information. */
    private fun checkCalleeTokens() {
        val origins =
            calleeTokens.mapIndexed { index, entry ->
                val origin =
                    checkNotNull(Origin.ofBaseUrl(entry.baseUrl)) {
                        "service-runtime.workload-identity.callee-tokens[$index]: base-url must be an absolute http " +
                            "or https URI with a host and without user information, query or fragment"
                    }
                check(entry.tokenPath.isNotBlank()) {
                    "service-runtime.workload-identity.callee-tokens[$index]: token-path is blank"
                }
                origin
            }
        check(origins.toSet().size == origins.size) {
            "service-runtime.workload-identity.callee-tokens: two entries have the same origin"
        }
    }

    companion object {
        /** A service name as the contract writes it. */
        val SERVICE_NAME = Regex("^[a-z][a-z-]{0,62}$")

        /** What [JwtWorkloadTokenVerifier] gives a token with no subject. */
        const val UNKNOWN_SUBJECT = "unknown"
    }
}

/** One mapping of [WorkloadIdentityProperties.callers]: the verified [subject] of a workload token is service [service]. */
data class WorkloadCaller(
    val service: String,
    val subject: String,
)

/**
 * One entry of [WorkloadIdentityProperties.calleeTokens]: a request to the origin of [baseUrl] carries the content of
 * the file [tokenPath]. A path in [baseUrl] takes no part in the choice.
 */
data class CalleeToken(
    val baseUrl: String,
    val tokenPath: String,
)

/**
 * The origin of an http or https URI (RFC 6454): scheme and host in lower case, and the port, an absent one being the
 * default port of the scheme.
 */
internal data class Origin(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    override fun toString(): String = "$scheme://$host:$port"

    companion object {
        private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443)

        /** Null where [uri] is not an absolute http or https URI with a host. */
        fun of(uri: URI): Origin? {
            val scheme = uri.scheme?.lowercase()
            val defaultPort = DEFAULT_PORTS[scheme]
            val host = uri.host?.lowercase()
            if (scheme == null || defaultPort == null || host == null) return null
            return Origin(scheme, host, if (uri.port == -1) defaultPort else uri.port)
        }

        /** The origin of a configured base URL; null where [WorkloadIdentityProperties] does not accept the text. */
        fun ofBaseUrl(baseUrl: String): Origin? {
            val uri =
                try {
                    URI(baseUrl)
                } catch (_: URISyntaxException) {
                    null
                }
            val bare = uri != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
            return if (bare) of(checkNotNull(uri)) else null
        }
    }
}
