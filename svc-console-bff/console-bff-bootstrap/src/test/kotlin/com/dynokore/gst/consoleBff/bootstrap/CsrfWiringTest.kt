package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.authz.ConsoleReadAuthorisationFilter
import com.dynokore.gst.consoleBff.adapters.ratelimit.ConsoleRateLimitFilter
import com.dynokore.gst.consoleBff.adapters.session.ConsoleCsrfFilter
import com.dynokore.gst.consoleBff.adapters.session.ConsoleSessionFilter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.web.servlet.FilterRegistrationBean
import java.nio.file.Path

/** INV-AC-31672 in the composed application (TPL-18): the CSRF filter follows the other three filters. */
class CsrfWiringTest {
    private data class Reg(
        val filterClass: Class<*>,
        val order: Int,
        val patterns: Collection<String>,
    )

    private fun registrations(beans: Collection<FilterRegistrationBean<*>>) =
        beans.map { Reg(it.filter!!.javaClass, it.order, it.urlPatterns) }

    /** The assertion of the criterion over a list of registrations; throws naming the offence. */
    private fun assertComposition(regs: List<Reg>) {
        val csrf = regs.filter { it.filterClass == ConsoleCsrfFilter::class.java }
        check(csrf.size == 1) { "the CSRF filter must be registered once, found ${csrf.size}" }
        val others =
            listOf(
                ConsoleReadAuthorisationFilter::class.java,
                ConsoleRateLimitFilter::class.java,
                ConsoleSessionFilter::class.java,
            ).map { type -> regs.single { it.filterClass == type } }
        check(others.all { csrf.single().order > it.order }) {
            "the CSRF order must be strictly greater than every earlier filter: ${csrf.single().order} vs " +
                others.map { it.order }
        }
        check(csrf.single().patterns.toList() == listOf("/*")) { "the CSRF url pattern must be /*" }
    }

    private fun good() =
        listOf(
            Reg(ConsoleSessionFilter::class.java, ConsoleSessionFilter.ORDER, listOf("/*")),
            Reg(ConsoleRateLimitFilter::class.java, ConsoleRateLimitFilter.ORDER, listOf("/*")),
            Reg(ConsoleReadAuthorisationFilter::class.java, ConsoleReadAuthorisationFilter.ORDER, listOf("/*")),
            Reg(ConsoleCsrfFilter::class.java, ConsoleCsrfFilter.ORDER, listOf("/*")),
        )

    @Test
    fun `INV-AC-31672 the CSRF filter is registered once after the session, rate-limit and read filters`(
        @TempDir dir: Path,
    ) {
        ConsoleContext.offline(dir).run { context ->
            context.startupFailure shouldBe null
            val regs = registrations(context.getBeansOfType(FilterRegistrationBean::class.java).values)
            assertComposition(regs)
            context.getBeansOfType(ConsoleCsrfFilter::class.java).size shouldBe 1
            regs.single { it.filterClass == ConsoleCsrfFilter::class.java }.order shouldBe ConsoleCsrfFilter.ORDER
        }
    }

    @Test
    fun `INV-AC-31672 a CSRF order equal to or below the read-authorisation order fails the composition check`() {
        listOf(ConsoleReadAuthorisationFilter.ORDER, ConsoleRateLimitFilter.ORDER, ConsoleSessionFilter.ORDER).forEach {
            shouldThrow<IllegalStateException> {
                assertComposition(
                    good().filter { r -> r.filterClass != ConsoleCsrfFilter::class.java } +
                        Reg(ConsoleCsrfFilter::class.java, it, listOf("/*")),
                )
            }.message shouldContain "strictly greater"
        }
    }

    @Test
    fun `INV-AC-31672 a second or missing CSRF registration and another url pattern fail the composition check`() {
        shouldThrow<IllegalStateException> {
            assertComposition(good() + Reg(ConsoleCsrfFilter::class.java, 1_000, listOf("/*")))
        }.message shouldContain "once"
        shouldThrow<IllegalStateException> {
            assertComposition(good().filter { it.filterClass != ConsoleCsrfFilter::class.java })
        }.message shouldContain "once"
        shouldThrow<IllegalStateException> {
            assertComposition(
                good().filter { it.filterClass != ConsoleCsrfFilter::class.java } +
                    Reg(ConsoleCsrfFilter::class.java, ConsoleCsrfFilter.ORDER, listOf("/api/*")),
            )
        }.message shouldContain "/*"
    }
}
