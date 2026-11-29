package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.clients.AttestationReadClient
import com.dynokore.gst.consoleBff.adapters.clients.PayloadSampleMetaClient
import com.dynokore.gst.consoleBff.adapters.clients.PayloadSampleRecordClient
import com.dynokore.gst.consoleBff.adapters.clients.SampleCheckReadClient
import com.dynokore.gst.consoleBff.application.renditionevidence.GetEntityRenditionEvidence
import com.dynokore.gst.consoleBff.application.renditionevidence.GetEntityRenditionEvidenceWithSamples
import com.dynokore.gst.consoleBff.application.renditionevidence.GetRenditionSampleContent
import com.dynokore.platform.serviceruntime.logging.CorrelationContext
import com.dynokore.platform.serviceruntime.resilience.http.CurrentDeadline
import com.dynokore.platform.serviceruntime.resilience.http.CurrentEndUserToken
import com.dynokore.platform.serviceruntime.tracing.CurrentTraceParent
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.util.concurrent.Executor

/**
 * getEntityRenditionEvidence and getRenditionSampleContent (INV-REQ-1036): the use cases over the tenancy-svc,
 * evidence-svc and payload-svc read clients and their controller. The clients are not component-scanned, so they are
 * imported here; their base URLs `console.tenancy-svc-url`, `console.evidence-svc-url` and `console.payload-svc-url`
 * are required properties with no default (12-factor).
 */
@Configuration(proxyBeanMethods = false)
@Import(
    AttestationReadClient::class,
    SampleCheckReadClient::class,
    PayloadSampleMetaClient::class,
    PayloadSampleRecordClient::class,
)
class RenditionEvidenceConfiguration {
    @Bean
    fun getEntityRenditionEvidence(
        attestations: AttestationReadClient,
        sampleChecks: SampleCheckReadClient,
    ) = GetEntityRenditionEvidence(attestations, sampleChecks)

    @Bean
    fun getEntityRenditionEvidenceWithSamples(
        getEntityRenditionEvidence: GetEntityRenditionEvidence,
        sampleMeta: PayloadSampleMetaClient,
    ) = GetEntityRenditionEvidenceWithSamples(getEntityRenditionEvidence, sampleMeta, requestContextExecutor())

    @Bean
    fun getRenditionSampleContent(records: PayloadSampleRecordClient) = GetRenditionSampleContent(records)

    @Bean
    fun renditionEvidenceController(
        getEntityRenditionEvidenceWithSamples: GetEntityRenditionEvidenceWithSamples,
        getRenditionSampleContent: GetRenditionSampleContent,
        overridesProblemMapper: OverridesProblemMapper,
    ) = RenditionEvidenceController(
        getEntityRenditionEvidenceWithSamples,
        getRenditionSampleContent,
        overridesProblemMapper,
    )
}

/**
 * Runs each task on a new virtual thread, never a reused one, with the request context of the thread that calls
 * `execute` bound again: the deadline of the operation, the end-user token, the W3C trace parent and the correlation
 * id. All are scoped values, which a new thread does not inherit. An absent value stays unbound.
 */
internal fun requestContextExecutor(): Executor =
    Executor { task ->
        // captured here, on the calling thread
        val deadline = CurrentDeadline.current()
        val token = CurrentEndUserToken.current()
        val traceParent = CurrentTraceParent.current()
        val correlation = CorrelationContext.currentCorrelationId()
        var work: () -> Unit = { task.run() }
        work = carrying(deadline, work) { value, next -> CurrentDeadline.callWith(value, next) }
        work = carrying(token, work) { value, next -> CurrentEndUserToken.callWith(value, next) }
        work = carrying(traceParent, work) { value, next -> CurrentTraceParent.callWith(value, next) }
        work = carrying(correlation, work) { value, next -> CorrelationContext.withCorrelation(value, next) }
        Thread.ofVirtual().start(work)
    }

/** [next] run inside [bind] of [value], or [next] itself when there is no value to bind. */
private fun <T : Any> carrying(
    value: T?,
    next: () -> Unit,
    bind: (T, () -> Unit) -> Unit,
): () -> Unit = if (value == null) next else ({ bind(value, next) })
