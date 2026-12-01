package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.override.JooqOverrideTargets
import com.dynokore.gst.consoleBff.adapters.override.ReplicaOverrideAuthority
import com.dynokore.gst.consoleBff.application.override.OverrideException
import com.dynokore.gst.consoleBff.application.override.OverrideTargets
import com.dynokore.gst.consoleBff.application.override.PayloadOverrides
import com.dynokore.gst.consoleBff.application.override.PreviewOverride
import com.dynokore.gst.consoleBff.application.override.SubmissionOverrides
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancykernel.TransactionRunner
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

/**
 * overrideException (INV-REQ-500): the routing use case over the jOOQ read of the exception row, the replica
 * authority and the two owner clients (`PayloadOverrideClient`, `SubmissionOverrideClient`, whose base URLs are
 * required properties), and the problem mapper that `ExceptionsController` uses.
 * Nothing here writes the exception row (single writer per state).
 */
@Configuration(proxyBeanMethods = false)
class OverridesConfiguration {
    @Bean
    @Suppress("LongParameterList") // one parameter per collaborator of the use case
    fun overrideException(
        authorityReplica: AuthorityReplica,
        dsl: DSLContext,
        transactions: TransactionRunner,
        clock: Clock,
        payload: PayloadOverrides,
        submission: SubmissionOverrides,
    ) = OverrideException(
        OverrideTargets { exceptionId ->
            transactions.inTransaction { JooqOverrideTargets(dsl).find(exceptionId) }
        },
        ReplicaOverrideAuthority(authorityReplica, clock, Duration.ofSeconds(1)),
        payload,
        submission,
    )

    /** getOverridePreview (INV-REQ-943): the same targets, authority and payload owner as overrideException. */
    @Bean
    @Suppress("LongParameterList") // one parameter per collaborator of the use case
    fun previewOverride(
        authorityReplica: AuthorityReplica,
        dsl: DSLContext,
        transactions: TransactionRunner,
        clock: Clock,
        payload: PayloadOverrides,
    ) = PreviewOverride(
        OverrideTargets { exceptionId ->
            transactions.inTransaction { JooqOverrideTargets(dsl).find(exceptionId) }
        },
        ReplicaOverrideAuthority(authorityReplica, clock, Duration.ofSeconds(1)),
        CatalogueConsequenceTexts(),
        payload,
    )

    @Bean
    fun overridesProblemMapper() = OverridesProblemMapper()
}
