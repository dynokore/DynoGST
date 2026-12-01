package com.dynokore.platform.serviceruntime.binding

import com.dynokore.platform.serviceruntime.ServiceRuntimeConfiguration
import com.dynokore.platform.serviceruntime.composition.L1CompositionAutoConfiguration
import com.dynokore.platform.serviceruntime.composition.sorted
import com.dynokore.platform.serviceruntime.datasource.withBindingKey
import com.dynokore.platform.serviceruntime.identity.EndUserPrincipalResolver
import com.dynokore.platform.serviceruntime.identity.TokenIssuerUnavailableException
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.serviceruntime.replica.OperationRoleMap
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.KeySourceException
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.context.annotation.ImportCandidates
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.DeferredImportSelector
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.type.AnnotationMetadata
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

private const val ISSUER = "gst.bindings.identity-provider-issuer-uri"
private const val JWK_SET = "gst.bindings.identity-provider-jwk-set-uri"
private const val SELECTION = "gst.bindings.identity-provider"
private const val AUDIENCE = "service-runtime.end-user-identity.audience"
private const val APPLICATION_ISSUER = "test.application-issuer"
private const val APPLICATION_DISCOVERY = "test.application-discovery"

/** INV-AC-30047 (INV-REQ-882 behaviour 6): the library's identity-provider binding from two installation settings. */
class ConfiguredIdentityProviderTest {
    private val first = TestIssuer("a", serverTls)
    private val second = TestIssuer("b", serverTls)
    private val plain = PlainServer(first)

    @AfterEach
    fun stop() {
        first.stop()
        second.stop()
        plain.stop()
    }

    private fun runner(
        properties: Map<String, String>,
        application: Class<*> = Application::class.java,
        audience: String? = "svc",
    ): ApplicationContextRunner {
        val all =
            properties +
                listOfNotNull(audience?.let { AUDIENCE to it }) +
                // what a TPL-16 service sets, for the identity and tracing auto-configurations
                mapOf("service-runtime.workload-identity.audience" to "svc", "gst.service" to "svc")
        return ApplicationContextRunner()
            .withBindingKey()
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withBean(AuthorityReplica::class.java, {
                AuthorityReplica(Clock.systemUTC(), OperationRoleMap { emptyMap() }).also { it.onSnapshotComplete(0) }
            })
            // verbatim: withPropertyValues trims values, which would hide a blank one
            .withInitializer { it.environment.propertySources.addFirst(MapPropertySource("verbatim", all)) }
            .withUserConfiguration(application)
    }

    private fun AssertableApplicationContext.resolvers(): List<EndUserPrincipalResolver> =
        getBeansOfType(EndUserPrincipalResolver::class.java).values.toList()

    private fun AssertableApplicationContext.onlyResolver(): EndUserPrincipalResolver {
        startupFailure shouldBe null
        resolvers().size shouldBe 1
        return resolvers().single()
    }

    private fun refusedStart(
        properties: Map<String, String>,
        expected: String,
        audience: String? = "svc",
    ) {
        runner(properties, audience = audience).run { context ->
            val messages = generateSequence(context.startupFailure) { it.cause }.mapNotNull { it.message }.toList()
            messages.filter { expected in it }.size shouldBeGreaterThan 0
        }
    }

    private fun refusedIssuer(value: String) = refusedStart(mapOf(ISSUER to value), "$ISSUER must be")

    private fun refusedKeySet(value: String) =
        refusedStart(mapOf(ISSUER to first.issuer, JWK_SET to value), "$JWK_SET must be")

    private fun startsWithoutResolver(properties: Map<String, String>) {
        runner(properties).run { context ->
            context.startupFailure shouldBe null
            context.resolvers().shouldBeEmpty()
            context.getBeansOfType(IdentityProvider::class.java).size shouldBe 0
        }
    }

    private fun resolvesOnlyItsOwnTokens(resolver: EndUserPrincipalResolver) {
        resolver.resolve(first.token())?.actor shouldBe "p1"
        resolver.resolve(first.token(iss = second.issuer)) shouldBe null
        resolver.resolve(first.token(audience = "another-svc")) shouldBe null
        resolver.resolve(first.token(expiresAt = Instant.now().minusSeconds(120))) shouldBe null
        resolver.resolve(first.token(signer = second.keys)) shouldBe null
    }

    @Test
    fun `INV-AC-30047 (1) both settings give one resolver that accepts only tokens of that issuer and audience`() {
        runner(mapOf(ISSUER to first.issuer, JWK_SET to first.directKeys)).run { context ->
            resolvesOnlyItsOwnTokens(context.onlyResolver())
            first.requests shouldContain first.directKeysPath
            first.requests shouldNotContain first.discoveryPath
        }
    }

    @Test
    fun `INV-AC-30047 (1) the https scheme is compared without case and the key set address may have a query`() {
        val issuer = first.issuer.replace("https://", "HTTPS://")
        val keySet = first.directKeys.replace("https://", "Https://") + "?v=1"
        runner(mapOf(ISSUER to issuer, JWK_SET to keySet)).run { context ->
            val resolver = context.onlyResolver()
            resolver.resolve(first.token(iss = issuer))?.actor shouldBe "p1"
            resolver.resolve(first.token(iss = first.issuer)) shouldBe null
        }
    }

    @Test
    fun `INV-AC-30047 (1) an iss that differs from the issuer setting only in spelling is refused`() {
        runner(mapOf(ISSUER to first.issuer, JWK_SET to first.directKeys)).run { context ->
            val resolver = context.onlyResolver()
            listOf(first.issuer.replace("https://", "HTTPS://"), "${first.issuer}/", first.issuer.uppercase())
                .forEach { resolver.resolve(first.token(iss = it)) shouldBe null }
        }
    }

    @Test
    fun `INV-AC-30047 (1) the library resolver is registered before the composition that needs a resolver`() {
        val order = sorted(platformImports()).toList()
        val library = order.indexOf(ConfiguredIdentityProviderAutoConfiguration::class.java.name)
        library shouldBeGreaterThan order.indexOf(ServiceRuntimeConfiguration::class.java.name)
        library shouldBeLessThan order.indexOf(L1CompositionAutoConfiguration::class.java.name)
    }

    @Test
    fun `INV-AC-30047 (1) a resolver of the service wins over the one of the library binding`() {
        listOf(
            OwnResolverMethodApplication::class.java,
            OwnResolverAfterApplication::class.java,
        ).forEach { application ->
            runner(mapOf(ISSUER to first.issuer), application).run { context ->
                context.onlyResolver() shouldBe context.getBean("applicationResolver")
            }
        }
    }

    @Test
    fun `INV-AC-30047 (2) the issuer setting alone reads the key set from the discovery document`() {
        runner(mapOf(ISSUER to first.issuer)).run { context ->
            resolvesOnlyItsOwnTokens(context.onlyResolver())
            first.requests.distinct() shouldContainExactly listOf(first.discoveryPath, first.keysPath)
        }
    }

    @Test
    fun `INV-AC-30047 (3) with neither setting there is no resolver`() {
        startsWithoutResolver(emptyMap())
    }

    @Test
    fun `INV-AC-30047 (3) the selection name set to customer-oidc selects nothing`() {
        startsWithoutResolver(mapOf(SELECTION to "customer-oidc"))
    }

    @Test
    fun `INV-AC-30047 (3) the selection name set to managed-oidc selects nothing`() {
        startsWithoutResolver(mapOf(SELECTION to "managed-oidc"))
    }

    @Test
    fun `INV-AC-30047 (3) the look-alike name identity-providers-issuer-uri selects nothing`() {
        startsWithoutResolver(mapOf("gst.bindings.identity-providers-issuer-uri" to first.issuer))
    }

    @Test
    fun `INV-AC-30047 (3) the look-alike prefix service-runtime selects nothing`() {
        startsWithoutResolver(mapOf("service-runtime.bindings.identity-provider-issuer-uri" to first.issuer))
    }

    @Test
    fun `INV-AC-30047 (4) an empty issuer setting stops the start`() {
        refusedIssuer("")
    }

    @Test
    fun `INV-AC-30047 (4) a blank issuer setting stops the start`() {
        refusedIssuer("   ")
    }

    @Test
    fun `INV-AC-30047 (4) an empty key set setting stops the start`() {
        refusedKeySet("")
    }

    @Test
    fun `INV-AC-30047 (4) a blank key set setting stops the start`() {
        refusedKeySet("   ")
    }

    @Test
    fun `INV-AC-30047 (4) a key set setting without an issuer setting stops the start`() {
        refusedStart(mapOf(JWK_SET to first.directKeys), "$JWK_SET is set without $ISSUER")
    }

    @Test
    fun `INV-AC-30047 (4) an issuer setting without an audience stops the start`() {
        refusedStart(mapOf(ISSUER to first.issuer), "$AUDIENCE must be configured", audience = null)
    }

    private fun applicationProviderWins(application: Class<*>) {
        val properties = mapOf(ISSUER to first.issuer, APPLICATION_ISSUER to second.issuer)
        runner(properties, application).run { context ->
            val resolver = context.onlyResolver()
            context.getBeanNamesForType(IdentityProvider::class.java).toList() shouldContainExactly
                listOf("applicationIdentityProvider")
            resolver.resolve(second.token())?.actor shouldBe "p1"
            resolver.resolve(first.token()) shouldBe null
        }
    }

    @Test
    fun `INV-AC-30047 (5) a provider in a class imported after ServiceRuntimeConfiguration wins`() {
        applicationProviderWins(ProviderAfterApplication::class.java)
    }

    @Test
    fun `INV-AC-30047 (5) a provider that is a bean method of the importing class wins`() {
        applicationProviderWins(ProviderMethodApplication::class.java)
    }

    @Test
    fun `INV-AC-30047 (5) a provider in a class imported before ServiceRuntimeConfiguration wins`() {
        applicationProviderWins(ProviderBeforeApplication::class.java)
    }

    @Test
    fun `INV-AC-30047 (6) the environment variable names bind the two settings`() {
        val variables =
            mapOf<String, Any>(
                "GST_BINDINGS_IDENTITYPROVIDERISSUERURI" to first.issuer,
                "GST_BINDINGS_IDENTITYPROVIDERJWKSETURI" to first.directKeys,
            )
        val name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
        runner(emptyMap())
            .withInitializer {
                it.environment.propertySources.replace(name, SystemEnvironmentPropertySource(name, variables))
            }.run { context ->
                context.onlyResolver().resolve(first.token())?.actor shouldBe "p1"
                first.requests shouldContain first.directKeysPath
                first.requests shouldNotContain first.discoveryPath
            }
    }

    @Test
    fun `INV-AC-30047 (7) an issuer that is an http URL of 127_0_0_1 stops the start`() {
        refusedIssuer("http://127.0.0.1:${plain.port}/realms/a")
    }

    @Test
    fun `INV-AC-30047 (7) an issuer that is an http URL of localhost stops the start`() {
        refusedIssuer("http://localhost:${plain.port}/realms/a")
    }

    @Test
    fun `INV-AC-30047 (7) an issuer without a scheme stops the start`() {
        refusedIssuer("id.test/realms/a")
        refusedIssuer("//id.test/realms/a")
    }

    @Test
    fun `INV-AC-30047 (7) an issuer with the scheme httpsx stops the start`() {
        refusedIssuer("httpsx://id.test/realms/a")
    }

    @Test
    fun `INV-AC-30047 (7) an https issuer without a host stops the start`() {
        refusedIssuer("https:///realms/a")
        refusedIssuer("https:id.test")
        refusedIssuer("https://")
    }

    @Test
    fun `INV-AC-30047 (7) an https issuer with a query stops the start`() {
        refusedIssuer("${first.issuer}?realm=a")
        refusedIssuer("${first.issuer}?")
    }

    @Test
    fun `INV-AC-30047 (7) an https issuer with a fragment stops the start`() {
        refusedIssuer("${first.issuer}#a")
        refusedIssuer("${first.issuer}#")
    }

    @Test
    fun `INV-AC-30047 (7) a key set setting that is an http URL of 127_0_0_1 stops the start`() {
        refusedKeySet(plain.keys)
        plain.requests.shouldBeEmpty()
    }

    @Test
    fun `INV-AC-30047 (7) a key set setting without a scheme stops the start`() {
        refusedKeySet("id.test/keys")
    }

    @Test
    fun `INV-AC-30047 (7) an https key set setting without a host stops the start`() {
        refusedKeySet("https:///keys")
    }

    private fun resolvesNoToken(jwksUri: String?) {
        first.jwksUri = jwksUri
        runner(mapOf(ISSUER to first.issuer)).run { context ->
            val resolver = context.onlyResolver()
            repeat(2) {
                shouldThrow<TokenIssuerUnavailableException> { resolver.resolve(first.token()) }
            }
            first.requests shouldContain first.discoveryPath
            plain.requests.shouldBeEmpty()
        }
    }

    @Test
    fun `INV-AC-30047 (7) a discovered http jwks_uri resolves no token and is never requested`() {
        resolvesNoToken(plain.keys)
    }

    @Test
    fun `INV-AC-30047 (7) a discovery document without a usable jwks_uri resolves no token`() {
        listOf(null, "", "id.test/keys", "https:///keys", "https://id .test/keys").forEach { resolvesNoToken(it) }
    }

    @Test
    fun `INV-AC-30047 (7) a redirect of an https key set to http is not followed`() {
        first.redirectKeysTo = plain.keys
        runner(mapOf(ISSUER to first.issuer, JWK_SET to first.directKeys)).run { context ->
            val resolver = context.onlyResolver()
            shouldThrow<TokenIssuerUnavailableException> { resolver.resolve(first.token()) }
            first.requests shouldContain first.directKeysPath
            plain.requests.shouldBeEmpty()
        }
    }

    /**
     * The discovery document names [member] as its issuer (a JSON value; null leaves the member out) and a `jwks_uri`
     * on a server of its own that serves the signing key set, so a document wrongly accepted resolves the token.
     */
    private fun refusesTheDocument(
        member: String?,
        setting: String = first.issuer,
    ) {
        val keyServer = TestIssuer("k", serverTls)
        try {
            keyServer.servedKeys = first.keys
            first.documentIssuer = member
            first.jwksUri = keyServer.directKeys
            runner(mapOf(ISSUER to setting)).run { context ->
                val resolver = context.onlyResolver()
                repeat(2) {
                    val failure =
                        shouldThrow<TokenIssuerUnavailableException> { resolver.resolve(first.token(iss = setting)) }
                    generateSequence<Throwable>(failure) { it.cause }
                        .filterIsInstance<KeySourceException>()
                        .map { it.message }
                        .toList() shouldContain "the issuer of the discovery document does not equal $ISSUER"
                }
                first.requests.distinct() shouldContainExactly listOf(first.discoveryPath)
                keyServer.requests.shouldBeEmpty()
            }
        } finally {
            keyServer.stop()
        }
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document that names another issuer is refused`() {
        listOf(
            second.issuer,
            "${first.issuer}-other",
            "${first.issuer}/tenant",
            first.issuer.dropLast(1),
            "",
            " ${first.issuer}",
            "${first.issuer} ",
        ).forEach { refusesTheDocument(quoted(it)) }
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document without an issuer is refused`() {
        refusesTheDocument(null)
        refusesTheDocument("null")
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document whose issuer is not a string is refused`() {
        listOf("7", "true", "[${quoted(first.issuer)}]", """{"issuer":${quoted(first.issuer)}}""")
            .forEach { refusesTheDocument(it) }
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document issuer with a trailing slash added is refused`() {
        refusesTheDocument(quoted("${first.issuer}/"))
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document issuer with a trailing slash removed is refused`() {
        refusesTheDocument(quoted(first.issuer), setting = "${first.issuer}/")
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document issuer in another letter case of the host or path is refused`() {
        val setting = first.issuer.replace("https://127.0.0.1", "https://localhost")
        listOf(setting.replace("localhost", "LocalHost"), setting.replace("/realms/", "/Realms/"))
            .forEach { refusesTheDocument(quoted(it), setting = setting) }
    }

    @Test
    fun `INV-AC-30047 (8) a discovery document issuer equal to a setting with a trailing slash is accepted`() {
        val setting = "${first.issuer}/"
        first.documentIssuer = quoted(setting)
        runner(mapOf(ISSUER to setting)).run { context ->
            context.onlyResolver().resolve(first.token(iss = setting))?.actor shouldBe "p1"
        }
    }

    @Test
    fun `INV-AC-30047 (8) with the key set setting the discovery document issuer is not read`() {
        first.documentIssuer = quoted(second.issuer)
        runner(mapOf(ISSUER to first.issuer, JWK_SET to first.directKeys)).run { context ->
            context.onlyResolver().resolve(first.token())?.actor shouldBe "p1"
            first.requests shouldNotContain first.discoveryPath
        }
    }

    @Test
    fun `INV-AC-30047 (8) a provider of the service is unchanged whatever issuer the discovery document names`() {
        listOf(null, "7", quoted(first.issuer)).forEach { member ->
            second.documentIssuer = member
            val properties = mapOf(APPLICATION_ISSUER to second.issuer, APPLICATION_DISCOVERY to "true")
            runner(properties, ProviderBeforeApplication::class.java).run { context ->
                context.onlyResolver().resolve(second.token())?.actor shouldBe "p1"
                second.requests shouldContain second.discoveryPath
            }
        }
    }

    companion object {
        private lateinit var directory: Path
        private lateinit var serverTls: SSLContext
        private lateinit var previousTrust: SSLSocketFactory

        /** A key pair made now in a temporary directory; the JVM trusts its certificate only while this class runs. */
        @BeforeAll
        @JvmStatic
        fun trustATestCertificate() {
            directory = Files.createTempDirectory("test-tls")
            val file = directory.resolve("server.p12")
            val passphrase = UUID.randomUUID().toString()
            generateKeyPair(file, passphrase)
            val store = KeyStore.getInstance("PKCS12")
            Files.newInputStream(file).use { store.load(it, passphrase.toCharArray()) }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keyManagers.init(store, passphrase.toCharArray())
            serverTls = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
            val trusted = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            trusted.setCertificateEntry("server", store.getCertificate("server"))
            val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trustManagers.init(trusted)
            val clientTls = SSLContext.getInstance("TLS").apply { init(null, trustManagers.trustManagers, null) }
            previousTrust = HttpsURLConnection.getDefaultSSLSocketFactory()
            HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.socketFactory)
            warmUpTls()
        }

        /**
         * One request before the cases: the key set client gives up after 500 ms, which the first TLS handshake of a
         * cold JVM can exceed, so whichever case runs first would fail without its request arriving.
         */
        private fun warmUpTls() {
            val server = TestIssuer("w", serverTls)
            try {
                URI(server.directKeys).toURL().readText()
            } finally {
                server.stop()
            }
        }

        /** The JDK's `keytool`: a self-signed server certificate for localhost and 127.0.0.1, valid for one day. */
        private fun generateKeyPair(
            file: Path,
            passphrase: String,
        ) {
            val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val options =
                "-genkeypair -alias server -keyalg RSA -keysize 2048 -validity 1 -dname CN=localhost " +
                    "-ext SAN=dns:localhost,ip:127.0.0.1 -storetype PKCS12"
            val command = listOf(keytool) + options.split(' ') + listOf("-keystore", "$file", "-storepass", passphrase)
            val process =
                ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
            process.waitFor(60, TimeUnit.SECONDS).shouldBeTrue()
            process.exitValue() shouldBe 0
        }

        @AfterAll
        @JvmStatic
        fun restoreTrust() {
            HttpsURLConnection.setDefaultSSLSocketFactory(previousTrust)
            directory.toFile().deleteRecursively()
        }
    }

    /** An issuer on a local HTTPS server: its discovery document and its own signing key set. */
    private class TestIssuer(
        realm: String,
        tls: SSLContext,
    ) {
        val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val requests: MutableList<String> = CopyOnWriteArrayList()
        private val server: HttpsServer =
            HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                httpsConfigurator = HttpsConfigurator(tls)
            }
        private val origin = "https://127.0.0.1:${server.address.port}"
        val issuer = "$origin/realms/$realm"
        val discoveryPath = "/realms/$realm/.well-known/openid-configuration"
        val keysPath = "/realms/$realm/keys"
        val directKeysPath = "/realms/$realm/direct-keys"
        val directKeys = "$origin$directKeysPath"

        @Volatile var jwksUri: String? = "$origin$keysPath"

        @Volatile var redirectKeysTo: String? = null

        /** The JSON value of the `issuer` member of the discovery document; null leaves the member out. */
        @Volatile var documentIssuer: String? = quoted(issuer)

        @Volatile var servedKeys: KeyPair = keys

        init {
            server.createContext("/") { exchange ->
                val path = exchange.requestURI.path
                requests += path
                val redirect = redirectKeysTo
                when {
                    path == discoveryPath -> {
                        val members =
                            listOfNotNull(
                                documentIssuer?.let { """"issuer":$it""" },
                                jwksUri?.let { """"jwks_uri":${quoted(it)}""" },
                            )
                        exchange.answer(members.joinToString(",", "{", "}"))
                    }

                    redirect != null -> {
                        exchange.responseHeaders.add("Location", redirect)
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    path == keysPath || path == directKeysPath -> {
                        exchange.answer(keySet())
                    }

                    else -> {
                        exchange.sendResponseHeaders(404, -1)
                        exchange.close()
                    }
                }
            }
            server.start()
        }

        fun keySet(): String = JWKSet(RSAKey.Builder(servedKeys.public as RSAPublicKey).keyID("k").build()).toString()

        fun token(
            iss: String = issuer,
            audience: String = "svc",
            expiresAt: Instant = Instant.now().plusSeconds(300),
            signer: KeyPair = keys,
        ): String {
            val claims =
                JWTClaimsSet
                    .Builder()
                    .subject("p1")
                    .issuer(iss)
                    .audience(audience)
                    .issueTime(Date.from(Instant.now().minusSeconds(600)))
                    .expirationTime(Date.from(expiresAt))
                    .build()
            val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k").build(), claims)
            jwt.sign(RSASSASigner(signer.private as RSAPrivateKey))
            return "Bearer " + jwt.serialize()
        }

        fun stop() = server.stop(0)
    }

    /** A plain-HTTP server that serves the key set of [issuer] and records every request. */
    private class PlainServer(
        issuer: TestIssuer,
    ) {
        val requests: MutableList<String> = CopyOnWriteArrayList()
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val keys = "http://127.0.0.1:$port/keys"

        init {
            server.createContext("/") { exchange ->
                requests += exchange.requestURI.path
                exchange.answer(issuer.keySet())
            }
            server.start()
        }

        fun stop() = server.stop(0)
    }
}

private fun quoted(value: String) = "\"$value\""

private fun HttpExchange.answer(body: String) {
    val bytes = body.toByteArray()
    responseHeaders.add("Content-Type", "application/json")
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

/** The platform auto-configurations the `AutoConfiguration.imports` files on the classpath name. */
private fun platformImports(): List<Class<*>> =
    ImportCandidates
        .load(AutoConfiguration::class.java, ConfiguredIdentityProviderTest::class.java.classLoader)
        .filter { it.startsWith("com.dynokore.platform.") }
        .map { Class.forName(it) }

/** Stands in for `@SpringBootApplication`'s auto-configuration: processed after all user configuration. */
internal class PlatformImports : DeferredImportSelector {
    override fun selectImports(importingClassMetadata: AnnotationMetadata): Array<String> = sorted(platformImports())
}

/** TPL-18's application class. */
@Configuration(proxyBeanMethods = false)
@Import(ServiceRuntimeConfiguration::class, PlatformImports::class)
internal class Application

private fun applicationProvider(environment: Environment): IdentityProvider {
    val issuer = environment.getRequiredProperty(APPLICATION_ISSUER)
    val discovery = environment.getProperty(APPLICATION_DISCOVERY).toBoolean()
    return IdentityProvider { OidcIssuer(issuer, if (discovery) null else "$issuer/direct-keys") }
}

@Configuration(proxyBeanMethods = false)
internal class ApplicationProviderConfiguration {
    @Bean
    fun applicationIdentityProvider(environment: Environment): IdentityProvider = applicationProvider(environment)
}

@Configuration(proxyBeanMethods = false)
@Import(ServiceRuntimeConfiguration::class, ApplicationProviderConfiguration::class, PlatformImports::class)
internal class ProviderAfterApplication

@Configuration(proxyBeanMethods = false)
@Import(ApplicationProviderConfiguration::class, ServiceRuntimeConfiguration::class, PlatformImports::class)
internal class ProviderBeforeApplication

@Configuration(proxyBeanMethods = false)
@Import(ServiceRuntimeConfiguration::class, PlatformImports::class)
internal class ProviderMethodApplication {
    @Bean
    fun applicationIdentityProvider(environment: Environment): IdentityProvider = applicationProvider(environment)
}

@Configuration(proxyBeanMethods = false)
@Import(ServiceRuntimeConfiguration::class, PlatformImports::class)
internal class OwnResolverMethodApplication {
    @Bean
    fun applicationResolver(): EndUserPrincipalResolver = EndUserPrincipalResolver { null }
}

@Configuration(proxyBeanMethods = false)
internal class OwnResolverConfiguration {
    @Bean
    fun applicationResolver(): EndUserPrincipalResolver = EndUserPrincipalResolver { null }
}

@Configuration(proxyBeanMethods = false)
@Import(ServiceRuntimeConfiguration::class, OwnResolverConfiguration::class, PlatformImports::class)
internal class OwnResolverAfterApplication
