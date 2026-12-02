package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.resolvegroup.ReplicaResolveGroupAuthority
import com.dynokore.gst.consoleBff.application.resolvegroup.MasterdataBulk
import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import com.dynokore.gst.consoleBff.application.resolvegroup.SubmissionBoundary
import com.dynokore.gst.consoleBff.contract.model.ResolveGroupRequest
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.module.SimpleModule
import java.time.Clock
import java.time.Duration
import java.util.UUID

private val CANONICAL_UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/**
 * A UUID member that is read only from canonical 8-4-4-4-12 hexadecimal JSON text (INV-REQ-941). The default UUID
 * deserializer also takes a 24-character base64 text and shorter dashed texts; both are refused here.
 */
class StrictUuidDeserializer : ValueDeserializer<UUID>() {
    /** A null member is refused too: it would otherwise reach the use case as a null in a non-null list. */
    override fun getNullValue(ctxt: DeserializationContext): UUID =
        ctxt.reportInputMismatch(UUID::class.java, "a docUuids member must not be null")

    override fun deserialize(
        parser: JsonParser,
        ctxt: DeserializationContext,
    ): UUID {
        val text = if (parser.currentToken() == JsonToken.VALUE_STRING) parser.string else null
        if (text == null || !CANONICAL_UUID.matches(text)) {
            return ctxt.handleWeirdStringValue(UUID::class.java, text.orEmpty(), "not a canonical UUID") as UUID
        }
        return UUID.fromString(text)
    }
}

/** Binds [StrictUuidDeserializer] to the members of `docUuids` of [ResolveGroupRequest] only. */
interface ResolveGroupRequestMixin {
    @get:JsonDeserialize(contentUsing = StrictUuidDeserializer::class)
    val docUuids: List<UUID>
}

/** The module is scoped by a mix-in on one request type: no other type, and no global mapper setting, changes. */
class ResolveGroupJacksonModule : SimpleModule("resolveGroupStrictDocUuids") {
    init {
        setMixInAnnotation(ResolveGroupRequest::class.java, ResolveGroupRequestMixin::class.java)
    }
}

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
