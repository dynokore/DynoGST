package com.dynokore.gst.rules.adapters.web

import com.dynokore.gst.rules.contract.model.AcceptSourceClassEntryRequest
import com.dynokore.gst.rules.contract.model.SubmitForApprovalRequest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import jakarta.validation.Validation
import jakarta.validation.Validator
import jakarta.validation.constraints.Size
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ClientNoteLengthValidationTest {
    private fun annotationsOf(
        validator: Validator,
        type: Class<*>,
        property: String,
    ) = validator
        .getConstraintsForClass(type)
        .getConstraintsForProperty(property)
        ?.constraintDescriptors
        .orEmpty()
        .map { it.annotation.annotationClass.java }

    @Test
    @DisplayName("INV-AC-28443 the customizer removes the constraints of clientNote and of no look-alike")
    fun `INV-AC-28443 only clientNote loses its constraints`() {
        val configuration = Validation.byDefaultProvider().configure()
        ClientNoteLengthValidation().customize(configuration)
        configuration.buildValidatorFactory().use { factory ->
            val validator = factory.validator
            annotationsOf(validator, SubmitForApprovalRequest::class.java, "clientNote").shouldBeEmpty()
            annotationsOf(validator, AcceptSourceClassEntryRequest::class.java, "rationale") shouldContain
                Size::class.java
        }
    }
}
