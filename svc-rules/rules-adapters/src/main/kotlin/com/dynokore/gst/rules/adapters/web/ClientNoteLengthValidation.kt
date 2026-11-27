package com.dynokore.gst.rules.adapters.web

import com.dynokore.gst.rules.contract.model.SubmitForApprovalRequest
import jakarta.validation.Configuration
import org.hibernate.validator.HibernateValidatorConfiguration
import org.springframework.boot.validation.autoconfigure.ValidationConfigurationCustomizer

/**
 * A character of `clientNote` is one Unicode code point, the unit of `maxLength` in JSON Schema 2020-12 (INV-T-28439).
 * The `@Size` of the generated getter counts UTF-16 units, so it would refuse a valid note of supplementary-plane
 * characters before the use case. This ignores the annotations of that one getter only; the bound is enforced by the
 * use case (`MappingPackAuthoring.submit`) and again by the store (OWASP ASVS V5).
 */
class ClientNoteLengthValidation : ValidationConfigurationCustomizer {
    override fun customize(configuration: Configuration<*>) {
        // fails closed: with another validation provider the application does not start
        val hibernate =
            checkNotNull(configuration as? HibernateValidatorConfiguration) {
                "the validation provider is not Hibernate Validator"
            }
        val mapping = hibernate.createConstraintMapping()
        mapping
            .type(SubmitForApprovalRequest::class.java)
            .getter("clientNote")
            .ignoreAnnotations(true)
        hibernate.addMapping(mapping)
    }
}
