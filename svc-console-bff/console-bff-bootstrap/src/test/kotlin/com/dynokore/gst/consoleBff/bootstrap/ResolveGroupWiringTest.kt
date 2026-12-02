package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.application.resolvegroup.ResolveGroup
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.RestController
import java.nio.file.Path

/** INV-AC-21324 in the composed application (TPL-18): one use case, one mapper, one ExceptionsController. */
class ResolveGroupWiringTest {
    @Test
    fun `INV-AC-21324 the offline context has one use case, one mapper and one ExceptionsController`(
        @TempDir dir: Path,
    ) {
        ConsoleContext.offline(dir).run { context ->
            context.startupFailure shouldBe null
            context.getBeansOfType(ResolveGroup::class.java).size shouldBe 1
            context.getBeansOfType(ResolveGroupProblemMapper::class.java).size shouldBe 1
            context.getBeansOfType(ExceptionsController::class.java).size shouldBe 1
            context
                .getBeansWithAnnotation(RestController::class.java)
                .values
                .none { it.javaClass.simpleName.startsWith("ResolveGroupController") } shouldBe true
        }
    }

    @Test
    fun `INV-AC-21324 an unauthenticated call of the route is answered 401 by the controller`(
        @TempDir dir: Path,
    ) {
        ConsoleContext.offline(dir).run { context ->
            context.startupFailure shouldBe null
            val mvc =
                MockMvcBuilders
                    .standaloneSetup(context.getBean(ExceptionsController::class.java))
                    .setControllerAdvice(ExceptionsProblemAdvice())
                    .build()
            val response =
                mvc
                    .perform(
                        post("/bff/entities/E1/group-resolutions")
                            .contentType("application/json")
                            .header("Idempotency-Key", "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")
                            .content(BODY),
                    ).andReturn()
                    .response
            // no session attributes: 401, not the generated 501
            response.status shouldBe 401
        }
    }

    private companion object {
        const val DOC = "00000000-0000-0000-0000-000000000007"
        const val BODY =
            """{"errorCode":"MDM-003","counterpartyRef":"C1","docUuids":["$DOC"],""" +
                """"resolvedIdentifiers":[],"evidenceRef":"EV"}"""
    }
}
