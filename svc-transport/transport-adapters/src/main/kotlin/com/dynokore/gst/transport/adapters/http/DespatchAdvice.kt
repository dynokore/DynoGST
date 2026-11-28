package com.dynokore.gst.transport.adapters.http

import com.dynokore.platform.serviceruntime.http.ClosedErrorCode
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.HandlerMethodValidationException

/**
 * The despatch operations, scoped to [DespatchController]: a body that does not parse or breaks the request schema (an
 * eleventh package member, a type code that is neither 380 nor 381) is 400 SRT-001 with the API-20 envelope. The text
 * offered is never echoed (API-22).
 */
@RestControllerAdvice(assignableTypes = [DespatchController::class])
class DespatchAdvice(
    private val refusals: ApiRefusalAdvice,
) {
    @ExceptionHandler(
        HttpMessageNotReadableException::class,
        MethodArgumentNotValidException::class,
        HandlerMethodValidationException::class,
    )
    fun contractViolation(): ResponseEntity<String> = refusals.refuse(ApiRefusal(ClosedErrorCode.CONTRACT_VIOLATION))
}
