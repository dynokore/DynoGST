package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.authz.CatalogueReadPermissions
import com.dynokore.gst.consoleBff.adapters.authz.ReplicaEntityScope
import com.dynokore.gst.consoleBff.adapters.exceptions.JooqExceptionQueue
import com.dynokore.gst.consoleBff.application.exceptions.ExceptionQueue
import com.dynokore.gst.consoleBff.application.exceptions.ListExceptions
import com.dynokore.gst.consoleBff.application.exceptions.QueuedException
import com.dynokore.gst.consoleBff.application.override.OverrideException
import com.dynokore.gst.consoleBff.application.override.PreviewOverride
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.gst.consoleBff.domain.badge.ItemState
import com.dynokore.gst.consoleBff.domain.exceptions.ExceptionSortKey
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

/** The getExceptions read (INV-REQ-940): the use case over the replica scope and the jOOQ queue, and its controller. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsoleExceptionsProperties::class)
class ExceptionsConfiguration {
    @Bean
    fun listExceptions(
        authorityReplica: AuthorityReplica,
        dsl: DSLContext,
        transactions: TransactionRunner,
        clock: Clock,
        properties: ConsoleExceptionsProperties,
    ) = ListExceptions(
        ReplicaEntityScope(authorityReplica, CatalogueReadPermissions(), clock, Duration.ofSeconds(1)),
        transactional(JooqExceptionQueue(dsl), transactions),
        properties.maxLimit,
    )

    @Bean
    @Suppress("LongParameterList") // one parameter per collaborator of the controller
    fun exceptionsController(
        listExceptions: ListExceptions,
        overrideException: OverrideException,
        overridesProblemMapper: OverridesProblemMapper,
        previewOverride: PreviewOverride,
        resolveGroup: ResolveGroup,
        resolveGroupProblemMapper: ResolveGroupProblemMapper,
    ) = ExceptionsController(
        listExceptions,
        overrideException,
        overridesProblemMapper,
        previewOverride,
        resolveGroup,
        resolveGroupProblemMapper,
    )

    @Bean
    fun exceptionsProblemAdvice() = ExceptionsProblemAdvice()

    /** Each page read runs in one transaction, so the request tenant binding is set on its connection (INV-REQ-854). */
    private fun transactional(
        queue: ExceptionQueue,
        transactions: TransactionRunner,
    ) = object : ExceptionQueue {
        @Suppress("LongParameterList") // the port shape, repeated
        override fun page(
            tenantId: String,
            entityRefs: Set<String>,
            state: ItemState?,
            deferred: Boolean,
            after: ExceptionSortKey?,
            limit: Int,
        ): List<QueuedException> =
            transactions.inTransaction { queue.page(tenantId, entityRefs, state, deferred, after, limit) }
    }
}

/**
 * `console.exceptions.*`: [maxLimit] is the largest page size of getExceptions, equal to the `maximum` of the
 * limit parameter in the pinned contract (a test compares them). No default in code: a missing or non-positive
 * value fails the start with a message naming the property (12-factor).
 */
@ConfigurationProperties("console.exceptions")
class ConsoleExceptionsProperties(
    maxLimit: Int?,
) {
    val maxLimit: Int =
        requireNotNull(maxLimit) { "console.exceptions.max-limit is required" }
            .also { require(it >= 1) { "console.exceptions.max-limit must be at least 1, was $it" } }
}
