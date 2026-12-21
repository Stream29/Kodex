package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.IncompleteDetails
import io.github.stream29.kodex.openai.IncompleteResponse
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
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
    test("upstream deadlines are transient but quota, spend and policy refusals are terminal") {
        fun reason(code: String) = checkNotNull(
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code))).toFailureDiagnostic()?.reason,
        )
        val deadline = reason("Outbound.DeadlineExceeded")
        assertEquals(OpenAiFailureReason.ServerError, deadline)
        assertTrue(deadline.isRetryableProtocolReason())
        for (code in listOf("usage_limit_reached", "insufficient_quota", "spend_limit_reached", "content_policy_violation")) {
            assertFalse(reason(code).isRetryableProtocolReason(), code)
        }
    }

    test("only explicit moderation markers and codes are blocked") {
        fun metadata(json: String) = ResponsesStreamEvent.Metadata(metadata = Json.parseToJsonElement(json).jsonObject)
        assertTrue(metadata("""{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":true,"cyber_trusted_access":false}]}}}}""").explicitModerationReason() != null)
        assertFalse(metadata("""{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"cyber_trusted_access":false}]}}}}""").explicitModerationReason() != null)
        assertFalse(metadata("""{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":"true"}]}}}}""").explicitModerationReason() != null)
        assertFalse(metadata("""{"unrelated":{"is_blocked":true}}""").explicitModerationReason() != null)
        assertTrue(metadata("""{"openai_chatgpt_moderation_metadata":{"response":{"other_policy":{"outputs":[{"is_blocked":true}]}}}}""").explicitModerationReason() != null)
        assertFalse(metadata("""{"openai_chatgpt_moderation_metadata":{"prompt":{"other_policy":{"is_blocked":true}}}}""").explicitModerationReason() != null)
        assertTrue(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "content_policy_violation"))).explicitModerationReason() != null)
        assertEquals(
            OpenAiFailureReason.MisalignmentPolicyViolation,
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "misalignment_policy_violation"))).explicitModerationReason(),
        )
        assertEquals(
            OpenAiFailureReason.CyberSecurityBlocked,
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "cyber_policy"))).explicitModerationReason(),
        )
        assertEquals(
            OpenAiFailureReason.BioPolicyBlocked,
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "bio_policy"))).explicitModerationReason(),
        )
        assertEquals(
            null,
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "inference_hook_denied"))).explicitModerationReason(),
        )
        assertEquals(
            null,
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "model_not_found"))).explicitModerationReason(),
        )
        assertEquals(
            null,
            ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "api_key_spend_limit_exceeded"))).explicitModerationReason(),
        )
        assertFalse(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(message = "blocked"))).explicitModerationReason() != null)
        assertTrue(ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"error","code":"content_policy_violation"}""")).explicitModerationReason() != null)
        assertTrue(ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"error","error":{"code":"content_policy_violation"}}""")).explicitModerationReason() != null)
        assertEquals(
            OpenAiFailureReason.MisalignmentPolicyViolation,
            ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"error","error":{"code":"misalignment_policy_violation"}}""")).explicitModerationReason(),
        )
        assertFalse(ResponsesStreamEvent.Other(Json.parseToJsonElement("""{"type":"other","code":"content_policy_violation"}""")).explicitModerationReason() != null)
    }

    test("blocked compaction stops without retries and does not expose echoed text") {
        var attempts = 0
        val error = assertFailsWith<OpenAiModerationBlockedException> {
            retryOpenAiStreamingTransport(OpenAiClientRetryConfig(maxRetries = 3)) {
                attempts++
                flowOf(
                    RemoteCompactionStreamEvent.ResponseEvent(
                        ResponsesStreamEvent.Failed(FailedResponse(ResponseError(
                            code = "content_policy_violation",
                            message = "Authorization: Bearer secret; private prompt",
                        ))),
                    ),
                ).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(1, attempts)
        assertFalse(error.message.orEmpty().contains("secret"))
        assertFalse(error.message.orEmpty().contains("private prompt"))
    }

    test("explicit metadata block stops compaction") {
        val metadata = Json.parseToJsonElement(
            """{"openai_chatgpt_moderation_metadata":{"prompt":{"cyber_security":{"outputs":[{"is_blocked":true}]}}}}""",
        ).jsonObject
        assertFailsWith<OpenAiModerationBlockedException> {
            flowOf(
                RemoteCompactionStreamEvent.ResponseEvent(ResponsesStreamEvent.Metadata(metadata = metadata)),
            ).collectRemoteCompactionV2Response()
        }
    }

    test("diagnostic projection retains supplied fields alongside fixed meanings") {
        val samples = mapOf(
            "Bearer access-token" to "Bearer [redacted]",
            "Cookie=session-cookie" to "Cookie=[redacted]",
            "encrypted-turn-state" to "encrypted-turn-state",
            "complete private prompt" to "complete private prompt",
            "private prompt" to "private prompt",
            "access-token" to "access-token",
        )
        for ((echo, expected) in samples) {
            val event = ResponsesStreamEvent.Failed(
                FailedResponse(ResponseError(message = echo, code = echo, type = echo), id = "resp_fixture"),
            )
            val diagnostic = requireNotNull(event.toFailureDiagnostic())
            assertEquals(OpenAiFailureTermination.ResponseFailed, diagnostic.termination)
            assertEquals(null, diagnostic.reason)
            assertEquals(expected, diagnostic.errorCode)
            assertEquals(expected, diagnostic.errorType)
            assertEquals(expected, diagnostic.errorMessage)
            assertTrue(diagnostic.toString().contains(expected))
            val incomplete = ResponsesStreamEvent.Incomplete(
                IncompleteResponse(IncompleteDetails(echo), id = "resp_incomplete"),
            )
            assertEquals(null, incomplete.toFailureDiagnostic()?.reason)
            assertEquals(expected, incomplete.toFailureDiagnostic()?.incompleteReason)
            assertEquals("resp_incomplete", incomplete.toFailureDiagnostic()?.responseId)
            assertFalse(OpenAiResponseStreamIncompleteException(IncompleteDetails(echo)).message.orEmpty().contains(echo))
        }
        val safe = ResponsesStreamEvent.Failed(
            FailedResponse(ResponseError(code = "context_length_exceeded", message = samples.keys.first())),
        ).toFailureDiagnostic()
        assertEquals(OpenAiFailureReason.ContextLengthExceeded, safe?.reason)
        assertEquals(
            OpenAiFailureReason.MaxOutputTokens,
            ResponsesStreamEvent.Incomplete(IncompleteResponse(IncompleteDetails("max_output_tokens")))
                .toFailureDiagnostic()?.reason,
        )
        assertEquals(null, ResponsesStreamEvent.Failed(FailedResponse()).toFailureDiagnostic()?.reason)
    }

    test("HTTP reasons require exact structured string values") {
        assertEquals(
            OpenAiFailureReason.RateLimitExceeded,
            """{"error":{"code":"rate_limit_exceeded","message":"Bearer secret"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.ContentPolicyViolation,
            """{"error":{"code":"server_error","type":"content_policy_violation"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.InvalidEncryptedContent,
            """{"error":{"type":"invalid_request_error","code":"invalid_encrypted_content","message":"Encrypted content could not be verified."}}"""
                .httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.SpendLimitExceeded,
            """{"error":{"type":"insufficient_quota","code":"api_key_spend_limit_exceeded"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.SpendLimitExceeded,
            """{"error":{"type":"usage_limit_reached","code":"spend_limit_reached"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            """{"error":{"code":"credit_balance_exhausted"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            """{"error":{"code":"usage_not_included"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.FlexUnavailable,
            """{"error":{"code":"flex_unavailable"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.InferenceHookDenied,
            """{"error":{"code":"inference_hook_denied"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.ModelNotFound,
            """{"error":{"type":"invalid_request_error","code":"model_not_found"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.ServerOverloaded,
            """{"error":{"code":"server_is_overloaded"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.PolicyCapacityUnavailable,
            """{"error":{"code":"policy_capacity_unavailable"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.RateLimitExceeded,
            """{"error":{"code":"slow_down"}}""".httpFailureDiagnostic().reason,
        )
        for (body in listOf(
            """{"error":{"code":"rate_limit_exceeded private prompt"}}""",
            """{"error":{"code":true}}""",
            """{"other":{"code":"content_policy_violation"}}""",
            "{\"error\":{\"code\":\"content_policy_violation\"",
            """{"error":{"message":"content_policy_violation"}}""",
        )) {
            assertEquals(null, body.httpFailureDiagnostic().reason)
        }
    }

    test("upstream_error maps to ServerError only from structured code or type") {
        val full = """{"error":{"code":"upstream_error","type":"upstream_error","message":"upstream_error"}}"""
            .httpFailureDiagnostic()
        assertEquals(OpenAiFailureReason.ServerError, full.reason)
        assertEquals("upstream_error", full.errorCode)
        assertEquals("upstream_error", full.errorType)
        assertEquals("upstream_error", full.errorMessage)
        assertTrue(requireNotNull(full.reason).isRetryableProtocolReason())

        val codeOnly = """{"error":{"code":"upstream_error","message":"gateway failed"}}""".httpFailureDiagnostic()
        assertEquals(OpenAiFailureReason.ServerError, codeOnly.reason)
        assertEquals("upstream_error", codeOnly.errorCode)
        assertEquals(null, codeOnly.errorType)

        val typeOnly = """{"error":{"type":"upstream_error","message":"gateway failed"}}""".httpFailureDiagnostic()
        assertEquals(OpenAiFailureReason.ServerError, typeOnly.reason)
        assertEquals(null, typeOnly.errorCode)
        assertEquals("upstream_error", typeOnly.errorType)

        assertEquals(
            OpenAiFailureReason.ServerError,
            ResponsesStreamEvent.Failed(
                FailedResponse(ResponseError(code = "upstream_error", type = "upstream_error", message = "upstream_error")),
            ).toFailureDiagnostic()?.reason,
        )

        for (body in listOf(
            """{"error":{"message":"upstream_error"}}""",
            """{"error":{"message":"proxy returned upstream_error"}}""",
            """{"error":{"code":"upstream_error detail"}}""",
            """{"error":{"type":true}}""",
            "upstream_error",
        )) {
            assertEquals(null, body.httpFailureDiagnostic().reason, body)
        }
        assertEquals(
            OpenAiFailureReason.InvalidRequest,
            """{"error":{"code":"invalid_request_error","message":"upstream_error"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.ContentPolicyViolation,
            """{"error":{"code":"upstream_error","type":"content_policy_violation"}}""".httpFailureDiagnostic().reason,
        )
        assertEquals(
            OpenAiFailureReason.InsufficientQuota,
            """{"error":{"code":"upstream_error","type":"insufficient_quota"}}""".httpFailureDiagnostic().reason,
        )
    }

    test("terminal stream failures stop remote compaction without retries while capacity errors retry") {
        val terminalCodes = listOf(
            "api_key_spend_limit_exceeded" to OpenAiFailureReason.SpendLimitExceeded,
            "inference_hook_denied" to OpenAiFailureReason.InferenceHookDenied,
            "model_not_found" to OpenAiFailureReason.ModelNotFound,
            "flex_unavailable" to OpenAiFailureReason.FlexUnavailable,
            "credit_balance_exhausted" to OpenAiFailureReason.InsufficientQuota,
        )
        for ((code, expectedReason) in terminalCodes) {
            var attempts = 0
            val failure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
                retryOpenAiStreamingTransportWithBudget(
                    OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1),
                ) { budget ->
                    attempts++
                    val event = ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code)))
                    budget.recordFailure(event.toFailureDiagnostic())
                    flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
                }
            }
            assertEquals(1, attempts, "Expected no retries for terminal compaction error $code")
            assertEquals(expectedReason, failure.failureDiagnostic?.reason)
        }

        for (code in listOf("server_is_overloaded", "policy_capacity_unavailable", "slow_down")) {
            var attempts = 0
            assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
                retryOpenAiStreamingTransportWithBudget(
                    OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1),
                ) { budget ->
                    attempts++
                    val event = ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code)))
                    budget.recordFailure(event.toFailureDiagnostic())
                    flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
                }
            }
            assertEquals(2, attempts, "Expected retry for transient compaction error $code")
        }
    }

    test("last compaction failure retains its category and retry count") {
        var attempts = 0
        val failure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            retryOpenAiStreamingTransportWithBudget(
                OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1),
            ) { budget ->
                attempts++
                budget.recordRequestId("req_$attempts")
                budget.recordResponseId("resp_$attempts")
                val event = ResponsesStreamEvent.Failed(
                    FailedResponse(ResponseError(code = if (attempts == 1) "server_error" else "context_length_exceeded")),
                )
                budget.recordFailure(event.toFailureDiagnostic())
                flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(2, attempts)
        assertEquals(1, failure.retries)
        assertEquals(OpenAiFailureReason.ContextLengthExceeded, failure.failureDiagnostic?.reason)
        assertEquals(OpenAiFailureTermination.ResponseFailed, failure.failureDiagnostic?.termination)
        assertEquals("req_2", failure.failureDiagnostic?.requestId)
        assertEquals("resp_2", failure.failureDiagnostic?.responseId)
        assertTrue(failure.operationId != null)
    }

    test("codex-rs terminal provider error codes are terminal non-retryable and stop remote compaction without retries") {
        val newlyMappedTerminalCodes = listOf(
            "invalid_access_program" to OpenAiFailureReason.InvalidRequest,
            "unsupported_access_program" to OpenAiFailureReason.InvalidRequest,
            "budget_reached" to OpenAiFailureReason.SpendLimitExceeded,
            "audio_too_large" to OpenAiFailureReason.InvalidRequest,
            "audio_too_short" to OpenAiFailureReason.InvalidRequest,
            "invalid_audio" to OpenAiFailureReason.InvalidRequest,
            "invalid_audio_data" to OpenAiFailureReason.InvalidRequest,
            "invalid_audio_format" to OpenAiFailureReason.InvalidRequest,
            "missing_audio_sample_rate" to OpenAiFailureReason.InvalidRequest,
        )
        for ((code, expectedReason) in newlyMappedTerminalCodes) {
            val streamDiagnostic = ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code)))
                .toFailureDiagnostic()
            assertEquals(expectedReason, streamDiagnostic?.reason, code)
            assertEquals(expectedReason, """{"error":{"code":"$code"}}""".httpFailureDiagnostic().reason, code)
            assertTrue(expectedReason.isTerminalNonRetryable(), code)
            assertFalse(expectedReason.isRetryableProtocolReason(), code)

            var attempts = 0
            val failure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
                retryOpenAiStreamingTransportWithBudget(
                    OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1),
                ) { budget ->
                    attempts++
                    val event = ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code)))
                    budget.recordFailure(event.toFailureDiagnostic())
                    flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
                }
            }
            assertEquals(1, attempts, "Expected no retries for terminal compaction error $code")
            assertEquals(expectedReason, failure.failureDiagnostic?.reason, code)
        }
    }

    test("failed stream diagnostics fall back to incomplete details reason and keep Outbound.EmptyResponse unmapped") {
        val contentFilterFailed = ResponsesStreamEvent.Failed(
            FailedResponse(incompleteDetails = IncompleteDetails("content_filter")),
        ).toFailureDiagnostic()
        assertEquals(OpenAiFailureTermination.ResponseFailed, contentFilterFailed?.termination)
        assertEquals(OpenAiFailureReason.ContentFilter, contentFilterFailed?.reason)
        assertEquals("content_filter", contentFilterFailed?.incompleteReason)
        assertTrue(requireNotNull(contentFilterFailed?.reason).isTerminalNonRetryable())

        val maxTokensFailed = ResponsesStreamEvent.Failed(
            FailedResponse(incompleteDetails = IncompleteDetails("max_output_tokens")),
        ).toFailureDiagnostic()
        assertEquals(OpenAiFailureReason.MaxOutputTokens, maxTokensFailed?.reason)
        assertEquals("max_output_tokens", maxTokensFailed?.incompleteReason)
        assertTrue(requireNotNull(maxTokensFailed?.reason).isTerminalNonRetryable())

        val emptyWithContentFilter = ResponsesStreamEvent.Failed(
            FailedResponse(
                error = ResponseError(code = "Outbound.EmptyResponse"),
                incompleteDetails = IncompleteDetails("content_filter"),
            ),
        ).toFailureDiagnostic()
        assertEquals(OpenAiFailureReason.ContentFilter, emptyWithContentFilter?.reason)
        assertEquals("Outbound.EmptyResponse", emptyWithContentFilter?.errorCode)
        assertEquals("content_filter", emptyWithContentFilter?.incompleteReason)

        val emptyResponse = ResponsesStreamEvent.Failed(
            FailedResponse(
                error = ResponseError(
                    code = "Outbound.EmptyResponse",
                    message = "上游聊天响应缺少完整内容或明确终止。",
                ),
            ),
        ).toFailureDiagnostic()
        assertEquals(OpenAiFailureTermination.ResponseFailed, emptyResponse?.termination)
        assertEquals(null, emptyResponse?.reason)
        assertEquals("Outbound.EmptyResponse", emptyResponse?.errorCode)
        assertEquals("上游聊天响应缺少完整内容或明确终止。", emptyResponse?.errorMessage)

        var terminalAttempts = 0
        val terminalFailure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            retryOpenAiStreamingTransportWithBudget(
                OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1),
            ) { budget ->
                terminalAttempts++
                val event = ResponsesStreamEvent.Failed(
                    FailedResponse(
                        error = ResponseError(code = "Outbound.EmptyResponse"),
                        incompleteDetails = IncompleteDetails("content_filter"),
                    ),
                )
                budget.recordFailure(event.toFailureDiagnostic())
                flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(1, terminalAttempts)
        assertEquals(OpenAiFailureReason.ContentFilter, terminalFailure.failureDiagnostic?.reason)

        var retryableAttempts = 0
        assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            retryOpenAiStreamingTransportWithBudget(
                OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1),
            ) { budget ->
                retryableAttempts++
                val event = ResponsesStreamEvent.Failed(
                    FailedResponse(error = ResponseError(code = "Outbound.EmptyResponse")),
                )
                budget.recordFailure(event.toFailureDiagnostic())
                flowOf(RemoteCompactionStreamEvent.ResponseEvent(event)).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(2, retryableAttempts)
    }
}
