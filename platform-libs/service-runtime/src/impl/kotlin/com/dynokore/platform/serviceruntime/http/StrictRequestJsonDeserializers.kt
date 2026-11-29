package com.dynokore.platform.serviceruntime.http

import com.fasterxml.jackson.annotation.JsonFormat
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.ValueDeserializerModifier
import tools.jackson.databind.deser.std.DelegatingDeserializer
import tools.jackson.databind.jsontype.TypeDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.type.ArrayType
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * INV-T-29718 (INV-AC-29712, INV-REQ-827 b3; OWASP ASVS V5, NIST SP 800-53 SI-10): the token a JSON request value must
 * have, tested before the type's own deserializer reads it. Jackson's coercion settings alone still read numbers into
 * dates, blank and `null` texts as absent values, and refuse a decimal written as a string.
 *
 * Target classes are compared by equality. A class that is not named here keeps its own deserializer. A JSON null is not
 * affected. A refusal is an input mismatch with fixed text: no sent value is in it.
 */
internal object StrictRequestJsonDeserializers {
    fun module(): JacksonModule = SimpleModule("gst-strict-request-json").setDeserializerModifier(Modifier())

    private fun primitiveAndBoxed(vararg types: Class<*>?): List<Class<*>> = types.map { checkNotNull(it) }

    private val numberTargets: Set<Class<*>> =
        listOf(Int::class, Long::class, Short::class, Float::class, Double::class)
            .flatMap { primitiveAndBoxed(it.javaPrimitiveType, it.javaObjectType) }
            .toSet() + BigInteger::class.java

    private val booleanTargets: Set<Class<*>> =
        primitiveAndBoxed(Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType).toSet()

    private val textTargets: Set<Class<*>> = setOf(LocalDate::class.java, URI::class.java, UUID::class.java)

    private val dateTimeTargets: Set<Class<*>> = setOf(OffsetDateTime::class.java, Instant::class.java)

    private val DECIMAL_NUMERAL = Regex("-?[0-9]+(\\.[0-9]+)?")

    private fun ruleFor(type: Class<*>): Rule? =
        when (type) {
            in numberTargets -> Rule.NUMBER
            in booleanTargets -> Rule.BOOLEAN
            in textTargets -> Rule.TEXT
            in dateTimeTargets -> Rule.DATE_TIME_TEXT
            BigDecimal::class.java -> Rule.UNMARKED_DECIMAL
            else -> null
        }

    private enum class Rule {
        NUMBER,
        BOOLEAN,
        TEXT,
        DATE_TIME_TEXT,
        BYTES_TEXT,
        UNMARKED_DECIMAL,
        MARKED_DECIMAL,
        ;

        fun accepts(parser: JsonParser): Boolean =
            when (this) {
                NUMBER, UNMARKED_DECIMAL -> isNumber(parser)
                BOOLEAN -> parser.hasToken(JsonToken.VALUE_TRUE) || parser.hasToken(JsonToken.VALUE_FALSE)
                TEXT -> text(parser) { it.isNotEmpty() && isStripped(it) }
                DATE_TIME_TEXT -> TEXT.accepts(parser) && parser.string.any { it == 'T' || it == 't' }
                BYTES_TEXT -> text(parser) { isStripped(it) }
                MARKED_DECIMAL -> text(parser) { DECIMAL_NUMERAL.matches(it) }
            }

        // Equal to Java's `strip()` result (which Kotlin hides on String): no white space at either end.
        private fun isStripped(text: String): Boolean = text == text.trim { Character.isWhitespace(it) }

        private fun isNumber(parser: JsonParser): Boolean =
            parser.hasToken(JsonToken.VALUE_NUMBER_INT) || parser.hasToken(JsonToken.VALUE_NUMBER_FLOAT)

        private fun text(
            parser: JsonParser,
            test: (String) -> Boolean,
        ): Boolean = parser.hasToken(JsonToken.VALUE_STRING) && test(parser.string)
    }

    private class Modifier : ValueDeserializerModifier() {
        override fun modifyDeserializer(
            config: DeserializationConfig,
            beanDescRef: BeanDescription.Supplier,
            deserializer: ValueDeserializer<*>,
        ): ValueDeserializer<*> = ruleFor(beanDescRef.beanClass)?.let { Checked(deserializer, it) } ?: deserializer

        override fun modifyEnumDeserializer(
            config: DeserializationConfig,
            type: JavaType,
            beanDescRef: BeanDescription.Supplier,
            deserializer: ValueDeserializer<*>,
        ): ValueDeserializer<*> = Checked(deserializer, Rule.TEXT)

        override fun modifyArrayDeserializer(
            config: DeserializationConfig,
            valueType: ArrayType,
            beanDescRef: BeanDescription.Supplier,
            deserializer: ValueDeserializer<*>,
        ): ValueDeserializer<*> =
            if (valueType.rawClass == ByteArray::class.java) Checked(deserializer, Rule.BYTES_TEXT) else deserializer
    }

    private class Checked(
        delegate: ValueDeserializer<*>,
        private val rule: Rule,
    ) : DelegatingDeserializer(delegate) {
        override fun newDelegatingInstance(newDelegatee: ValueDeserializer<*>): ValueDeserializer<*> =
            Checked(newDelegatee, rule)

        // A decimal's rule depends on the property: the contract generator marks a decimal string (money) with
        // `@JsonFormat(shape = STRING)`. Without a property, and without the mark, only a number is read.
        override fun createContextual(
            ctxt: DeserializationContext,
            property: BeanProperty?,
        ): ValueDeserializer<*> {
            val contextual = super.createContextual(ctxt, property) as Checked
            if (rule != Rule.UNMARKED_DECIMAL || property == null) return contextual
            val shape = property.findPropertyFormat(ctxt.config, BigDecimal::class.java).shape
            return if (shape == JsonFormat.Shape.STRING) {
                Checked(contextual.delegatee, Rule.MARKED_DECIMAL)
            } else {
                contextual
            }
        }

        override fun deserialize(
            p: JsonParser,
            ctxt: DeserializationContext,
        ): Any? {
            check(p, ctxt)
            return super.deserialize(p, ctxt)
        }

        override fun deserialize(
            p: JsonParser,
            ctxt: DeserializationContext,
            intoValue: Any,
        ): Any? {
            check(p, ctxt)
            @Suppress("UNCHECKED_CAST")
            return (delegatee as ValueDeserializer<Any>).deserialize(p, ctxt, intoValue)
        }

        override fun deserializeWithType(
            p: JsonParser,
            ctxt: DeserializationContext,
            typeDeserializer: TypeDeserializer,
        ): Any? {
            check(p, ctxt)
            return super.deserializeWithType(p, ctxt, typeDeserializer)
        }

        private fun check(
            parser: JsonParser,
            ctxt: DeserializationContext,
        ) {
            if (!parser.hasToken(JsonToken.VALUE_NULL) && !rule.accepts(parser)) {
                ctxt.reportInputMismatch<Any>(this, "the value does not have the JSON type the contract names")
            }
        }
    }
}
