package io.github.stream29.kodex.backend.http

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertSame

class BusinessCallExceptionTest {
    @Test
    fun reportedErrorIncludesStructuredDiagnostics() {
        val error = BusinessError(BusinessErrorCode.BUSY, "request-1", BusinessEffect.NotApplied, JsonPrimitive("capacity"))
        val exception = BusinessCallException(BusinessCallFailure.Reported(error), "G01")
        val message = exception.message.orEmpty()
        for (part in listOf("[G01]", "HTTP 429", "BUSY", "NotApplied", "capacity", "request-1")) {
            assertContains(message, part)
        }
    }

    @Test
    fun transportCauseAndDetailAreRetained() {
        val cause = IllegalArgumentException("invalid payload")
        val exception = BusinessCallException(BusinessCallFailure.NotSent, "G02", "encoding", cause)
        assertSame(cause, exception.cause)
        for (part in listOf("[G02]", "Request not sent", "encoding", "invalid payload")) {
            assertContains(exception.message.orEmpty(), part)
        }
    }
}
