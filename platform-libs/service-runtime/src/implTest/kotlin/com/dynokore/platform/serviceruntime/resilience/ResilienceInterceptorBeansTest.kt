package com.dynokore.platform.serviceruntime.resilience

import com.dynokore.platform.serviceruntime.client.InternalRestClientAutoConfiguration
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentEndUserToken
import com.dynokore.platform.serviceruntime.resilience.http.DeadlinePropagationInterceptor
import com.dynokore.platform.serviceruntime.resilience.http.EndUserTokenPropagationInterceptor
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import org.springframework.web.client.RestClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration

/** INV-AC-31938: both library interceptors are registered, each keyed by its own bean name. */
class ResilienceInterceptorBeansTest {
    private val clock: Clock = Clock.systemUTC()

    private class Marker : ClientHttpRequestInterceptor {
        override fun intercept(
            request: HttpRequest,
            body: ByteArray,
            execution: ClientHttpRequestExecution,
        ): ClientHttpResponse = execution.execute(request, body)
    }

    @Configuration(proxyBeanMethods = false)
    class ClockConfiguration {
        @Bean
        fun clock(): Clock = Clock.systemUTC()
    }

    @Configuration(proxyBeanMethods = false)
    class OtherNameConfiguration {
        @Bean
        fun someOtherInterceptor(): ClientHttpRequestInterceptor = Marker()
    }

    /** Registered after [ResilienceAutoConfiguration] (an auto-configuration ordered behind it). */
    @AutoConfiguration(after = [ResilienceAutoConfiguration::class])
    class AfterAutoConfiguration {
        @Bean
        fun lateInterceptor(): ClientHttpRequestInterceptor = Marker()
    }

    @Configuration(proxyBeanMethods = false)
    class SameNameEndUser {
        @Bean
        fun endUserTokenPropagationInterceptor(): ClientHttpRequestInterceptor = APP_END_USER
    }

    @Configuration(proxyBeanMethods = false)
    class SameNameDeadline {
        @Bean
        fun deadlinePropagationInterceptor(): ClientHttpRequestInterceptor = APP_DEADLINE
    }

    @Configuration(proxyBeanMethods = false)
    class LookAlikes {
        @Bean
        fun endUserTokenPropagationInterceptors(): ClientHttpRequestInterceptor = Marker()

        @Bean(name = ["EndUserTokenPropagationInterceptor"])
        fun upperCase(): ClientHttpRequestInterceptor = Marker()

        @Bean
        fun endUserTokenPropagationInterceptor2(): ClientHttpRequestInterceptor = Marker()
    }

    private fun runner() =
        ApplicationContextRunner()
            .withUserConfiguration(ClockConfiguration::class.java)
            .withConfiguration(AutoConfigurations.of(ResilienceAutoConfiguration::class.java))

    private fun ApplicationContext.interceptors() = getBeansOfType(ClientHttpRequestInterceptor::class.java)

    private fun ApplicationContext.libraryPresent() {
        getBean("deadlinePropagationInterceptor").shouldBeInstanceOf<DeadlinePropagationInterceptor>()
        getBean("endUserTokenPropagationInterceptor").shouldBeInstanceOf<EndUserTokenPropagationInterceptor>()
    }

    private inline fun <reified T> Any.shouldBeInstanceOf() {
        (this is T) shouldBe true
    }

    @Test
    fun `INV-AC-31938 (1) default context holds exactly the two library interceptors`() {
        runner().run { context ->
            context.libraryPresent()
            context.interceptors().keys shouldContainExactlyInAnyOrder
                listOf("deadlinePropagationInterceptor", "endUserTokenPropagationInterceptor")
        }
    }

    @Test
    fun `INV-AC-31938 (2) another interceptor bean registered before keeps both library beans`() {
        runner().withUserConfiguration(OtherNameConfiguration::class.java).run { context ->
            context.libraryPresent()
            context.interceptors().keys shouldContainExactlyInAnyOrder
                listOf("deadlinePropagationInterceptor", "endUserTokenPropagationInterceptor", "someOtherInterceptor")
        }
    }

    @Test
    fun `INV-AC-31938 (3) another interceptor bean registered after keeps both library beans`() {
        runner().withConfiguration(AutoConfigurations.of(AfterAutoConfiguration::class.java)).run { context ->
            context.libraryPresent()
            context.interceptors().keys shouldContainExactlyInAnyOrder
                listOf("deadlinePropagationInterceptor", "endUserTokenPropagationInterceptor", "lateInterceptor")
        }
    }

    @Test
    fun `INV-AC-31938 (4) an application bean named endUserTokenPropagationInterceptor replaces only that one`() {
        runner().withUserConfiguration(SameNameEndUser::class.java).run { context ->
            context.getBean("endUserTokenPropagationInterceptor") shouldBeSameInstanceAs APP_END_USER
            context.getBean("deadlinePropagationInterceptor").shouldBeInstanceOf<DeadlinePropagationInterceptor>()
            context.getBeansOfType(EndUserTokenPropagationInterceptor::class.java).isEmpty() shouldBe true
        }
    }

    @Test
    fun `INV-AC-31938 (5) an application bean named deadlinePropagationInterceptor replaces only that one`() {
        runner().withUserConfiguration(SameNameDeadline::class.java).run { context ->
            context.getBean("deadlinePropagationInterceptor") shouldBeSameInstanceAs APP_DEADLINE
            context
                .getBean(
                    "endUserTokenPropagationInterceptor",
                ).shouldBeInstanceOf<EndUserTokenPropagationInterceptor>()
            context.getBeansOfType(DeadlinePropagationInterceptor::class.java).isEmpty() shouldBe true
        }
    }

    @Test
    fun `INV-AC-31938 (6) look-alike bean names suppress neither library bean`() {
        runner().withUserConfiguration(LookAlikes::class.java).run { context ->
            context.libraryPresent()
            context.containsBean("endUserTokenPropagationInterceptors") shouldBe true
            context.containsBean("EndUserTokenPropagationInterceptor") shouldBe true
            context.containsBean("endUserTokenPropagationInterceptor2") shouldBe true
        }
    }

    @Test
    fun `INV-AC-31938 (7) a built client sends the bound token and the deadline header`() {
        var authorization: String? = "unset"
        var deadline: String? = "unset"
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            authorization = exchange.requestHeaders.getFirst("Authorization")
            deadline = exchange.requestHeaders.getFirst(Deadline.HEADER_NAME)
            val bytes = "ok".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            runner()
                .withConfiguration(AutoConfigurations.of(InternalRestClientAutoConfiguration::class.java))
                .run { context ->
                    val client =
                        context
                            .getBean(RestClient.Builder::class.java)
                            .baseUrl("http://127.0.0.1:${server.address.port}")
                            .build()
                    CurrentDeadline.callWith(Deadline.after(Duration.ofSeconds(30), clock)) {
                        CurrentEndUserToken.callWith("Bearer end-user-token") {
                            client
                                .get()
                                .uri("/")
                                .retrieve()
                                .body(String::class.java)
                        }
                    }
                    authorization shouldBe "Bearer end-user-token"
                    deadline.shouldNotBeNull()

                    authorization = "unset"
                    CurrentDeadline.callWith(Deadline.after(Duration.ofSeconds(30), clock)) {
                        client
                            .get()
                            .uri("/")
                            .retrieve()
                            .body(String::class.java)
                    }
                    authorization.shouldBeNull()
                }
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        val APP_END_USER: ClientHttpRequestInterceptor = Marker()
        val APP_DEADLINE: ClientHttpRequestInterceptor = Marker()
    }
}
