package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.IncompleteDetails
import io.github.stream29.kodex.openai.IncompleteResponse
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.contract.OpenAiSelfFormattedFailure
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal suspend fun <T> retryOpenAiStreamingTransport(
    retry: OpenAiClientRetryConfig,
    block: suspend () -> T,
): T = retryOpenAiStreamingTransportWithBudget(retry) { block() }

val openAiModerationTest by testSuite {
    test("only explicit moderation markers and codes are blocked") {
        fun metadata(json: String) = ResponsesStreamEvent.Metadata(metadata = Json.parseToJsonElement(json).jsonObject)
        assertTrue(metadata("""{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":true,"cyber_trusted_access":false}]}}}}""").explicitModerationReason() != null)
        assertTrue(metadata("""{"openai_chatgpt_moderation_metadata":{"response":{"other_policy":{"outputs":[{"is_blocked":true}]}}}}""").explicitModerationReason() != null)
        for (raw in listOf(
            """{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"cyber_trusted_access":false}]}}}}""",
            """{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":"true"}]}}}}""",
            """{"unrelated":{"is_blocked":true}}""",
            """{"openai_chatgpt_moderation_metadata":{"prompt":{"other_policy":{"is_blocked":true}}}}""",
        )) {
            assertEquals(null, metadata(raw).explicitModerationReason(), raw)
        }

        val failedExpected = mapOf(
            "content_policy_violation" to OpenAiFailureReason.ContentPolicyViolation,
            "misalignment_policy_violation" to OpenAiFailureReason.MisalignmentPolicyViolation,
            "cyber_policy" to OpenAiFailureReason.CyberSecurityBlocked,
            "bio_policy" to OpenAiFailureReason.BioPolicyBlocked,
            "inference_hook_denied" to null,
            "model_not_found" to null,
            "api_key_spend_limit_exceeded" to null,
        )
        for ((code, expected) in failedExpected) {
            assertEquals(expected, ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code))).explicitModerationReason(), code)
            for (error in listOf(ResponseError(code = code), ResponseError(type = code))) {
                val completed = ResponsesStreamEvent.Completed(Response("r", error = error))
                assertEquals(expected, completed.explicitModerationReason(), code)
                if (expected != null) assertEquals(expected, completed.toFailureDiagnostic()?.reason, code)
            }
        }
        assertEquals(null, ResponsesStreamEvent.Failed(FailedResponse(ResponseError(message = "blocked"))).explicitModerationReason())
        assertEquals(
            OpenAiFailureReason.ContentPolicyViolation,
            ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"error","code":"content_policy_violation"}""")).explicitModerationReason(),
        )
        assertEquals(
            OpenAiFailureReason.MisalignmentPolicyViolation,
            ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"error","error":{"code":"misalignment_policy_violation"}}""")).explicitModerationReason(),
        )
        assertEquals(
            null,
            ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"other","code":"content_policy_violation"}""")).explicitModerationReason(),
        )
    }

    test("completed verdict depends on status, error presence and incomplete details; only structured errors authorize recovery") {
        val failed = OpenAiFailureTermination.ResponseFailed
        val incomplete = OpenAiFailureTermination.ResponseIncomplete
        val streamError = OpenAiFailureTermination.StreamError
        fun verify(response: Response, expected: OpenAiFailureTermination?, reason: OpenAiFailureReason? = null): String? {
            val event = ResponsesStreamEvent.Completed(response)
            val diagnostic = event.toFailureDiagnostic()
            assertEquals(expected == null, response.isSuccessfulCompletion(), response.status)
            assertEquals(expected, diagnostic?.termination, response.status)
            assertEquals(reason, diagnostic?.reason)
            assertEquals(null, event.explicitModerationReason())
            assertEquals(response.incompleteDetails?.reason, diagnostic?.incompleteReason)
            return diagnostic?.errorMessage
        }
        for (status in listOf(null, "completed")) {
            val base = Response("r", status = status)
            verify(base, null)
            assertEquals("response.completed carried an empty error object.", verify(base.copy(error = ResponseError()), failed))
            assertEquals("response.completed carried incomplete details without a reason.",
                verify(base.copy(incompleteDetails = IncompleteDetails()), incomplete))
            verify(base.copy(error = ResponseError(type = "server_error")), failed, OpenAiFailureReason.ServerError)
            assertEquals("content_policy_violation", verify(base.copy(error = ResponseError(message = "content_policy_violation")), failed))
        }
        for ((status, termination) in mapOf("failed" to failed, "incomplete" to incomplete)) {
            val base = Response("r", status = status)
            assertEquals("response.completed carried non-completed status '$status'.", verify(base, termination))
            for (detail in listOf("server_error", "content_policy_violation", "content_filter")) {
                verify(base.copy(incompleteDetails = IncompleteDetails(detail)), termination)
            }
            verify(base.copy(error = ResponseError(), incompleteDetails = IncompleteDetails("server_error")), failed)
        }
        for (status in listOf("cancelled", "queued", "in_progress", "", "vendor_status")) {
            val base = Response("r", status = status)
            val message = "response.completed carried non-completed status '$status'."
            assertEquals(message, verify(base, streamError))
            assertEquals(message, verify(base.copy(error = ResponseError(code = "unknown_code")), failed))
            assertEquals(message, verify(base.copy(incompleteDetails = IncompleteDetails("server_error")), incomplete))
        }
    }

    test("diagnostic projection redacts credentials, maps structured HTTP and stream error codes, and falls back to incompleteDetails") {
        val samples = mapOf(
            "Bearer access-token" to "Bearer [redacted]",
            "Cookie=session-cookie" to "Cookie=[redacted]",
            "encrypted-turn-state" to "encrypted-turn-state",
        )
        for ((echo, expected) in samples) {
            val diag = requireNotNull(
                ResponsesStreamEvent.Failed(FailedResponse(ResponseError(message = echo, code = echo, type = echo), id = "resp_1")).toFailureDiagnostic(),
            )
            assertEquals(OpenAiFailureTermination.ResponseFailed, diag.termination)
            assertEquals(null, diag.reason)
            assertEquals(expected, diag.errorCode)
            assertEquals(expected, diag.errorType)
            assertEquals(expected, diag.errorMessage)
            val completed = ResponsesStreamEvent.Completed(Response(
                id = "resp_1", error = ResponseError(message = echo, code = echo, type = echo, param = echo),
                incompleteDetails = IncompleteDetails(echo),
            ))
            assertEquals(diag.copy(errorParam = expected, incompleteReason = expected), completed.toFailureDiagnostic())
            val incomplete = ResponsesStreamEvent.Incomplete(IncompleteResponse(IncompleteDetails(echo), id = "resp_2"))
            assertEquals(expected, incomplete.toFailureDiagnostic()?.incompleteReason)
            assertFalse(OpenAiResponseStreamIncompleteException(IncompleteDetails(echo)).message.orEmpty().contains(echo))
        }

        // Structured HTTP and stream reason truth table (transient vs terminal non-retryable).
        val codeMapping = listOf(
            Triple("Outbound.DeadlineExceeded", OpenAiFailureReason.ServerError, true),
            Triple("upstream_error", OpenAiFailureReason.ServerError, true),
            Triple("server_is_overloaded", OpenAiFailureReason.ServerOverloaded, true),
            Triple("policy_capacity_unavailable", OpenAiFailureReason.PolicyCapacityUnavailable, true),
            Triple("slow_down", OpenAiFailureReason.RateLimitExceeded, true),
            Triple("rate_limit_exceeded", OpenAiFailureReason.RateLimitExceeded, true),
            Triple("usage_limit_reached", OpenAiFailureReason.InsufficientQuota, false),
            Triple("insufficient_quota", OpenAiFailureReason.InsufficientQuota, false),
            Triple("credit_balance_exhausted", OpenAiFailureReason.InsufficientQuota, false),
            Triple("usage_not_included", OpenAiFailureReason.InsufficientQuota, false),
            Triple("spend_limit_reached", OpenAiFailureReason.SpendLimitExceeded, false),
            Triple("api_key_spend_limit_exceeded", OpenAiFailureReason.SpendLimitExceeded, false),
            Triple("budget_reached", OpenAiFailureReason.SpendLimitExceeded, false),
            Triple("content_policy_violation", OpenAiFailureReason.ContentPolicyViolation, false),
            Triple("invalid_encrypted_content", OpenAiFailureReason.InvalidEncryptedContent, false),
            Triple("flex_unavailable", OpenAiFailureReason.FlexUnavailable, false),
            Triple("inference_hook_denied", OpenAiFailureReason.InferenceHookDenied, false),
            Triple("model_not_found", OpenAiFailureReason.ModelNotFound, false),
            Triple("invalid_access_program", OpenAiFailureReason.InvalidRequest, false),
            Triple("unsupported_access_program", OpenAiFailureReason.InvalidRequest, false),
            Triple("audio_too_large", OpenAiFailureReason.InvalidRequest, false),
            Triple("audio_too_short", OpenAiFailureReason.InvalidRequest, false),
            Triple("invalid_audio", OpenAiFailureReason.InvalidRequest, false),
            Triple("invalid_audio_data", OpenAiFailureReason.InvalidRequest, false),
            Triple("invalid_audio_format", OpenAiFailureReason.InvalidRequest, false),
            Triple("missing_audio_sample_rate", OpenAiFailureReason.InvalidRequest, false),
        )
        for ((code, expectedReason, retryable) in codeMapping) {
            assertEquals(expectedReason, ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code))).toFailureDiagnostic()?.reason, code)
            assertEquals(expectedReason, """{"error":{"code":"$code"}}""".httpFailureDiagnostic().reason, code)
            assertEquals(retryable, expectedReason.isRetryableProtocolReason(), code)
            assertEquals(!retryable, expectedReason.isTerminalNonRetryable(), code)
        }

        // Structured precedence and strict string rejection.
        assertEquals(OpenAiFailureReason.ServerError, """{"error":{"type":"upstream_error"}}""".httpFailureDiagnostic().reason)
        assertEquals(OpenAiFailureReason.ContentPolicyViolation, """{"error":{"code":"upstream_error","type":"content_policy_violation"}}""".httpFailureDiagnostic().reason)
        assertEquals(OpenAiFailureReason.InsufficientQuota, """{"error":{"code":"upstream_error","type":"insufficient_quota"}}""".httpFailureDiagnostic().reason)
        for (body in listOf(
            """{"error":{"code":"rate_limit_exceeded extra"}}""",
            """{"error":{"code":true}}""",
            """{"other":{"code":"content_policy_violation"}}""",
            """{"error":{"message":"upstream_error"}}""",
            "upstream_error",
        )) {
            assertEquals(null, body.httpFailureDiagnostic().reason, body)
        }

        // Failed falls back to incompleteDetails; Outbound.EmptyResponse stays unmapped unless paired with incompleteDetails.
        assertEquals(
            OpenAiFailureReason.ContentFilter,
            ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "Outbound.EmptyResponse"), incompleteDetails = IncompleteDetails("content_filter")))
                .toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.MaxOutputTokens,
            ResponsesStreamEvent.Failed(FailedResponse(incompleteDetails = IncompleteDetails("max_output_tokens")))
                .toFailureDiagnostic()?.reason,
        )
        val emptyDiag = ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "Outbound.EmptyResponse", message = "empty"))).toFailureDiagnostic()
        assertEquals(null, emptyDiag?.reason)
        assertEquals("Outbound.EmptyResponse", emptyDiag?.errorCode)

        // withExactQuotaMessage precedence: policy block > structured quota > exact quota message > existing/null.
        assertEquals(OpenAiFailureReason.ContentPolicyViolation, OpenAiFailureReason.ContentPolicyViolation.withExactQuotaMessage("usage_limit_reached"))
        assertEquals(OpenAiFailureReason.SpendLimitExceeded, OpenAiFailureReason.SpendLimitExceeded.withExactQuotaMessage("usage_limit_reached"))
        assertEquals(OpenAiFailureReason.InsufficientQuota, OpenAiFailureReason.InvalidEncryptedContent.withExactQuotaMessage(" usage_limit_reached "))
        assertEquals(OpenAiFailureReason.SpendLimitExceeded, (null as OpenAiFailureReason?).withExactQuotaMessage("spend_limit_reached"))
        assertEquals(null, (null as OpenAiFailureReason?).withExactQuotaMessage("usage_limit_reached now"))
        assertEquals(OpenAiFailureReason.MaxOutputTokens, OpenAiFailureReason.MaxOutputTokens.withExactQuotaMessage("not_quota"))

        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(message = "usage_limit_reached"), incompleteDetails = IncompleteDetails("max_output_tokens")))
                .toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.MaxOutputTokens,
            ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(message = "usage_limit_reached extra"), incompleteDetails = IncompleteDetails("max_output_tokens")))
                .toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.ContentPolicyViolation,
            ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "content_policy_violation", message = "usage_limit_reached")))
                .toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.SpendLimitExceeded,
            ResponsesStreamEvent.Incomplete(IncompleteResponse(error = ResponseError(message = "spend_limit_reached"), incompleteDetails = IncompleteDetails("max_output_tokens")))
                .toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            ResponsesStreamEvent.Error(error = ResponseError(message = "usage_limit_reached"), status = 429).toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            ResponsesStreamEvent.Completed(Response("r", error = ResponseError(message = "usage_limit_reached"))).toFailureDiagnostic()?.reason,
        )
        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"error","error":{"message":"usage_limit_reached"}}""")).toFailureDiagnostic()?.reason,
        )
    }

    test("compaction transport retry stops immediately on moderation or terminal failure, retries transient/unmapped errors, and preserves last diagnostic") {
        var moderationAttempts = 0
        val blocked = assertFailsWith<OpenAiModerationBlockedException> {
            retryOpenAiStreamingTransport(OpenAiClientRetryConfig(maxRetries = 3)) {
                moderationAttempts++
                flowOf(
                    ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "content_policy_violation", message = "Bearer secret"))),
                ).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(1, moderationAttempts)
        assertFalse("secret" in blocked.message.orEmpty())

        assertFailsWith<OpenAiModerationBlockedException> {
            val md = Json.parseToJsonElement("""{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":true}]}}}}""").jsonObject
            flowOf(ResponsesStreamEvent.Metadata(metadata = md)).collectRemoteCompactionV2Response()
        }

        // Transient error retries and switches to terminal failure on attempt 2, preserving attempt-2 metadata and retry count.
        var attempts = 0
        val last = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            retryOpenAiStreamingTransportWithBudget(OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1)) { budget ->
                attempts++
                budget.recordRequestId("req_$attempts")
                budget.recordResponseId("resp_$attempts")
                val event = ResponsesStreamEvent.Failed(
                    FailedResponse(ResponseError(code = if (attempts == 1) "server_is_overloaded" else "context_length_exceeded")),
                )
                budget.recordFailure(event.toFailureDiagnostic())
                flowOf(event).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(2, attempts)
        assertEquals(1, last.retries)
        assertEquals(OpenAiFailureReason.ContextLengthExceeded, last.failureDiagnostic?.reason)
        assertEquals("req_2", last.failureDiagnostic?.requestId)
        assertEquals("resp_2", last.failureDiagnostic?.responseId)

        // Unmapped Outbound.EmptyResponse retries up to budget.
        var emptyAttempts = 0
        assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            retryOpenAiStreamingTransportWithBudget(OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1)) { budget ->
                emptyAttempts++
                val event = ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "Outbound.EmptyResponse")))
                budget.recordFailure(event.toFailureDiagnostic())
                flowOf(event).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(2, emptyAttempts)
    }

    test("moderation projection and failure summaries preserve single escaping, non-reentrancy, and cycle termination") {
        // Other moderation event carries structured fields and event metadata wins over transport fallbacks.
        val otherEvent = ResponsesStreamEvent.Other(
            Json.parseToJsonElement(
                """{"type":"error","response_id":"resp_event","error":{"code":"content_policy_violation","message":"blocked\\reason\nCookie=session-cookie","param":"p\\1\nCookie=param-cookie"}}""",
            ),
        )
        assertEquals(
            null,
            ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"other","code":"content_policy_violation"}""")).toFailureDiagnostic(),
        )
        val blocked = requireNotNull(
            otherEvent.moderationFailureOrNull(
                httpStatus = 200,
                requestId = "req_transport",
                responseId = "resp_transport",
            ),
        )
        val blockedDiag = requireNotNull(blocked.failureDiagnostic)
        assertEquals("resp_event", blockedDiag.responseId)
        assertEquals("req_transport", blockedDiag.requestId)
        assertEquals(200, blockedDiag.httpStatus)
        assertEquals(null, blockedDiag.errorType)
        assertEquals("blocked\\reason\nCookie=[redacted]", blockedDiag.errorMessage)
        assertEquals("p\\1\nCookie=[redacted]", blockedDiag.errorParam)

        val streamErrModeration = requireNotNull(
            ResponsesStreamEvent.Error(
                error = ResponseError(code = "content_policy_violation", param = "x\nCookie=s"),
                status = 403,
                responseId = "resp_err",
            ).moderationFailureOrNull(httpStatus = 200, requestId = "req_transport", responseId = "resp_transport"),
        )
        assertEquals(403, streamErrModeration.failureDiagnostic?.httpStatus)
        assertEquals("resp_err", streamErrModeration.failureDiagnostic?.responseId)

        // rawCauseSummary stores redacted raw text so each render site escapes exactly once.
        val rawCause = IOException("bad\\path\nCookie=cause-cookie\n\u0000Bearer cause-tok")
        val rawSummary = OpenAiDiagnosticText().rawCauseSummary(rawCause)
        assertEquals("java.io.IOException: bad\\path\nCookie=[redacted]\n\u0000Bearer [redacted]", rawSummary)
        val rawDiag = OpenAiFailureDiagnostic(
            termination = OpenAiFailureTermination.TransportError,
            errorMessage = rawSummary,
            requestId = "req_raw",
        )
        assertTrue(rawDiag.toString().contains("errorMessage=java.io.IOException: bad\\\\path\\u000aCookie=[redacted]\\u000a\\u0000Bearer [redacted]"))
        assertFalse(rawDiag.toString().contains("""\\u000a"""))
        val attemptStr = OpenAiAttemptResult(
            stage = OpenAiAttemptStage.Send,
            outcome = OpenAiCallOutcome.TransportError,
            status = null,
            errorCode = null,
            errorType = null,
            errorParam = null,
            requestId = "req_raw",
            oaiRequestId = null,
            cfRay = null,
            usage = null,
            errorMessage = rawSummary,
        ).toString()
        assertTrue(attemptStr.contains("errorMessage=java.io.IOException: bad\\\\path\\u000aCookie=[redacted]\\u000a\\u0000Bearer [redacted]"))
        assertFalse(attemptStr.contains("""\\u000a"""))
        val formattedRaw = formatOpenAiFailureDiagnostic(rawDiag)
        assertTrue(formattedRaw.contains("message=java.io.IOException: bad\\\\path\\u000aCookie=[redacted]\\u000a\\u0000Bearer [redacted];"))
        assertTrue(formattedRaw.contains("request ID=req_raw;"))

        class TestCarrier(
            message: String?,
            override val failureDiagnostic: OpenAiFailureDiagnostic?,
            override val retries: Int? = null,
            override val operationId: Long? = null,
            cause: Throwable? = null,
        ) : IllegalStateException(message, cause), OpenAiFailureDiagnosticCarrier

        class TestSelfFormatted(
            message: String?,
            override val failureDiagnostic: OpenAiFailureDiagnostic?,
            override val includesCauseSummary: Boolean = false,
            override val retries: Int? = null,
            override val operationId: Long? = null,
            cause: Throwable? = null,
        ) : IllegalStateException(message, cause), OpenAiSelfFormattedFailure

        // Self-formatted frame preserves escaped Cookie=[redacted] without AuthValue swallowing trailing fields,
        // does not double-escape, and still redacts an explicit bearerToken.
        val formattedParamDiag = OpenAiFailureDiagnostic(
            termination = OpenAiFailureTermination.ResponseFailed,
            errorParam = "field\\tail\nCookie=param-cookie",
            errorMessage = "tok-explicit",
            requestId = "req_keep",
            responseId = "resp_keep",
        )
        val selfWithParam = TestSelfFormatted(
            message = "Responses request failed: ${formatOpenAiFailureDiagnostic(formattedParamDiag)}",
            failureDiagnostic = formattedParamDiag,
            includesCauseSummary = true,
            cause = IOException("should-not-repeat"),
        )
        val selfSummary = openAiFailureSummary(selfWithParam, bearerToken = "tok-explicit")
        assertTrue(selfSummary.contains("param=field\\\\tail\\u000aCookie=[redacted]; request ID=req_keep; response ID=resp_keep;"))
        assertFalse(selfSummary.contains("tok-explicit"))
        assertFalse(selfSummary.contains("""\\u000a"""))
        assertFalse(selfSummary.contains("should-not-repeat"))

        // Self-formatted frame with null failureDiagnostic does not suppress nested carrier diagnostics when includesCauseSummary=false.
        val innerDiag = OpenAiFailureDiagnostic(OpenAiFailureTermination.ResponseIncomplete, incompleteReason = "inner_reason")
        val selfNoDiag = TestSelfFormatted("outer self", failureDiagnostic = null, includesCauseSummary = false, cause = TestCarrier("inner", innerDiag))
        assertTrue(openAiFailureSummary(selfNoDiag).contains("incomplete reason=inner_reason;"))

        // Self-formatted frame with null message emits its diagnostic block and keeps descending.
        val selfNullMsg = TestSelfFormatted(
            message = null,
            failureDiagnostic = innerDiag,
            includesCauseSummary = true,
            cause = IOException("tail-cause"),
        )
        val selfNullMsgSummary = openAiFailureSummary(selfNullMsg)
        assertTrue(selfNullMsgSummary.contains("incomplete reason=inner_reason;"))
        assertTrue(selfNullMsgSummary.contains("tail-cause"))

        // Nested carrier chains emit only the outermost diagnostic block and retain underlying non-diagnostic cause.
        val outerDiag = OpenAiFailureDiagnostic(OpenAiFailureTermination.ResponseFailed, errorCode = "outer_code")
        val innerEmbeddedDiag = OpenAiFailureDiagnostic(OpenAiFailureTermination.ResponseFailed, errorCode = "inner_code")
        val carrierChain = TestCarrier(
            "outer",
            outerDiag,
            cause = IllegalStateException("wrapper\\n\nline", TestCarrier("inner", innerEmbeddedDiag, cause = IOException("root-io"))),
        )
        val carrierChainSummary = openAiFailureSummary(carrierChain)
        assertTrue(carrierChainSummary.contains("code=outer_code;"))
        assertFalse(carrierChainSummary.contains("inner_code"))
        assertTrue(carrierChainSummary.contains("wrapper\\\\n\\u000aline"))
        assertTrue(carrierChainSummary.contains("root-io"))
        assertFalse(openAiFailureSummary(carrierChain, includeDiagnostics = false).contains("outer_code"))

        val selfNestedChain = TestCarrier(
            "outer",
            outerDiag,
            cause = IllegalStateException(
                "wrapper",
                TestSelfFormatted("embedded code=inner_code;", innerEmbeddedDiag, includesCauseSummary = false, cause = IOException("root-io")),
            ),
        )
        val selfNestedSummary = openAiFailureSummary(selfNestedChain)
        assertTrue(selfNestedSummary.contains("code=outer_code;"))
        assertFalse(selfNestedSummary.contains("inner_code"))
        assertTrue(selfNestedSummary.contains("root-io"))

        val noDiagSelfNested = openAiFailureSummary(selfNestedChain, includeDiagnostics = false)
        assertFalse(noDiagSelfNested.contains("outer_code"))
        assertFalse(noDiagSelfNested.contains("inner_code"))
        assertTrue(noDiagSelfNested.contains("root-io"))

        // Cyclic cause chains terminate cleanly.
        val cycleA = IllegalStateException("a")
        val cycleB = IllegalStateException("b", cycleA)
        cycleA.initCause(cycleB)
        val cycleSummary = openAiFailureSummary(cycleA)
        assertTrue(cycleSummary.contains("a") && cycleSummary.contains("b"))
    }
}
