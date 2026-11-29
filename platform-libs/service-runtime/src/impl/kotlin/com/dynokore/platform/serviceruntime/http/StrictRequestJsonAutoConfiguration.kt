package com.dynokore.platform.serviceruntime.http

import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.type.LogicalType
import java.math.BigDecimal

/**
 * INV-T-29718 (INV-AC-29712, INV-REQ-827 b3): in every servlet service on service-runtime a JSON request body value of
 * the wrong type is refused, never converted; [BindingFailureAdvice] answers it with 400 SRT-001.
 *
 * Only the server side's JSON converter is replaced. It reads with a strict copy of the application's [JsonMapper], so
 * every other setting of the application is kept. The application's mapper bean, outbound REST clients (they take
 * `ClientHttpMessageConvertersCustomizer`s), event readers and stored data are not changed.
 *
 * Lowest precedence: it runs after Spring Boot's own customizer (order 0), which sets the lenient converter.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(
    name = [
        "org.springframework.web.servlet.DispatcherServlet",
        "org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer",
        "tools.jackson.databind.json.JsonMapper",
    ],
)
class StrictRequestJsonAutoConfiguration {
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    fun strictRequestJsonCustomizer(
        applicationMapper: ObjectProvider<JsonMapper>,
    ): ServerHttpMessageConvertersCustomizer =
        ServerHttpMessageConvertersCustomizer { converters ->
            applicationMapper.ifAvailable { converters.withJsonConverter(JacksonJsonHttpMessageConverter(strict(it))) }
        }

    private fun strict(mapper: JsonMapper): JsonMapper =
        mapper
            .rebuild()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            // ALLOW_COERCION_OF_SCALARS does not stop a number or boolean being read as a String.
            .withCoercionConfig(LogicalType.Textual) {
                it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
            }
            // A decimal string (money) is a string on the wire; StrictRequestJsonDeserializers says which text.
            .withCoercionConfig(BigDecimal::class.java) {
                it.setCoercion(CoercionInputShape.String, CoercionAction.TryConvert)
            }.addModule(StrictRequestJsonDeserializers.module())
            .build()
}
