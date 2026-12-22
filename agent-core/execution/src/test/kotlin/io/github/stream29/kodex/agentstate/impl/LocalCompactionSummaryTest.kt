package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiStreamException
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val localCompactionSummaryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("readPlaintextCommitsForHandoff consumes only the active model window at the captured generation") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(101))
        val host = TestProviderHost(storage).also { it.acquire() }
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = CompactionPoint.Summary("existing summary")
        val native = CompactionPoint.Native(encryptedContent = "discard")
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary, Resume()))
        host.commit(host.currentFrontier(), listOf(native, Resume()))
        val atIndex = host.commit(host.currentFrontier(), listOf(Continuation.Invalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(native, after), readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex, resume = false)
        assertFailsWith<RevertClockMismatchException> { readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock) }
    }

    test("active window starting with Handoff does not backtrack into older Pruned checkpoints and projects with current agent identity") {
        val agentId = AgentId(3744)
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = agentId)
        val host = TestProviderHost(storage).also { it.acquire() }
        val oldUser = StableUserMessage(listOf(ContentItem.InputText("old pre-handoff message")))
        val oldProgress = IndexEvent.NoSteer.ProgressNote("old nested progress")
        val earlierPruned = CompactionPoint.Pruned(
            listOf(oldUser, oldProgress, CompactionPoint.Handoff(883L, 1)),
        )
        host.commit(host.currentFrontier(), listOf(earlierPruned, Resume()))

        val retainedProgress = IndexEvent.NoSteer.ProgressNote("handoff retained progress")
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained handoff user context")))
        val currentHandoff = CompactionPoint.Handoff(
            throughCommitIndex = 2000L,
            throughPartIndex = 0,
            retainedItems = listOf(retainedUser, retainedProgress),
        )
        host.commit(host.currentFrontier(), listOf(currentHandoff, Resume()))

        val followup = StableUserMessage(listOf(ContentItem.InputText("current window question")))
        val trailingProgress = IndexEvent.NoSteer.ProgressNote("trailing progress")
        val atIndex = host.commit(host.currentFrontier(), listOf(followup, trailingProgress))
        val frontier = host.currentFrontier()

        val activeCommits = readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock)
        assertEquals(listOf(currentHandoff, followup, trailingProgress), activeCommits)

        val projected = projectPlaintextHistoryForCompaction(activeCommits, storage.agentId, frontier.revertClock.value)
        val serialized = projected.toString()
        assertTrue("--agent 3744 --to 2000 --expected-epoch ${frontier.revertClock.value}" in serialized)
        assertTrue("Retained handoff user context" in serialized)
        assertTrue("current window question" in serialized)
        for (excluded in listOf(
            "old pre-handoff message",
            "old nested progress",
            "handoff retained progress",
            "trailing progress",
        )) {
            assertFalse(excluded in serialized, "Unexpected leak of '$excluded' in $serialized")
        }
    }

    test("nested Handoff and structured progress inside Pruned and Repaired project cleanly for Responses, DeepSeek, and suffix estimation") {
        val agentId = AgentId(3744)
        val keptUser = StableUserMessage(listOf(ContentItem.InputText("kept active user message")))
        val nestedProgress = IndexEvent.NoSteer.ProgressNote("nested progress note")
        val encryptedReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret-reasoning"))
        val nestedHandoff = CompactionPoint.Handoff(883L, 1)
        val pruned = CompactionPoint.Pruned(listOf(keptUser, nestedProgress, encryptedReasoning, nestedHandoff))
        val repaired = CompactionPoint.Repaired(listOf(nestedProgress, keptUser, nestedHandoff))

        for (checkpoint in listOf<AgentCommit>(pruned, repaired)) {
            val projected = projectPlaintextHistoryForCompaction(listOf(checkpoint), agentId, 3L)
            assertTrue(projected.none { it is ResponseItem.Reasoning })
            val serialized = projected.toString()
            assertTrue("kept active user message" in serialized)
            assertTrue("--agent 3744 --to 883 --expected-epoch 3" in serialized)
            for (excluded in listOf("nested progress note", "secret-reasoning")) {
                assertFalse(excluded in serialized, "Unexpected leak of '$excluded' in $serialized")
            }

            val deepSeekInput = projectDeepSeekHistory(
                listOf(checkpoint).withoutStructuredProgress().renderHandoffs(agentId, 3L),
                OpenAiModelId("deepseek-v4-pro"),
                summary = true,
            )
            val deepSeekSerialized = deepSeekInput.toString()
            assertTrue("kept active user message" in deepSeekSerialized)
            assertTrue("--agent 3744 --to 883 --expected-epoch 3" in deepSeekSerialized)
            assertFalse("nested progress note" in deepSeekSerialized)

            for (protocol in listOf(OpenAiResponsesProtocol.CodexApi, OpenAiResponsesProtocol.DeepSeekResponses)) {
                assertTrue(estimateResponsesSuffixTokens(listOf(checkpoint), protocol, agentId, 3L) > 0L)
                assertTrue(estimateResponsesSuffixTokens(listOf(checkpoint), protocol, agentId = null, revertClock = 0L) > 0L)
            }
        }
    }

    test("projectPlaintextHistoryForCompaction keeps ACP tools and summary compactions while stripping encrypted blobs and progress notes") {
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained requirement")))
        val summaryCompaction = CompactionPoint.Summary(summary = "Completed S1 migration", retainedItems = listOf(retainedUser))
        val acpToolCall = StableAcpToolCall(
            toolCallId = "secret-acp-id", title = "Read build.gradle.kts", kind = "read", status = "completed", summary = "Loaded project modules",
            rawInput = buildJsonObject { put("secret_raw", "never-leak-input") },
            rawOutput = buildJsonObject { put("secret_out", "never-leak-output") },
        )
        val progressNote = IndexEvent.NoSteer.ProgressNote("Verify core test suite")
        val nativeRetained = StableUserMessage(listOf(ContentItem.InputText("Retained by native checkpoint")))
        val commits: List<AgentCommit> = listOf(
            summaryCompaction,
            CompactionPoint.Native(encryptedContent = "encrypted-compaction-blob", retainedItems = listOf(nativeRetained)),
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "encrypted-reasoning-blob")),
            Continuation.Invalid("private-cursor-invalidation"),
            Completed.Failure("private-observation"),
            acpToolCall,
            progressNote,
            AssistantMessage.Final(listOf(ContentItem.OutputText("All checks lined up."))),
        )
        val projected = projectPlaintextHistoryForCompaction(commits)
        assertTrue(projected.none { it is ResponseItem.Compaction || it is ResponseItem.Reasoning })
        val messages = projected.filterIsInstance<ResponseItem.Message>()
        val rendered = messages.joinToString("\n") { msg ->
            msg.content.joinToString("\n") { part ->
                when (part) {
                    is ContentItem.InputText -> part.text
                    is ContentItem.OutputText -> part.text
                    is ContentItem.InputImage -> "[image]"
                }
            }
        }
        for (expected in listOf(
            "Retained requirement", "Retained by native checkpoint", "[Context Summary]\nCompleted S1 migration",
            "[External Tool] Read build.gradle.kts (completed): Loaded project modules",
            "All checks lined up.",
        )) {
            assertTrue(expected in rendered, "Missing expected fragment: $expected")
        }
        val serialized = projected.toString()
        for (secret in listOf(
            "encrypted-compaction-blob", "encrypted-reasoning-blob", "secret-acp-id", "Verify core test suite",
            "never-leak-input", "never-leak-output", "private-cursor-invalidation", "private-observation",
        )) {
            assertFalse(secret in serialized, "Unexpected leak of $secret in $serialized")
        }
        assertTrue(messages.any { it.role == MessageRole.User && ContentItem.InputText("[Context Summary]\nCompleted S1 migration") in it.content })
    }

    test("requestLocalCompactionSummary preserves MissingTerminal and stream failure diagnostics without leaking across attempts") {
        val target = ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi)
        val model = OpenAiModelId("summary-model")
        val input = listOf(summaryUserItem("summarize this history"))

        // 1. Premature EOF after Created/InProgress + Metadata + partial output never accepts partial text and retains full diagnostics.
        val partialClient = ScriptedLocalSummaryClient { _, _, onHeaders ->
            onHeaders(OpenAiResponseHeaders(null, "req-eof-1", httpStatus = 200))
            emit(observed(ResponsesStreamEvent.Created(Response(id = "resp-eof-1", status = "queued"))))
            emit(observed(ResponsesStreamEvent.Metadata(responseId = "resp-eof-1")))
            emit(observed(ResponsesStreamEvent.InProgress(Response(id = "resp-eof-1", status = "in_progress"))))
            emit(observed(ResponsesStreamEvent.OutputTextDelta("item-1", 0L, 0L, "half-summary")))
            emit(observed(ResponsesStreamEvent.OutputTextDone("item-1", 0L, 0L, "half-summary")))
        }
        val eofFailure = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(partialClient, target, model, input, maxTransientRetries = 1, clock = OracleClock, retryDelay = {})
        }
        assertEquals(1, partialClient.attempts)
        assertEquals(OpenAiFailureTermination.MissingTerminal, eofFailure.failureDiagnostic.termination)
        assertNull(eofFailure.failureDiagnostic.reason)
        assertEquals(200, eofFailure.failureDiagnostic.httpStatus)
        assertEquals("req-eof-1", eofFailure.failureDiagnostic.requestId)
        assertEquals("resp-eof-1", eofFailure.failureDiagnostic.responseId)
        assertEquals("in_progress", eofFailure.lastResponseStatus)
        assertTrue(eofFailure.observedOutput)
        assertFalse(eofFailure.isTransientRetryable)
        assertEquals(0, eofFailure.retries)
        val eofMessage = eofFailure.message.orEmpty()
        assertTrue("req-eof-1" in eofMessage && "resp-eof-1" in eofMessage && "in_progress" in eofMessage && "observedOutput=true" in eofMessage && "retries=0" in eofMessage)

        // 2. In-stream ServerError retains structured fields, fills missing headers/responseId, and records retries.
        val serverErrClient = ScriptedLocalSummaryClient { _, _, onHeaders ->
            onHeaders(OpenAiResponseHeaders(null, "req-srv-1", httpStatus = 200))
            emit(observed(ResponsesStreamEvent.Metadata(responseId = "resp-srv-1")))
            emit(observed(ResponsesStreamEvent.InProgress(Response(id = "", status = "in_progress"))))
            emit(observed(ResponsesStreamEvent.Failed(FailedResponse(
                error = ResponseError(message = "upstream deadline", code = "Outbound.DeadlineExceeded", type = "server_error"),
            ))))
        }
        val srvFailure = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(serverErrClient, target, model, input, maxTransientRetries = 0, clock = OracleClock, retryDelay = {})
        }
        assertEquals(OpenAiFailureTermination.ResponseFailed, srvFailure.failureDiagnostic.termination)
        assertEquals(OpenAiFailureReason.ServerError, srvFailure.failureDiagnostic.reason)
        assertEquals(200, srvFailure.failureDiagnostic.httpStatus)
        assertEquals("req-srv-1", srvFailure.failureDiagnostic.requestId)
        assertEquals("resp-srv-1", srvFailure.failureDiagnostic.responseId)
        assertEquals("Outbound.DeadlineExceeded", srvFailure.failureDiagnostic.errorCode)
        assertEquals("upstream deadline", srvFailure.failureDiagnostic.errorMessage)
        assertEquals("in_progress", srvFailure.lastResponseStatus)
        assertFalse(srvFailure.observedOutput)
        assertEquals(0, srvFailure.retries)

        // 3. Retry failure uses only the second attempt's fresh observation state (no stale ID/status leakage).
        val isolatedDelays = mutableListOf<Long>()
        val isolatedClient = ScriptedLocalSummaryClient { attempt, _, onHeaders ->
            if (attempt == 1) {
                onHeaders(OpenAiResponseHeaders(null, "req-stale-1", httpStatus = 200, retryAfter = OpenAiRetryAfter.Delay(4.seconds)))
                emit(observed(ResponsesStreamEvent.Created(Response(id = "resp-stale-1", status = "in_progress"))))
            }
            // Attempt 2: no headers, no events -> pure empty MissingTerminal
        }
        val isolatedFailure = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(
                isolatedClient, target, model, input,
                maxTransientRetries = 1,
                clock = OracleClock,
                retryDelay = { isolatedDelays += it },
            )
        }
        assertEquals(2, isolatedClient.attempts)
        assertEquals(listOf(4_000L), isolatedDelays)
        assertEquals(OpenAiFailureTermination.MissingTerminal, isolatedFailure.failureDiagnostic.termination)
        assertNull(isolatedFailure.failureDiagnostic.httpStatus)
        assertNull(isolatedFailure.failureDiagnostic.requestId)
        assertNull(isolatedFailure.failureDiagnostic.responseId)
        assertNull(isolatedFailure.lastResponseStatus)
        assertFalse(isolatedFailure.observedOutput)
        assertEquals(1, isolatedFailure.retries)
    }

    test("requestLocalCompactionSummary retry truth table permits retry only for zero-output pure MissingTerminal or transient non-4xx ServerError") {
        val target = ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi)
        val model = OpenAiModelId("summary-model")
        val input = listOf(summaryUserItem("truth table input"))

        assertFailsWith<IllegalArgumentException> {
            requestLocalCompactionSummary(OfflineModelClient, target, model, input, maxTransientRetries = -1)
        }

        data class RetryCase(
            val label: String,
            val retryable: Boolean,
            val expectedFailureClass: kotlin.reflect.KClass<out Throwable> = LocalSummaryFailure::class,
            val expectedDelayMs: Long? = null,
            val firstAttempt: suspend FlowCollector<ObservedResponseEvent>.(suspend (OpenAiResponseHeaders) -> Unit) -> Unit,
        )

        val moderationMetadata = ResponsesStreamEvent.Metadata(
            responseId = "resp-mod",
            metadata = buildJsonObject {
                put("openai_chatgpt_moderation_metadata", buildJsonObject {
                    put("response", buildJsonObject {
                        put("cyber_security", buildJsonObject {
                            put("outputs", buildJsonArray {
                                add(buildJsonObject { put("is_blocked", true) })
                            })
                        })
                    })
                })
            },
        )
        val otherModeration = ResponsesStreamEvent.Other(
            buildJsonObject {
                put("type", "error")
                put("code", "content_policy_violation")
                put("message", "blocked")
            },
        )

        val retryableCases = listOf(
            RetryCase("empty-missing-terminal", retryable = true) { onHeaders ->
                onHeaders(OpenAiResponseHeaders(null, "req-1", httpStatus = 200))
            },
            RetryCase("created-in-progress-missing-terminal", retryable = true) { onHeaders ->
                onHeaders(OpenAiResponseHeaders(null, "req-2", httpStatus = 200))
                emit(observed(ResponsesStreamEvent.Created(Response(id = "resp-2", status = "queued"))))
                emit(observed(ResponsesStreamEvent.InProgress(Response(id = "resp-2", status = "in_progress"))))
            },
            RetryCase("failed-server-error-with-retry-after-until", retryable = true, expectedDelayMs = 6_000L) { onHeaders ->
                onHeaders(OpenAiResponseHeaders(null, "req-3", httpStatus = 200, retryAfter = OpenAiRetryAfter.Until(OracleClock.now() + 6.seconds)))
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error", message = "transient")))))
            },
            RetryCase("failed-deadline-exceeded", retryable = true) { onHeaders ->
                onHeaders(OpenAiResponseHeaders(null, "req-4", httpStatus = 200))
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "Outbound.DeadlineExceeded", message = "deadline")))))
            },
            RetryCase("error-http-503-server-error", retryable = true) { _ ->
                emit(observed(ResponsesStreamEvent.Error(ResponseError(code = "upstream_error", message = "503"), status = 503)))
            },
            RetryCase("error-null-status-server-error", retryable = true) { _ ->
                emit(observed(ResponsesStreamEvent.Error(ResponseError(code = "server_error", message = "stream err"), status = null)))
            },
        )

        val nonRetryableCases = listOf(
            RetryCase("missing-terminal-with-reason", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Created(Response(
                    id = "resp-r",
                    status = "failed",
                    error = ResponseError(code = "invalid_request_error", message = "bad"),
                ))))
            },
            RetryCase("server-error-400", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Error(ResponseError(code = "server_error", message = "bad"), status = 400)))
            },
            RetryCase("upstream-error-400", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Error(ResponseError(code = "upstream_error", message = "bad"), status = 400)))
            },
            RetryCase("incomplete-max-tokens", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Incomplete(IncompleteResponse(IncompleteDetails("max_output_tokens")))))
            },
            RetryCase("incomplete-with-server-error", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Incomplete(IncompleteResponse(error = ResponseError(code = "server_error")))))
            },
            RetryCase("moderation-metadata", retryable = false, expectedFailureClass = OpenAiModerationBlockedException::class) { _ ->
                emit(observed(moderationMetadata))
            },
            RetryCase("moderation-failed", retryable = false, expectedFailureClass = OpenAiModerationBlockedException::class) { _ ->
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "content_policy_violation")))))
            },
            RetryCase("moderation-other", retryable = false, expectedFailureClass = OpenAiModerationBlockedException::class) { _ ->
                emit(observed(otherModeration))
            },
            RetryCase("insufficient-quota", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "insufficient_quota")))))
            },
            RetryCase("spend-limit-exceeded", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Error(ResponseError(code = "spend_limit_reached"), status = 429)))
            },
            RetryCase("rate-limit-exceeded", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "rate_limit_exceeded")))))
            },
            RetryCase("server-overloaded", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_is_overloaded")))))
            },
            RetryCase("unknown-failed", retryable = false) { _ ->
                emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "unrecognized_code")))))
            },
            RetryCase("stream-corrupt", retryable = false, expectedFailureClass = OpenAiStreamException::class) { _ ->
                throw OpenAiStreamException(httpStatus = 200)
            },
            RetryCase("output-unaligned", retryable = false, expectedFailureClass = IllegalStateException::class) { _ ->
                emit(ObservedResponseEvent(summaryCompleted("recovered"), ObservedResponseCompletion(1.milliseconds, null, null), outputAligned = false))
            },
            RetryCase("non-summary-output", retryable = false, expectedFailureClass = IllegalStateException::class) { _ ->
                emit(observed(ResponsesStreamEvent.Completed(Response("resp-tool", output = listOf(testFunctionCall("scan", "c1"))))))
            },
            RetryCase("empty-summary", retryable = false, expectedFailureClass = IllegalArgumentException::class) { _ ->
                emit(observed(summaryCompleted("   ")))
            },
        )

        // Every output-bearing stream event + non-empty Created/InProgress disables retry for both EOF and ServerError.
        val outputEvents: List<Pair<String, ResponsesStreamEvent>> = listOf(
            "Created.output" to ResponsesStreamEvent.Created(Response("r", output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("x")))))),
            "InProgress.output" to ResponsesStreamEvent.InProgress(Response("r", output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("x")))))),
            "OutputItemAdded" to ResponsesStreamEvent.OutputItemAdded(0L, ResponseItem.Message(role = MessageRole.Assistant, content = emptyList())),
            "OutputItemDone" to ResponsesStreamEvent.OutputItemDone(0L, ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("x")))),
            "ContentPartAdded" to ResponsesStreamEvent.ContentPartAdded("i", 0L, 0L, ContentItem.OutputText("x")),
            "ContentPartDone" to ResponsesStreamEvent.ContentPartDone("i", 0L, 0L, ContentItem.OutputText("x")),
            "OutputTextDelta" to ResponsesStreamEvent.OutputTextDelta("i", 0L, 0L, "x"),
            "OutputTextDone" to ResponsesStreamEvent.OutputTextDone("i", 0L, 0L, "x"),
            "ReasoningTextDelta" to ResponsesStreamEvent.ReasoningTextDelta("r", 0L, "x", 0L),
            "ReasoningTextDone" to ResponsesStreamEvent.ReasoningTextDone("r", 0L, "x", 0L),
            "ReasoningSummaryTextDelta" to ResponsesStreamEvent.ReasoningSummaryTextDelta("r", 0L, "x", 0L),
            "ReasoningSummaryTextDone" to ResponsesStreamEvent.ReasoningSummaryTextDone("r", 0L, "x", 0L),
            "ReasoningSummaryPartAdded" to ResponsesStreamEvent.ReasoningSummaryPartAdded("r", 0L, 0L, ReasoningItemReasoningSummary.SummaryText("x")),
            "FunctionCallArgumentsDelta" to ResponsesStreamEvent.FunctionCallArgumentsDelta("f", "c", "{", 0L),
            "FunctionCallArgumentsDone" to ResponsesStreamEvent.FunctionCallArgumentsDone("f", "c", "{}", 0L),
            "ToolCallInputDelta" to ResponsesStreamEvent.ToolCallInputDelta("t", "c", "a", 0L),
            "ToolCallInputDone" to ResponsesStreamEvent.ToolCallInputDone("t", "c", "a", 0L),
            "WebSearchCallInProgress" to ResponsesStreamEvent.WebSearchCallInProgress("w", 0L),
            "WebSearchCallSearching" to ResponsesStreamEvent.WebSearchCallSearching("w", 0L),
            "WebSearchCallCompleted" to ResponsesStreamEvent.WebSearchCallCompleted("w", 0L),
        )
        val observedOutputCases = outputEvents.flatMap { (name, outputEvent) ->
            listOf(
                RetryCase("observed-$name-then-eof", retryable = false) { _ ->
                    emit(observed(outputEvent))
                },
                RetryCase("observed-$name-then-server-error", retryable = false) { _ ->
                    emit(observed(outputEvent))
                    emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error", message = "late")))))
                },
            )
        }

        for (case in retryableCases + nonRetryableCases + observedOutputCases) {
            for (maxRetries in listOf(0, 1)) {
                val delays = mutableListOf<Long>()
                val client = ScriptedLocalSummaryClient { attempt, _, onHeaders ->
                    if (attempt == 1) case.firstAttempt(this, onHeaders)
                    else emit(observed(summaryCompleted("retried-ok")))
                }
                val expectRetry = maxRetries > 0 && case.retryable
                if (expectRetry) {
                    val result = requestLocalCompactionSummary(
                        client, target, model, input,
                        maxTransientRetries = maxRetries,
                        clock = OracleClock,
                        retryDelay = { delays += it },
                    )
                    assertEquals("retried-ok", result, "${case.label}/max=$maxRetries")
                    assertEquals(2, client.attempts, "${case.label}/max=$maxRetries")
                    assertEquals(1, delays.size, "${case.label}/max=$maxRetries")
                    case.expectedDelayMs?.let { assertEquals(it, delays.single(), case.label) }
                } else {
                    val failure = assertFailsWith<Throwable>("${case.label}/max=$maxRetries") {
                        requestLocalCompactionSummary(
                            client, target, model, input,
                            maxTransientRetries = maxRetries,
                            clock = OracleClock,
                            retryDelay = { delays += it },
                        )
                    }
                    assertTrue(case.expectedFailureClass.isInstance(failure), "${case.label}/max=$maxRetries: got ${failure::class}")
                    assertEquals(1, client.attempts, "${case.label}/max=$maxRetries")
                    assertTrue(delays.isEmpty(), "${case.label}/max=$maxRetries")
                    if (failure is LocalSummaryFailure) {
                        assertEquals(0, failure.retries, "${case.label}/max=$maxRetries")
                    }
                }
            }
        }
    }

    test("requestLocalCompactionSummary shares one retry budget across all batches without recomputing finished batches or charging ContextLengthExceeded splits") {
        val target = ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi)
        val model = OpenAiModelId("summary-model")
        val groupItems = listOf(
            summaryUserItem("B0-" + "a".repeat(320)),
            summaryUserItem("B1-" + "b".repeat(320)),
            summaryUserItem("B2-" + "c".repeat(320)),
        )
        // Budget fits one original group (so initial pass has B = 3 batches) and fits all 3 short summaries in the merge pass.
        val singleGroupBudget = estimateLocalSummaryTokens(listOf(groupItems[0])) + 5L

        // 1. Batch 1 succeeds, batch 2 retries once (without recomputing batch 1), batch 3 hits ServerError with budget exhausted.
        val seenBatches = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        val client = ScriptedLocalSummaryClient { attempt, batchInput, _ ->
            seenBatches += summaryInputTag(batchInput)
            when (attempt) {
                1 -> emit(observed(summaryCompleted("s0")))
                2 -> Unit // pure MissingTerminal on B1 -> consumes the single shared retry
                3 -> emit(observed(summaryCompleted("s1")))
                4 -> emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error", message = "b2")))))
                else -> error("Budget exceeded: unexpected attempt $attempt")
            }
        }
        val exhausted = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(
                client, target, model, groupItems,
                budget = singleGroupBudget,
                maxTransientRetries = 1,
                clock = OracleClock,
                retryDelay = { delays += it },
            )
        }
        assertEquals(4, client.attempts) // B + maxTransientRetries = 3 + 1
        assertEquals(listOf("B0", "B1", "B1", "B2"), seenBatches)
        assertEquals(1, delays.size)
        assertEquals(1, exhausted.retries)
        assertEquals(OpenAiFailureReason.ServerError, exhausted.failureDiagnostic.reason)

        // 2. Shared budget also spans the outer merge pass: after batch 2 uses the 1 retry, merge pass cannot retry.
        val mergeSeen = mutableListOf<String>()
        val mergeClient = ScriptedLocalSummaryClient { attempt, batchInput, _ ->
            mergeSeen += summaryInputTag(batchInput)
            when (attempt) {
                1 -> emit(observed(summaryCompleted("s0")))
                2 -> Unit // B1 MissingTerminal -> consumes the single shared retry
                3 -> emit(observed(summaryCompleted("s1")))
                4 -> emit(observed(summaryCompleted("s2")))
                5 -> Unit // Merge pass MissingTerminal -> budget already 0, must fail immediately
                else -> error("Unexpected attempt $attempt")
            }
        }
        val mergeFailure = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(
                mergeClient, target, model, groupItems,
                budget = singleGroupBudget,
                maxTransientRetries = 1,
                clock = OracleClock,
                retryDelay = {},
            )
        }
        assertEquals(5, mergeClient.attempts) // 4 logical batches + 1 shared retry
        assertEquals(listOf("B0", "B1", "B1", "B2", "MERGE"), mergeSeen)
        assertEquals(1, mergeFailure.retries)

        // 3. ContextLengthExceeded bisect split does not consume the transient retry budget.
        val splitItems = listOf(
            summaryUserItem("S0-" + "x".repeat(260)),
            summaryUserItem("S1-" + "y".repeat(260)),
        )
        val splitDelays = mutableListOf<Long>()
        val splitSeen = mutableListOf<String>()
        val splitClient = ScriptedLocalSummaryClient { attempt, batchInput, _ ->
            splitSeen += summaryInputTag(batchInput)
            when (attempt) {
                1 -> emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "context_length_exceeded", message = "too big")))))
                2 -> Unit // pure MissingTerminal on split batch S0 -> still has full 1 retry available
                3 -> emit(observed(summaryCompleted("short0")))
                4 -> emit(observed(summaryCompleted("short1")))
                5 -> emit(observed(summaryCompleted("merged-ok")))
                else -> error("Unexpected attempt $attempt")
            }
        }
        val splitResult = requestLocalCompactionSummary(
            splitClient, target, model, splitItems,
            budget = null,
            maxTransientRetries = 1,
            clock = OracleClock,
            retryDelay = { splitDelays += it },
        )
        assertEquals("merged-ok", splitResult)
        assertEquals(5, splitClient.attempts)
        assertEquals(1, splitDelays.size)
        assertEquals(listOf("S0+S1", "S0", "S0", "S1", "MERGE"), splitSeen)
    }

    test("beforeAttempt guard aborts initial and post-backoff retry attempts without issuing the next request") {
        val target = ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi)
        val model = OpenAiModelId("summary-model")
        val input = listOf(summaryUserItem("guard input"))
        val guardFailures: List<() -> Exception> = listOf(
            { CancellationException("cancelled") },
            { TurnInvalidException("lease lost") },
            { TurnCancellingException("turn cancelling") },
            { RevertClockMismatchException(RevertClock(0), RevertClock(1)) },
            { MainTrackFrontierMismatchException(TurnClock(1), 1L, MainTrackFrontier(RevertClock(0), TurnClock(1), 2L)) },
        )

        for (factory in guardFailures) {
            val expectedClass = factory()::class

            // Abort before first attempt -> 0 requests sent.
            val initialClient = ScriptedLocalSummaryClient { _, _, _ -> error("must not invoke client") }
            val initialFailure = assertFailsWith<Exception> {
                requestLocalCompactionSummary(
                    initialClient, target, model, input,
                    maxTransientRetries = 1,
                    clock = OracleClock,
                    retryDelay = {},
                    beforeAttempt = { throw factory() },
                )
            }
            assertEquals(expectedClass, initialFailure::class)
            assertEquals(0, initialClient.attempts)

            // Abort after backoff before retry -> exactly 1 request sent, 1 delay, 2 guard calls, no 2nd request.
            var guardCalls = 0
            val delays = mutableListOf<Long>()
            val retryClient = ScriptedLocalSummaryClient { attempt, _, _ ->
                if (attempt == 1) Unit else error("must not send second attempt after guard failure")
            }
            val retryFailure = assertFailsWith<Exception> {
                requestLocalCompactionSummary(
                    retryClient, target, model, input,
                    maxTransientRetries = 1,
                    clock = OracleClock,
                    retryDelay = { delays += it },
                    beforeAttempt = {
                        guardCalls++
                        if (guardCalls == 2) throw factory()
                    },
                )
            }
            assertEquals(expectedClass, retryFailure::class)
            assertEquals(1, retryClient.attempts)
            assertEquals(1, delays.size)
            assertEquals(2, guardCalls)
        }
    }

    test("ResponsesLlmProvider grants 0 transient retries for Auto, 1 for Manual (including RemoteV2 fallback), and aborts retries on frontier or revert-clock drift") {
        val prefix = AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") }
        fun providerFor(
            client: OpenAiClient,
            mode: ResponsesCompactionMode,
            retryDelay: suspend (Long) -> Unit = {},
        ): ResponsesLlmProvider = testResponsesProvider(
            client = client,
            providerResolver = { id ->
                ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi), mode)
            },
            clock = OracleClock,
            retryDelay = retryDelay,
        )

        suspend fun openHost(storage: InMemoryKodexAgentStorage): ProviderHost {
            val delegate = TestProviderHost(storage).also { it.acquire() }
            return object : ProviderHost by delegate {
                override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })
            }
        }

        // A partial summary on the failure frame alone consumes the zero-output retry opportunity.
        val rejected = Response("final", status = "failed", error = ResponseError(code = "server_error"))
        for ((terminal, hasOutput, manualAttempts) in listOf(
            Triple(rejected, false, 2),
            Triple(rejected.copy(output = summaryCompleted("partial").response.output), true, 1),
            Triple(rejected.copy(outputText = "partial"), true, 1),
        )) {
            for (trigger in listOf(CompactionTrigger.Manual, CompactionTrigger.Auto)) {
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(606))
                storage.appendTestCommits(testUserMessage("history"))
                val client = ScriptedLocalSummaryClient { attempt, _, headers ->
                    headers(OpenAiResponseHeaders(null, "request-$attempt", httpStatus = 200))
                    emit(observed(ResponsesStreamEvent.Completed(terminal)))
                }
                val manual = trigger == CompactionTrigger.Manual
                val failure = assertFailsWith<LocalSummaryFailure> {
                    providerFor(client, ResponsesCompactionMode.LocalSummary()).compact(
                        openHost(storage), prefix, trigger,
                        if (manual) CompactionReason.UserRequested else CompactionReason.ContextLimit,
                        if (manual) CompactionPhase.StandaloneTurn else CompactionPhase.MidTurn,
                    )
                }
                val expectedAttempts = if (manual) manualAttempts else 1
                assertEquals(expectedAttempts, client.attempts)
                assertEquals(expectedAttempts - 1, failure.retries)
                assertEquals(hasOutput, failure.observedOutput)
                assertEquals("failed", failure.lastResponseStatus)
                assertEquals(OpenAiFailureReason.ServerError, failure.failureDiagnostic.reason)
                assertEquals("request-$expectedAttempts", failure.failureDiagnostic.requestId)
                assertEquals("final", failure.failureDiagnostic.responseId)
                assertTrue(storage.getCommitsIn(1L..storage.currentHead().headIndex).none { it.commit is CompactionPoint })
            }
        }

        // 1. Auto compaction uses maxTransientRetries = 0: pure MissingTerminal fails immediately without retrying.
        val autoStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(601))
        autoStorage.appendTestCommits(testUserMessage("auto history"))
        val autoClient = ScriptedLocalSummaryClient { attempt, _, _ ->
            if (attempt == 1) Unit else emit(observed(summaryCompleted("should-not-retry")))
        }
        val autoFailure = assertFailsWith<LocalSummaryFailure> {
            providerFor(autoClient, ResponsesCompactionMode.LocalSummary())
                .compact(openHost(autoStorage), prefix, CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionPhase.MidTurn)
        }
        assertEquals(1, autoClient.attempts)
        assertEquals(0, autoFailure.retries)

        // 2. Manual LocalSummary uses maxTransientRetries = 1 and commits the retried summary.
        val manualStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(602))
        manualStorage.appendTestCommits(testUserMessage("manual history"))
        val manualClient = ScriptedLocalSummaryClient { attempt, _, _ ->
            if (attempt == 1) Unit else emit(observed(summaryCompleted("manual-recovered")))
        }
        providerFor(manualClient, ResponsesCompactionMode.LocalSummary())
            .compact(openHost(manualStorage), prefix, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        assertEquals(2, manualClient.attempts)
        assertEquals(
            "manual-recovered",
            assertIs<CompactionPoint.Summary>(manualStorage.getCommitsIn(1L..manualStorage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>().single()).summary,
        )

        // 3. Manual RemoteV2 InvalidEncryptedContent fallback inherits Manual's maxTransientRetries = 1.
        val fallbackStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(603))
        fallbackStorage.appendTestCommits(CompactionPoint.Native(encryptedContent = "corrupt-blob"), Resume(), testUserMessage("after native"))
        val fallbackClient = ScriptedLocalSummaryClient(
            onRemoteV2 = {
                throw LocalSummaryFailure(OpenAiFailureDiagnostic(
                    termination = OpenAiFailureTermination.HttpError,
                    httpStatus = 400,
                    reason = OpenAiFailureReason.InvalidEncryptedContent,
                    errorCode = "invalid_encrypted_content",
                ))
            },
            onAttempt = { attempt, _, _ ->
                if (attempt == 1) emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error", message = "retry me")))))
                else emit(observed(summaryCompleted("fallback-recovered")))
            },
        )
        providerFor(fallbackClient, ResponsesCompactionMode.RemoteV2)
            .compact(openHost(fallbackStorage), prefix, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        assertEquals(2, fallbackClient.attempts)
        assertEquals(
            "fallback-recovered",
            assertIs<CompactionPoint.Summary>(fallbackStorage.getCommitsIn(1L..fallbackStorage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>().last()).summary,
        )

        // 4. Main-track frontier drift during backoff aborts beforeAttempt with MainTrackFrontierMismatchException and zero 2nd request.
        val driftStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(604))
        driftStorage.appendTestCommits(testUserMessage("drift history"))
        val driftHost = openHost(driftStorage)
        val driftClient = ScriptedLocalSummaryClient { attempt, _, _ ->
            if (attempt == 1) Unit else error("must not retry after frontier drift")
        }
        assertFailsWith<MainTrackFrontierMismatchException> {
            providerFor(driftClient, ResponsesCompactionMode.LocalSummary(), retryDelay = {
                driftStorage.appendTestCommits(testUserMessage("concurrent append"))
            }).compact(driftHost, prefix, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        assertEquals(1, driftClient.attempts)
        assertTrue(driftStorage.getCommitsIn(1L..driftStorage.currentHead().headIndex).none { it.commit is CompactionPoint })

        // 5. Revert-clock drift during backoff aborts beforeAttempt with RevertClockMismatchException and zero 2nd request.
        val revertStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(605))
        val targetIndex = revertStorage.appendTestCommits(testUserMessage("revert history"))
        val revertDelegate = TestProviderHost(revertStorage).also { it.acquire() }
        val revertHost = object : ProviderHost by revertDelegate {
            override suspend fun requireActiveTurn() = Unit
            override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })
        }
        val revertClient = ScriptedLocalSummaryClient { attempt, _, _ ->
            if (attempt == 1) Unit else error("must not retry after revert")
        }
        assertFailsWith<RevertClockMismatchException> {
            providerFor(revertClient, ResponsesCompactionMode.LocalSummary(), retryDelay = {
                val f = revertStorage.currentMainTrackFrontier()
                revertStorage.revertTo(f.revertClock, f.turnClock, targetIndex, resume = false)
            }).compact(revertHost, prefix, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        assertEquals(1, revertClient.attempts)
        assertTrue(revertStorage.getCommitsIn(1L..revertStorage.currentHead().headIndex).none { it.commit is CompactionPoint })
    }

    test("OpenAiRetryableStreamException wrapper follows retry truth table, preserves cause and diagnostics, and shares one batch budget") {
        val target = ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi)
        val model = OpenAiModelId("summary-model")
        val input = listOf(summaryUserItem("retryable wrapper truth table"))

        fun retryableError(
            status: Int?,
            reason: OpenAiFailureReason?,
            termination: OpenAiFailureTermination = OpenAiFailureTermination.HttpError,
            code: String? = null,
            message: String? = "wrapped failure",
            requestId: String? = "req-wrap",
            oaiRequestId: String? = "oai-wrap",
            cfRay: String? = "cf-wrap",
            retryAfter: OpenAiRetryAfter? = null,
        ): OpenAiRetryableStreamException = OpenAiRetryableStreamException(
            diagnostic = OpenAiFailureDiagnostic(
                termination = termination,
                reason = reason,
                httpStatus = status,
                requestId = requestId,
                oaiRequestId = oaiRequestId,
                cfRay = cfRay,
                errorCode = code,
                errorMessage = message,
            ),
            retryAfter = retryAfter,
        )

        data class WrapperCase(
            val label: String,
            val retryable: Boolean,
            val throwOnCreate: Boolean,
            val emitOutputBeforeThrow: Boolean = false,
            val expectedDelayMs: Long? = null,
            val exceptionFactory: () -> OpenAiRetryableStreamException,
        )

        val cases = listOf(
            WrapperCase("create-http-500-server-error", retryable = true, throwOnCreate = true) {
                retryableError(500, OpenAiFailureReason.ServerError, code = "server_error")
            },
            WrapperCase("flow-http-502-server-error-with-retry-after", retryable = true, throwOnCreate = false, expectedDelayMs = 5_000L) {
                retryableError(502, OpenAiFailureReason.ServerError, code = "upstream_error", retryAfter = OpenAiRetryAfter.Delay(5.seconds))
            },
            WrapperCase("create-http-503-deadline-exceeded", retryable = true, throwOnCreate = true) {
                retryableError(503, OpenAiFailureReason.ServerError, code = "Outbound.DeadlineExceeded")
            },
            WrapperCase("create-http-502-no-reason", retryable = false, throwOnCreate = true) {
                retryableError(502, null)
            },
            WrapperCase("flow-http-503-no-reason", retryable = false, throwOnCreate = false) {
                retryableError(503, null)
            },
            WrapperCase("create-http-400-upstream-error", retryable = false, throwOnCreate = true) {
                retryableError(400, OpenAiFailureReason.ServerError, code = "upstream_error")
            },
            WrapperCase("flow-http-429-rate-limit", retryable = false, throwOnCreate = false) {
                retryableError(429, OpenAiFailureReason.RateLimitExceeded, code = "rate_limit_exceeded")
            },
            WrapperCase("flow-http-503-overloaded", retryable = false, throwOnCreate = false) {
                retryableError(503, OpenAiFailureReason.ServerOverloaded, code = "server_is_overloaded")
            },
            WrapperCase("flow-transport-error", retryable = false, throwOnCreate = false) {
                retryableError(null, null, termination = OpenAiFailureTermination.TransportError)
            },
            WrapperCase("post-output-http-503-server-error", retryable = false, throwOnCreate = false, emitOutputBeforeThrow = true) {
                retryableError(503, OpenAiFailureReason.ServerError, code = "server_error")
            },
        )

        for (case in cases) {
            for (maxRetries in listOf(0, 1)) {
                val delays = mutableListOf<Long>()
                var guardCalls = 0
                val thrown = case.exceptionFactory()
                val client = ScriptedLocalSummaryClient(
                    onCreate = { attempt, _ ->
                        if (attempt == 1 && case.throwOnCreate) throw thrown
                    },
                    onAttempt = { attempt, _, onHeaders ->
                        if (attempt == 1) {
                            onHeaders(OpenAiResponseHeaders(null, "hdr-req-1", httpStatus = 200))
                            emit(observed(ResponsesStreamEvent.Created(Response(id = "resp-wrap-1", status = "in_progress"))))
                            if (case.emitOutputBeforeThrow) {
                                emit(observed(ResponsesStreamEvent.OutputTextDelta("item-1", 0L, 0L, "partial")))
                            }
                            throw thrown
                        } else {
                            emit(observed(summaryCompleted("wrapper-retried-ok")))
                        }
                    },
                )
                val expectRetry = maxRetries > 0 && case.retryable
                if (expectRetry) {
                    val result = requestLocalCompactionSummary(
                        client, target, model, input,
                        maxTransientRetries = maxRetries,
                        clock = OracleClock,
                        retryDelay = { delays += it },
                        beforeAttempt = { guardCalls++ },
                    )
                    assertEquals("wrapper-retried-ok", result, "${case.label}/max=$maxRetries")
                    assertEquals(2, client.attempts, "${case.label}/max=$maxRetries")
                    assertEquals(2, guardCalls, "${case.label}/max=$maxRetries")
                    assertEquals(1, delays.size, "${case.label}/max=$maxRetries")
                    case.expectedDelayMs?.let { assertEquals(it, delays.single(), case.label) }
                } else {
                    val failure = assertFailsWith<LocalSummaryFailure>("${case.label}/max=$maxRetries") {
                        requestLocalCompactionSummary(
                            client, target, model, input,
                            maxTransientRetries = maxRetries,
                            clock = OracleClock,
                            retryDelay = { delays += it },
                            beforeAttempt = { guardCalls++ },
                        )
                    }
                    assertEquals(1, client.attempts, "${case.label}/max=$maxRetries")
                    assertEquals(1, guardCalls, "${case.label}/max=$maxRetries")
                    assertTrue(delays.isEmpty(), "${case.label}/max=$maxRetries")
                    assertEquals(0, failure.retries, "${case.label}/max=$maxRetries")
                    assertTrue(failure.cause === thrown, "${case.label}/max=$maxRetries: cause lost")
                    assertEquals(case.emitOutputBeforeThrow, failure.observedOutput, "${case.label}/max=$maxRetries")
                    assertEquals(thrown.diagnostic.termination, failure.failureDiagnostic.termination, case.label)
                    assertEquals(thrown.diagnostic.reason, failure.failureDiagnostic.reason, case.label)
                    assertEquals("oai-wrap", failure.failureDiagnostic.oaiRequestId, case.label)
                    assertEquals("cf-wrap", failure.failureDiagnostic.cfRay, case.label)
                    assertEquals(thrown.diagnostic.errorCode, failure.failureDiagnostic.errorCode, case.label)
                    assertEquals("wrapped failure", failure.failureDiagnostic.errorMessage, case.label)
                    if (!case.throwOnCreate) {
                        assertEquals("resp-wrap-1", failure.failureDiagnostic.responseId, case.label)
                        assertEquals("in_progress", failure.lastResponseStatus, case.label)
                    }
                }
            }
        }

        // Double failure preserves second attempt's cause, diagnostics, retries=1 (through withRetries), and no stale state leakage.
        val firstErr = retryableError(502, OpenAiFailureReason.ServerError, code = "upstream_error", requestId = "req-1", oaiRequestId = "oai-1", cfRay = "cf-1", message = "first")
        val secondErr = retryableError(503, OpenAiFailureReason.ServerError, code = "Outbound.DeadlineExceeded", requestId = "req-2", oaiRequestId = "oai-2", cfRay = "cf-2", message = "second")
        val doubleFailClient = ScriptedLocalSummaryClient(
            onCreate = { attempt, _ ->
                if (attempt == 2) throw secondErr
            },
            onAttempt = { _, _, onHeaders ->
                onHeaders(OpenAiResponseHeaders(null, "hdr-stale", httpStatus = 200))
                emit(observed(ResponsesStreamEvent.Created(Response(id = "resp-stale", status = "in_progress"))))
                throw firstErr
            },
        )
        val doubleFailure = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(
                doubleFailClient, target, model, input,
                maxTransientRetries = 1,
                clock = OracleClock,
                retryDelay = {},
            )
        }
        assertEquals(2, doubleFailClient.attempts)
        assertEquals(1, doubleFailure.retries)
        assertTrue(doubleFailure.cause === secondErr)
        assertEquals(503, doubleFailure.failureDiagnostic.httpStatus)
        assertEquals("req-2", doubleFailure.failureDiagnostic.requestId)
        assertEquals("oai-2", doubleFailure.failureDiagnostic.oaiRequestId)
        assertEquals("cf-2", doubleFailure.failureDiagnostic.cfRay)
        assertEquals("Outbound.DeadlineExceeded", doubleFailure.failureDiagnostic.errorCode)
        assertEquals("second", doubleFailure.failureDiagnostic.errorMessage)
        assertNull(doubleFailure.failureDiagnostic.responseId)
        assertNull(doubleFailure.lastResponseStatus)
        assertFalse(doubleFailure.observedOutput)
        val rebuilt = doubleFailure.withRetries(3)
        assertTrue(rebuilt.cause === secondErr)
        assertEquals(3, rebuilt.retries)
        assertEquals(doubleFailure.failureDiagnostic, rebuilt.failureDiagnostic)

        // Shared multi-batch budget + ContextLengthExceeded split invariance with wrapped HTTP 5xx ServerError.
        val groupItems = listOf(
            summaryUserItem("W0-" + "a".repeat(320)),
            summaryUserItem("W1-" + "b".repeat(320)),
            summaryUserItem("W2-" + "c".repeat(320)),
        )
        val singleGroupBudget = estimateLocalSummaryTokens(listOf(groupItems[0])) + 5L
        val seenBatches = mutableListOf<String>()
        val batchSecondErr = retryableError(503, OpenAiFailureReason.ServerError, code = "server_error", message = "batch2-exhausted")
        val batchClient = ScriptedLocalSummaryClient(
            onCreate = { attempt, batchInput ->
                if (attempt == 2) {
                    seenBatches += summaryInputTag(batchInput)
                    throw retryableError(502, OpenAiFailureReason.ServerError, code = "upstream_error")
                }
                if (attempt == 4) {
                    seenBatches += summaryInputTag(batchInput)
                    throw batchSecondErr
                }
            },
            onAttempt = { attempt, batchInput, _ ->
                seenBatches += summaryInputTag(batchInput)
                when (attempt) {
                    1 -> emit(observed(summaryCompleted("w0")))
                    3 -> emit(observed(summaryCompleted("w1")))
                    else -> error("Unexpected attempt $attempt")
                }
            },
        )
        val batchFailure = assertFailsWith<LocalSummaryFailure> {
            requestLocalCompactionSummary(
                batchClient, target, model, groupItems,
                budget = singleGroupBudget,
                maxTransientRetries = 1,
                clock = OracleClock,
                retryDelay = {},
            )
        }
        assertEquals(4, batchClient.attempts)
        assertEquals(listOf("W0", "W1", "W1", "W2"), seenBatches)
        assertEquals(1, batchFailure.retries)
        assertTrue(batchFailure.cause === batchSecondErr)

        // ContextLengthExceeded split neither consumes nor resets the shared budget for wrapped HTTP 5xx ServerError.
        val splitItems = listOf(
            summaryUserItem("C0-" + "x".repeat(260)),
            summaryUserItem("C1-" + "y".repeat(260)),
        )
        val splitClient = ScriptedLocalSummaryClient(
            onCreate = { attempt, _ ->
                if (attempt == 2) throw retryableError(500, OpenAiFailureReason.ServerError, code = "server_error")
            },
            onAttempt = { attempt, _, _ ->
                when (attempt) {
                    1 -> emit(observed(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "context_length_exceeded", message = "too big")))))
                    3 -> emit(observed(summaryCompleted("c0")))
                    4 -> emit(observed(summaryCompleted("c1")))
                    5 -> emit(observed(summaryCompleted("c-merged")))
                    else -> error("Unexpected attempt $attempt")
                }
            },
        )
        assertEquals(
            "c-merged",
            requestLocalCompactionSummary(splitClient, target, model, splitItems, budget = null, maxTransientRetries = 1, clock = OracleClock, retryDelay = {}),
        )
        assertEquals(5, splitClient.attempts)
    }
}

private fun summaryUserItem(text: String): ResponseItem.Message =
    ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(text)))

private fun summaryCompleted(text: String): ResponsesStreamEvent.Completed =
    ResponsesStreamEvent.Completed(Response(
        id = "resp-ok",
        output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText(text)))),
        endTurn = true,
    ))

private fun observed(event: ResponsesStreamEvent): ObservedResponseEvent =
    ObservedResponseEvent(event, if (event is ResponsesStreamEvent.Completed) ObservedResponseCompletion(1.milliseconds, null, null) else null)

private fun summaryInputTag(input: List<ResponseItem>): String {
    val texts = input.dropLast(1).filterIsInstance<ResponseItem.Message>()
        .flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text }
    if (texts.any { it.startsWith("[Context Summary]") }) return "MERGE"
    return texts.joinToString("+") { it.substringBefore('-') }
}

private class ScriptedLocalSummaryClient(
    private val onRemoteV2: suspend () -> RemoteCompactionV2Response = { error("Unexpected remote compaction") },
    private val onCreate: suspend (Int, List<ResponseItem>) -> Unit = { _, _ -> },
    private val onAttempt: suspend FlowCollector<ObservedResponseEvent>.(Int, List<ResponseItem>, suspend (OpenAiResponseHeaders) -> Unit) -> Unit,
) : OpenAiClient by OfflineModelClient {
    var attempts: Int = 0
        private set

    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget,
    ): RemoteCompactionV2Response = onRemoteV2()

    override suspend fun createResponse(
        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice, parallelToolCalls: Boolean,
        reasoning: Reasoning, include: Set<ResponseInclude>, serviceTier: ServiceTier, promptCacheKey: String?,
        text: TextControls, installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
    ): Flow<ResponsesStreamEvent> {
        val attempt = ++attempts
        onCreate(attempt, input)
        return flow {
            onAttempt(this, attempt, input, onResponseHeaders)
        }.asObservedWireFlow()
    }
}
