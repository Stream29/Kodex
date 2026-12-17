package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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
}
