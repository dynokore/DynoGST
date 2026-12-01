package com.dynokore.platform.serviceruntime.identity

import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestTemplate
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * The fetch of the workload key set with the cluster certificate authority and the pod bearer token (INV-AC-30104;
 * Kubernetes service account issuer discovery; RFC 8725; NIST SP 800-53 IA-5 and SC-23). Used only by
 * `workloadTokenVerifier`, only when both `jwks-ca-bundle-path` and `jwks-bearer-token-path` are set. The client is
 * not a bean and no other code gets it, so the pod token goes to no other server.
 *
 * Each request: reads the bundle file and the token file again (a replaced bundle and a rewritten token take effect
 * on the next fetch, nothing is cached); trusts the certificates of the bundle alone (never the Java default trust
 * store) and verifies the host name (the endpoint identification of the JDK, left at its default); follows no
 * redirect; sends `Authorization: Bearer <token without surrounding whitespace>`. A missing, unreadable or empty
 * file fails the request before any connection is made. No message holds the content of a file.
 *
 * Timeouts are those of the decoder built on main (30 s to connect, 30 s to read), and the decoder keeps its own key
 * set cache, so neither is weaker than with the plain address.
 */
internal object WorkloadKeySetFetch {
    private const val TIMEOUT_MILLIS = 30_000
    private const val CA_PROPERTY = "service-runtime.workload-identity.jwks-ca-bundle-path"
    private const val TOKEN_PROPERTY = "service-runtime.workload-identity.jwks-bearer-token-path"

    /** The HTTP operations the key-set decoder uses for its fetches. */
    fun restOperations(
        caBundlePath: String,
        bearerTokenPath: String,
    ): RestTemplate = RestTemplate(Factory(Path.of(caBundlePath), Path.of(bearerTokenPath)))

    /** The certificates of a PEM bundle; empty where the file is missing, unreadable or holds none. */
    fun certificates(path: Path): List<X509Certificate> {
        val bytes =
            try {
                Files.readAllBytes(path)
            } catch (_: IOException) {
                return emptyList()
            }
        return try {
            CertificateFactory
                .getInstance("X.509")
                .generateCertificates(bytes.inputStream())
                .filterIsInstance<X509Certificate>()
        } catch (_: java.security.GeneralSecurityException) {
            emptyList()
        }
    }

    private fun bearerToken(path: Path): String {
        val text =
            try {
                String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim()
            } catch (_: IOException) {
                ""
            }
        if (text.isEmpty()) throw IOException("$TOKEN_PROPERTY: the file is missing, unreadable or empty")
        return text
    }

    private fun sslContext(path: Path): SSLContext {
        val certificates = certificates(path)
        if (certificates.isEmpty()) {
            throw IOException(
                "$CA_PROPERTY: the file is missing, unreadable or holds no certificate",
            )
        }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certificates.forEachIndexed { index, certificate -> store.setCertificateEntry("ca-$index", certificate) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    private class Factory(
        private val caBundle: Path,
        private val tokenFile: Path,
    ) : SimpleClientHttpRequestFactory() {
        init {
            setConnectTimeout(TIMEOUT_MILLIS)
            setReadTimeout(TIMEOUT_MILLIS)
        }

        override fun prepareConnection(
            connection: HttpURLConnection,
            httpMethod: String,
        ) {
            // Both files are read before anything is sent; a failure here sends no request.
            val token = bearerToken(tokenFile)
            val context = sslContext(caBundle)
            super.prepareConnection(connection, httpMethod)
            connection.instanceFollowRedirects = false
            check(connection is HttpsURLConnection) { "the key-set address must have the scheme https" }
            connection.sslSocketFactory = context.socketFactory
            connection.setRequestProperty("Authorization", "Bearer $token")
        }
    }
}
