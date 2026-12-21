package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.IncompleteDetails
import io.github.stream29.kodex.openai.IncompleteResponse
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
    }

    test("compaction transport retry stops immediately on moderation or terminal failure, retries transient/unmapped errors, and preserves last diagnostic") {
        var moderationAttempts = 0
        val blocked = assertFailsWith<OpenAiModerationBlockedException> {
            retryOpenAiStreamingTransport(OpenAiClientRetryConfig(maxRetries = 3)) {
                moderationAttempts++
                flowOf(
                    RemoteCompactionStreamEvent.ResponseEvent(
                        ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "content_policy_violation", message = "Bearer secret"))),
                    ),
                ).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(1, moderationAttempts)
        assertFalse("secret" in blocked.message.orEmpty())

        assertFailsWith<OpenAiModerationBlockedException> {
            val md = Json.parseToJsonElement("""{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":true}]}}}}""").jsonObject
            flowOf(RemoteCompactionStreamEvent.ResponseEvent(ResponsesStreamEvent.Metadata(metadata = md))).collectRemoteCompactionV2Response()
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
                flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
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
                flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(2, emptyAttempts)
    }
}
