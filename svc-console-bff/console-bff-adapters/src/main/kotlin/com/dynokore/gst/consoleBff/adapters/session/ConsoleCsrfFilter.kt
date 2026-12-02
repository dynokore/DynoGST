package com.dynokore.gst.consoleBff.adapters.session

import com.dynokore.gst.consoleBff.adapters.authz.ConsoleReadAuthorisationFilter
import com.dynokore.platform.serviceruntime.http.Problems
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.filter.OncePerRequestFilter
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/**
 * Synchronizer-token check of every state-changing console request (OWASP CSRF Prevention Cheat Sheet, ASVS V4.2.2,
 * V3.5.3): GET, HEAD and OPTIONS pass; every other method (deny by default, including TRACE and unknown methods) passes
 * only with exactly one [HEADER] value whose SHA-256 hex equals the session's stored `csrf_token_hash`. A wrong or
 * missing token answers 403 `SRT-004`; a request with no session answers 401 `SRT-003` (fail closed). Only the reason
 * name is logged, never the presented value or the stored hash.
 *
 * [csrfHashOfCookie] is `JooqSessionStore.csrfHashOfCookie`.
 */
class ConsoleCsrfFilter(
    private val csrfHashOfCookie: (String) -> String?,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(ConsoleCsrfFilter::class.java)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val refusal = if (request.method in SAFE_METHODS) null else check(request)
        if (refusal == null) {
            chain.doFilter(request, response)
        } else {
            refuse(response, refusal)
        }
    }

    /** The refusal of an unsafe request, or null when it carries the token of its session. */
    private fun check(request: HttpServletRequest): Refusal? {
        val cookies = request.cookies?.filter { it.name == SessionCookie.NAME }.orEmpty()
        val stored = if (cookies.size == 1) csrfHashOfCookie(cookies.single().value) else null
        val presented = request.getHeaders(HEADER)?.toList().orEmpty()
        return when {
            request.getAttribute(ConsoleSessionFilter.PRINCIPAL_ATTRIBUTE) == null -> Refusal.NO_PRINCIPAL

            stored == null -> Refusal.NO_SESSION_ROW

            presented.size != 1 -> Refusal.HEADER_NOT_ONE

            // the hash of the presented value against the stored hash, in constant time
            !MessageDigest.isEqual(
                sha256(presented.single()).toByteArray(StandardCharsets.US_ASCII),
                stored.toByteArray(StandardCharsets.US_ASCII),
            ) -> Refusal.TOKEN_MISMATCH

            else -> null
        }
    }

    private enum class Refusal(
        val unauthenticated: Boolean,
    ) {
        NO_PRINCIPAL(true),
        NO_SESSION_ROW(true),
        HEADER_NOT_ONE(false),
        TOKEN_MISMATCH(false),
    }

    private fun refuse(
        response: HttpServletResponse,
        reason: Refusal,
    ) {
        log.debug("console csrf check refused: {}", reason.name)
        val correlation = CorrelationContext.currentCorrelationId()?.value ?: "http:${UUID.randomUUID()}"
        val answer =
            if (reason.unauthenticated) {
                Problems.unauthenticated(
                    correlation,
                )
            } else {
                Problems.accessDenied(correlation)
            }
        response.status = answer.status
        response.contentType = Problems.CONTENT_TYPE
        response.characterEncoding = StandardCharsets.UTF_8.name()
        response.writer.write(answer.body)
    }

    companion object {
        /** The request header of the token; header names are matched case-insensitively by the servlet container. */
        const val HEADER = "X-CSRF-Token"

        /** After the session, rate-limit and read-authorisation filters, whatever their absolute order. */
        const val ORDER: Int = ConsoleReadAuthorisationFilter.ORDER + 1

        private val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")
    }
}
