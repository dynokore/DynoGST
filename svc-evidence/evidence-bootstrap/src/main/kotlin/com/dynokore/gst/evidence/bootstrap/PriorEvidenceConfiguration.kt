package com.dynokore.gst.evidence.bootstrap

import com.dynokore.gst.evidence.adapters.events.PriorSubmissionEvidenceImportedOutbox
import com.dynokore.gst.evidence.adapters.http.PermittedPriorEvidenceCall
import com.dynokore.gst.evidence.adapters.http.ReplicaPriorEvidenceAuthorizer
import com.dynokore.gst.evidence.adapters.persistence.JooqPriorEvidenceStore
import com.dynokore.gst.evidence.application.migration.ImportPriorEvidence
import com.dynokore.gst.evidence.application.migration.PriorEvidenceAuthorizer
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import org.jooq.DSLContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The beans of `importPriorEvidence` (INV-REQ-1109): the authorizer over the service's one `AuthorityReplica`, the
 * jOOQ store, the outbox publisher and the use case. The use case is given the authorizer of
 * [PermittedPriorEvidenceCall], not the [PriorEvidenceAuthorizer] bean, so a request asks that bean once and the use
 * case still refuses any call the decision does not cover. The clock that stamps `imported_at` ticks in microseconds,
 * the precision of the column, so the answer equals the stored value.
 */
@Configuration(proxyBeanMethods = false)
class PriorEvidenceConfiguration {
    @Bean
    fun priorEvidenceAuthorizer(
        replica: AuthorityReplica,
        clock: Clock,
    ): PriorEvidenceAuthorizer = ReplicaPriorEvidenceAuthorizer(replica, clock)

    @Bean
    fun permittedPriorEvidenceCall(): PermittedPriorEvidenceCall = PermittedPriorEvidenceCall()

    @Bean
    fun priorEvidenceStore(dsl: DSLContext): JooqPriorEvidenceStore = JooqPriorEvidenceStore(dsl)

    @Bean
    fun priorSubmissionEvidenceImportedOutbox(outbox: OutboxWriter): PriorSubmissionEvidenceImportedOutbox =
        PriorSubmissionEvidenceImportedOutbox(outbox)

    @Bean
    fun importPriorEvidence(
        permittedCall: PermittedPriorEvidenceCall,
        store: JooqPriorEvidenceStore,
        events: PriorSubmissionEvidenceImportedOutbox,
        clock: Clock,
    ): ImportPriorEvidence =
        ImportPriorEvidence(
            permittedCall.authorizer,
            store,
            events,
            Clock.tick(clock, Duration.ofNanos(MICRO_NANOS)),
        ) { UUID.randomUUID() }

    private companion object {
        const val MICRO_NANOS = 1_000L
    }
}
