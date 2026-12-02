package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.contract.model.ResolveGroupRequest
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.module.SimpleModule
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
            return ctxt.handleWeirdStringValue(UUID::class.java, text ?: "", "not a canonical UUID") as UUID
        }
        return UUID.fromString(text)
    }
}

/** Binds [StrictUuidDeserializer] to the members of `docUuids` of [ResolveGroupRequest] only. */
abstract class ResolveGroupRequestMixin {
    @get:JsonDeserialize(contentUsing = StrictUuidDeserializer::class)
    abstract val docUuids: List<UUID>
}

/** The module is scoped by a mix-in on one request type: no other type, and no global mapper setting, changes. */
class ResolveGroupJacksonModule : SimpleModule("resolveGroupStrictDocUuids") {
    init {
        setMixInAnnotation(ResolveGroupRequest::class.java, ResolveGroupRequestMixin::class.java)
    }
}
