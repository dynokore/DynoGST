package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.resolvegroup.ReplicaResolveGroupAuthority
import com.dynokore.gst.consoleBff.application.resolvegroup.MasterdataBulk
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.gst.consoleBff.application.resolvegroup.SubmissionBoundary
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

/**
 * resolveGroup (INV-REQ-941, INV-REQ-959): the use case over the replica authority and the two owner clients
 * (`SubmissionBoundaryClient`, `MasterdataBulkClient`; their base URLs `console.submission-svc-url` and
 * `console.masterdata-svc-url` are required properties), and the problem mapper that `ExceptionsController` uses.
 */
@Configuration(proxyBeanMethods = false)
class ResolveGroupConfiguration {
    @Bean
    fun resolveGroup(
        authorityReplica: AuthorityReplica,
        clock: Clock,
        boundary: SubmissionBoundary,
        bulk: MasterdataBulk,
    ) = ResolveGroup(ReplicaResolveGroupAuthority(authorityReplica, clock, Duration.ofSeconds(1)), boundary, bulk)

    @Bean
    fun resolveGroupProblemMapper() = ResolveGroupProblemMapper()

    @Bean
    fun resolveGroupJacksonModule() = ResolveGroupJacksonModule()
}
