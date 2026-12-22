package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val openAiErrorParameterTest by testSuite {
    test("provider error.param keeps unknown fields but not credential values") {
        val known = """{"error":{"param":"model","code":"invalid_request_error"}}""".httpFailureDiagnostic()
        assertEquals("model", known.errorParam)
        val unknown = """{"error":{"param":"new_field[0].value","code":"vendor_code"}}""".httpFailureDiagnostic()
        assertEquals("new_field[0].value", unknown.errorParam)
        assertEquals("vendor_code", unknown.errorCode)
        val secret = """{"error":{"param":"Authorization: Bearer secret","code":"invalid_request_error"}}""".httpFailureDiagnostic()
        assertFalse(secret.toString().contains("Bearer secret"))
    }

    test("error.param redacts line-delimited credentials before single-pass reversible escaping") {
        val rawParam = "field\\tail\nCookie=session-cookie\n\u0000"
        val expectedRaw = "field\\tail\nCookie=[redacted]\n\u0000"
        val expectedEscaped = "field\\\\tail\\u000aCookie=[redacted]\\u000a\\u0000"

        val httpDiag = """{"error":{"param":"field\\tail\nCookie=session-cookie\n\u0000","code":"vendor_code"}}"""
            .httpFailureDiagnostic()
        val createdDiag = requireNotNull(
            ResponsesStreamEvent.Created(
                Response(id = "resp_c", error = ResponseError(param = rawParam, code = "vendor_code")),
            ).toFailureDiagnostic(),
        )
        val otherFlatDiag = requireNotNull(
            ResponsesStreamEvent.Other(
                Json.parseToJsonElement(
                    """{"type":"error","code":"vendor_code","message":"msg","param":"field\\tail\nCookie=session-cookie\n\u0000","response_id":"resp_o"}""",
                ),
            ).toFailureDiagnostic(),
        )
        val otherNestedDiag = requireNotNull(
            ResponsesStreamEvent.Other(
                Json.parseToJsonElement(
                    """{"type":"error","code":"outer_code","error":{"type":"nested_type","code":"inner_code","param":"field\\tail\nCookie=session-cookie\n\u0000","response_id":"resp_n"}}""",
                ),
            ).toFailureDiagnostic(),
        )
        val otherNonString = requireNotNull(
            ResponsesStreamEvent.Other(
                Json.parseToJsonElement(
                    """{"type":"error","code":123,"message":true,"param":false,"response_id":456,"error":{"type":789}}""",
                ),
            ).toFailureDiagnostic(),
        )

        assertEquals(null, otherFlatDiag.errorType)
        assertEquals("vendor_code", otherFlatDiag.errorCode)
        assertEquals("msg", otherFlatDiag.errorMessage)
        assertEquals("resp_o", otherFlatDiag.responseId)
        assertEquals("nested_type", otherNestedDiag.errorType)
        assertEquals("inner_code", otherNestedDiag.errorCode)
        assertEquals("resp_n", otherNestedDiag.responseId)
        assertEquals(null, otherNonString.errorCode)
        assertEquals(null, otherNonString.errorType)
        assertEquals(null, otherNonString.errorMessage)
        assertEquals(null, otherNonString.errorParam)
        assertEquals(null, otherNonString.responseId)

        for (diag in listOf(httpDiag, createdDiag, otherFlatDiag, otherNestedDiag)) {
            assertEquals(expectedRaw, diag.errorParam)
            assertFalse(diag.errorParam.orEmpty().contains("session-cookie"))
            assertTrue(diag.toString().contains("errorParam=$expectedEscaped"))
            assertFalse(diag.toString().contains("""\\u000a"""))

            val formatted = formatOpenAiFailureDiagnostic(diag.copy(requestId = "req_1"))
            assertTrue(formatted.contains("param=$expectedEscaped;"))
            assertTrue(formatted.contains("request ID=req_1;"))
            assertFalse(formatted.contains("""\\u000a"""))

            val attempt = OpenAiAttemptResult(
                stage = OpenAiAttemptStage.Termination,
                outcome = OpenAiCallOutcome.ResponseError,
                status = 400,
                errorCode = diag.errorCode,
                errorType = diag.errorType,
                errorParam = diag.errorParam,
                requestId = "req_1",
                oaiRequestId = null,
                cfRay = null,
                usage = null,
                errorMessage = diag.errorMessage,
            )
            assertTrue(attempt.toString().contains("errorParam=$expectedEscaped"))
            assertFalse(attempt.toString().contains("""\\u000a"""))
        }
    }
}
