package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KLoggingEvent
import io.github.oshai.kotlinlogging.KLoggingEventBuilder
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.Level
import io.github.oshai.kotlinlogging.Marker
import io.github.stream29.kodex.agentruntime.contract.AgentResponseRetryLimitExceededException
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

val kodexAgentCompactionRuntimeTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("runtime delegates the complete AgentState contract") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val state = KodexAgentState(
                client = mockOpenAiClient {},
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime: KodexAgentCompactionRuntime = state.compactionRuntime(
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )
            val agentState: KodexAgentStateContract = runtime

            assertSame(state.state, agentState.state)
            assertSame(state.latestIndex, agentState.latestIndex)
            assertSame(state.storage, agentState.storage)
            assertEquals(1, agentState.appendUserMessage(userMessage("Start.").content))
            assertEquals(KodexAgentStateValue.UserMessage, state.state.value)
        }

        test("runtime decorator delegates the same AgentState") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val state = KodexAgentState(
                client = mockOpenAiClient {},
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime: ResumableAgentLayer = DelegatingRuntime(
                KodexAgentCompactionRuntime(
                    delegate = state,
                    modelCatalog = testModelCatalog(),
                    logger = TestLogger,
                ),
            )

            assertEquals(1, runtime.appendUserMessage(userMessage("Start.").content))
            assertSame(state.state, runtime.state)
            assertSame(state.latestIndex, runtime.latestIndex)
            assertSame(state.storage, runtime.storage)
        }

        test("loop completes without an external event collector") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val productionCompleted = CompletableDeferred<Unit>()
            val delta = ResponsesStreamEvent.OutputTextDelta(
                itemId = "message_1",
                outputIndex = 0,
                contentIndex = 0,
                delta = "x",
            )
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flow {
                            repeat(1_024) { emit(delta) }
                            emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)))
                            productionCompleted.complete(Unit)
                        }
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )

            state.appendUserMessage(userMessage("Start."))
            runtime.resume()
            productionCompleted.await()
        }

        test("loop continues sampling when end turn is false") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val requests = mutableListOf<ResponsesApiRequest>()
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        when (requests.size) {
                            1 -> flowOf(
                                ResponsesStreamEvent.OutputItemDone(
                                    outputIndex = 0,
                                    item = assistantMessage("Preparing the answer."),
                                ),
                                ResponsesStreamEvent.Completed(
                                    Response(
                                        id = "response_1",
                                        usage = TokenUsage(10, 2, 12),
                                        endTurn = false,
                                    ),
                                ),
                            )

                            2 -> flowOf(
                                ResponsesStreamEvent.OutputItemDone(
                                    outputIndex = 0,
                                    item = assistantMessage("Done."),
                                ),
                                ResponsesStreamEvent.Completed(
                                    Response(
                                        id = "response_2",
                                        usage = TokenUsage(12, 1, 13),
                                        endTurn = true,
                                    ),
                                ),
                            )

                            else -> error("Unexpected request count ${requests.size}.")
                        }
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )
            val user = userMessage("Answer briefly.")

            state.appendUserMessage(user, tokenCount = 1)
            runtime.resume()

            assertEquals(2, requests.size)
            assertRequestHistory(requests[0], user)
            assertRequestHistory(requests[1], user, assistantMessage("Preparing the answer."))
            assertEquals(
                StableAssistantMessage(assistantMessage("Done.").content),
                storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.IndexTypes)?.commit,
            )
            assertEquals(13L, storage.getLlmRequestMetaAtOrNull(storage.latestIndex())!!.totalTokens)
            assertEquals(KodexAgentStateValue.AssistantMessage, state.state.value)
        }

        test("loop limits consecutive retryable responses to twenty retries") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val requests = mutableListOf<ResponsesApiRequest>()
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        emptyFlow()
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )

            state.appendUserMessage(userMessage("Retry failed responses."))
            val failure = assertFailsWith<AgentResponseRetryLimitExceededException> {
                runtime.resume()
            }

            assertEquals(20, failure.maxRetries)
            assertEquals("Agent response request failed after 20 retries.", failure.message)
            assertEquals(21, requests.size)
        }

        test("retry exhaustion logs the final structured provider diagnostic") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            var attempts = 0
            val logger = FailureRecordingLogger()
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        attempts++
                        flowOf(ResponsesStreamEvent.Failed(FailedResponse(
                            error = ResponseError(
                                code = if (attempts == 21) "context_length_exceeded" else "server_error",
                                message = "Bearer secret and complete private prompt",
                            ),
                            id = "resp_attempt_$attempts",
                        )))
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = logger,
            )
            state.appendUserMessage(userMessage("complete private prompt"))
            assertFailsWith<AgentResponseRetryLimitExceededException> { runtime.resume() }
            assertEquals(21, attempts)
            val text = logger.events.joinToString("\n") { "${it.message} ${it.cause}" }
            assertTrue(text.contains("ContextLengthExceeded"))
            assertTrue(text.contains("retries=20"))
            assertTrue(text.contains("resp_attempt_21"))
            assertFalse(text.contains("resp_attempt_20"))
            assertTrue(text.contains("errorMessage=Bearer secret and complete private prompt"))
            assertTrue(text.contains("errorCode=context_length_exceeded"))
        }

        test("request and compaction logs do not attach untrusted exception chains") {
            for (compaction in listOf(false, true)) {
                val logger = FailureRecordingLogger()
                val failure = IllegalStateException(
                    "Bearer access-token Cookie=session-cookie partial private prompt",
                    IllegalArgumentException("encrypted-turn-state"),
                )
                failure.addSuppressed(IllegalStateException("suppressed private context"))
                val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
                val state = KodexAgentState(
                    client = mockOpenAiClient {
                        createResponse { flow { throw failure } }
                        createRemoteCompactionV2Response { throw failure }
                    },
                    storage = storage,
                    contextSettings = TestAgentContextSettings,
                )
                val runtime = KodexAgentCompactionRuntime(
                    delegate = state,
                    modelCatalog = testModelCatalog(),
                    logger = logger,
                )
                state.appendUserMessage(userMessage("private prompt"))
                val actual = assertFailsWith<IllegalStateException> {
                    if (compaction) {
                        runtime.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                    } else {
                        runtime.resume()
                    }
                }
                assertEquals(failure.message, actual.message)
                assertTrue(actual === failure || actual.cause === failure)
                val errors = logger.events.filter { it.level == Level.ERROR }
                assertEquals(1, errors.size)
                assertEquals(null, errors.single().cause)
                val text = errors.single().message.orEmpty()
                for (secret in listOf("access-token", "session-cookie", "private prompt", "encrypted-turn-state")) {
                    assertFalse(text.contains(secret))
                }
            }
        }

        test("successful continuation resets the response retry count") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val requests = mutableListOf<ResponsesApiRequest>()
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        when (requests.size) {
                            2 -> flowOf(
                                ResponsesStreamEvent.Completed(
                                    Response(id = "continue", endTurn = false),
                                ),
                            )

                            7 -> flowOf(
                                ResponsesStreamEvent.Completed(
                                    Response(id = "finish", endTurn = true),
                                ),
                            )

                            else -> emptyFlow()
                        }
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )

            state.appendUserMessage(userMessage("Continue after a recovered request."))
            runtime.resume()

            assertEquals(7, requests.size)
        }

        test("loop runs pre turn compaction before sampling") {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    model = OpenAiModelId("test-model"),
                    autoCompactionTokenLimit = 90,
                ),
            )
            val initialWindowNumber = storage.getSettingsAt(0).windowNumber
            val compactRequests = mutableListOf<RecordedRemoteCompactionV2Request>()
            val responseRequests = mutableListOf<ResponsesApiRequest>()
            val compaction = ResponseItem.Compaction(encryptedContent = "pre-turn-compact")
            val final = assistantMessage("After compaction.")
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        compactRequests += RecordedRemoteCompactionV2Request(
                            request = request,
                        )
                        RemoteCompactionV2Response(compactionOutput = compaction, completedResponse = null)
                    }
                    createResponse { request ->
                        responseRequests += request
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, final),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)),
                        )
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )
            val user = userMessage("Keep this context.")

            state.appendUserMessage(user, tokenCount = 90)
            val persistedTurnId = storage.getSettingsAt(storage.latestIndex()).turnId
            runtime.resume()

            assertEquals(1, compactRequests.size)
            val compactRequest = compactRequests.single()
            assertTrue(compactRequest.turnMetadata.contains("\"trigger\":\"auto\""))
            assertTrue(compactRequest.turnMetadata.contains("\"reason\":\"context_limit\""))
            assertTrue(compactRequest.turnMetadata.contains("\"phase\":\"pre_turn\""))
            assertEquals(listOf(user, ResponseItem.CompactionTrigger), compactRequest.request.input)
            assertRequestHistory(responseRequests.single(), user, compaction)
            assertEquals(
                StableContextCompaction(
                    id = compaction.id,
                    encryptedContent = compaction.encryptedContent,
                    retainedItems = listOf(StableUserMessage(user.content)),
                ),
                storage.getCommitAtOrBefore(storage.latestIndex(), setOf(AgentCommitType.CompactionReplay))?.commit,
            )
            assertEquals(StableAssistantMessage(final.content), storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.IndexTypes)?.commit)
            assertEquals(initialWindowNumber + 1, storage.getSettingsAt(storage.latestIndex()).windowNumber)
            assertEquals(persistedTurnId, storage.getSettingsAt(storage.latestIndex()).turnId)
        }

        test("manual compaction directly commits once and preserves metadata and turn identity") {
            val compactRequests = mutableListOf<RecordedRemoteCompactionV2Request>()
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        compactRequests += RecordedRemoteCompactionV2Request(request)
                        RemoteCompactionV2Response(
                            compactionOutput = ResponseItem.Compaction(encryptedContent = "committed"),
                            completedResponse = null,
                        )
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )
            state.appendUserMessage(userMessage("Compact this."))
            val persistedTurnId = storage.getSettingsAt(storage.latestIndex()).turnId

            val compactedIndex = runtime.compact(
                trigger = CompactionTrigger.Manual,
                reason = CompactionReason.UserRequested,
                phase = CompactionPhase.StandaloneTurn,
            )

            assertEquals(compactedIndex, storage.latestIndex())
            assertEquals(1, compactRequests.size)
            assertTrue(compactRequests.single().turnMetadata.contains("\"trigger\":\"manual\""))
            assertTrue(compactRequests.single().turnMetadata.contains("\"reason\":\"user_requested\""))
            assertTrue(compactRequests.single().turnMetadata.contains("\"phase\":\"standalone_turn\""))
            assertEquals(persistedTurnId, storage.getSettingsAt(compactedIndex).turnId)
            assertEquals(
                StableContextCompaction(
                    encryptedContent = "committed",
                    retainedItems = listOf(StableUserMessage(userMessage("Compact this.").content)),
                ),
                storage.getCommitAtOrBefore(compactedIndex, AgentCommitType.IndexTypes)?.commit,
            )
        }

        for (automatic in listOf(false, true)) {
            test("moderation stops ${if (automatic) "automatic" else "manual"} compaction without retry") {
                var compactAttempts = 0
                var responseAttempts = 0
                val storage = InMemoryKodexAgentStorage(
                    KodexAgentSettings(OpenAiModelId("test-model"), autoCompactionTokenLimit = 90),
                )
                val state = KodexAgentState(
                    client = mockOpenAiClient {
                        createRemoteCompactionV2Response {
                            compactAttempts++
                            throw OpenAiModerationBlockedException(OpenAiFailureReason.ContentPolicyViolation)
                        }
                        createResponse {
                            responseAttempts++
                            emptyFlow()
                        }
                    },
                    storage = storage,
                    contextSettings = TestAgentContextSettings,
                )
                val runtime = KodexAgentCompactionRuntime(
                    delegate = state,
                    modelCatalog = testModelCatalog(),
                    logger = TestLogger,
                )
                state.appendUserMessage(userMessage("test"), tokenCount = 90)
                val failure = assertFailsWith<OpenAiModerationBlockedException> {
                    if (automatic) {
                        runtime.resume()
                    } else {
                        runtime.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                    }
                }
                assertEquals(OpenAiFailureReason.ContentPolicyViolation, failure.failureDiagnostic?.reason)
                assertEquals(1, compactAttempts)
                assertEquals(0, responseAttempts)
            }
        }

        test("resume does not compact again after manual compaction resets the token count") {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    model = OpenAiModelId("test-model"),
                    autoCompactionTokenLimit = 90,
                ),
            )
            val compactRequests = mutableListOf<ResponsesApiRequest>()
            val responseRequests = mutableListOf<ResponsesApiRequest>()
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        compactRequests += request
                        RemoteCompactionV2Response(
                            compactionOutput = ResponseItem.Compaction(encryptedContent = "compact"),
                            completedResponse = Response(
                                id = "compact_response",
                                usage = TokenUsage(80, 10, 90),
                            ),
                        )
                    }
                    createResponse { request ->
                        responseRequests += request
                        flowOf(
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)),
                        )
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )
            state.appendUserMessage(userMessage("Compact once."), tokenCount = 90)

            val compactIndex = runtime.compact(
                trigger = CompactionTrigger.Manual,
                reason = CompactionReason.UserRequested,
                phase = CompactionPhase.StandaloneTurn,
            )
            runtime.resume()

            assertEquals(0L, storage.getLlmRequestMetaAtOrNull(compactIndex)!!.totalTokens)
            assertEquals(1, compactRequests.size)
            assertEquals(1, responseRequests.size)
        }

        test("loop runs mid turn compaction before follow up sampling") {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    model = OpenAiModelId("test-model"),
                    autoCompactionTokenLimit = 20,
                ),
            )
            val compactRequests = mutableListOf<RecordedRemoteCompactionV2Request>()
            val responseRequests = mutableListOf<ResponsesApiRequest>()
            val user = userMessage("Continue until final.")
            val partial = assistantMessage("Partial answer.")
            val compaction = ResponseItem.Compaction(encryptedContent = "mid-turn-compact")
            val final = assistantMessage("Final answer.")
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        compactRequests += RecordedRemoteCompactionV2Request(
                            request = request,
                        )
                        RemoteCompactionV2Response(compactionOutput = compaction, completedResponse = null)
                    }
                    createResponse { request ->
                        responseRequests += request
                        when (responseRequests.size) {
                            1 -> flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, partial),
                                ResponsesStreamEvent.Completed(
                                    Response(
                                        id = "response_1",
                                        usage = TokenUsage(15, 5, 20),
                                        endTurn = false,
                                    ),
                                ),
                            )

                            2 -> flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, final),
                                ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                            )

                            else -> error("Unexpected request count ${responseRequests.size}.")
                        }
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )

            state.appendUserMessage(user, tokenCount = 1)
            runtime.resume()

            assertEquals(2, responseRequests.size)
            assertRequestHistory(responseRequests[0], user)
            assertEquals(
                listOf(user, partial, ResponseItem.CompactionTrigger),
                compactRequests.single().request.input,
            )
            assertTrue(compactRequests.single().turnMetadata.contains("\"phase\":\"mid_turn\""))
            assertRequestHistory(responseRequests[1], user, compaction)
            assertEquals(StableAssistantMessage(final.content), storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.IndexTypes)?.commit)
        }

        test("loop stops at pending tool call without issuing another request") {
            val storage = InMemoryKodexAgentStorage(KodexAgentSettings(OpenAiModelId("test-model")))
            val requests = mutableListOf<ResponsesApiRequest>()
            val toolCall = ResponseItem.FunctionCall(
                name = "exec_command",
                arguments = "{\"cmd\":\"date\",\"name\":\"Check the date\",\"yield_time_ms\":10000}",
                callId = "call_1",
            )
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, toolCall),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            val runtime = KodexAgentCompactionRuntime(
                delegate = state,
                modelCatalog = testModelCatalog(),
                logger = TestLogger,
            )
            val pending = PendingCommandExecution(
                callId = "call_1",
                action = PendingCommandExecutionAction.ExecCommand(
                    ExecCommandArguments(command = "date", name = "Check the date", yieldTimeMillis = 10_000),
                ),
            )

            state.appendUserMessage(userMessage("What time is it?"))
            runtime.resume()
            runtime.resume()

            assertEquals(1, requests.size)
            assertEquals(KodexAgentStateValue.ToolPending(listOf(pending)), state.state.value)
            assertEquals(pending, storage.getUnstableAtOrNull(storage.latestIndex())!!.single())
        }
    }
}

internal class FailureRecordingLogger(
    override val name: String = "failure-test",
) : KLogger {
    val events = mutableListOf<KLoggingEvent>()

    override fun isLoggingEnabledFor(level: Level, marker: Marker?): Boolean = true

    override fun at(level: Level, marker: Marker?, block: KLoggingEventBuilder.() -> Unit) {
        events += KLoggingEvent(
            level = level,
            marker = marker,
            loggerName = name,
            eventBuilder = KLoggingEventBuilder().apply(block),
        )
    }
}

private data class RecordedRemoteCompactionV2Request(
    val request: ResponsesApiRequest,
)

private val RecordedRemoteCompactionV2Request.turnMetadata: String
    get() = requireNotNull(request.clientMetadata).turnMetadata

private fun CoroutineScope.testModelCatalog(): OpenAiModelCatalogStore =
    ownedOpenAiModelCatalog(
        client = mockOpenAiClient {
            listModels { OpenAiResult.Success(ModelsResponse()) }
        },
    )

private val TestLogger = KotlinLogging.logger {}

private class DelegatingRuntime(
    private val delegate: ResumableAgentLayer,
) : ResumableAgentLayer by delegate

private fun userMessage(text: String): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.User,
        content = listOf(ContentItem.InputText(text)),
    )

private fun assistantMessage(text: String): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText(text)),
    )

private fun assertRequestHistory(
    request: ResponsesApiRequest,
    vararg expected: ResponseItem,
) {
    assertEquals(expected.toList(), request.input.takeLast(expected.size))
}

private suspend fun KodexAgentStateContract.appendUserMessage(
    message: ResponseItem.Message,
    tokenCount: Long? = null,
): Int {
    require(message.role == MessageRole.User)
    return appendUserMessage(message.content).also {
        if (tokenCount != null) {
            (storage as MutableKodexAgentStorage).commit(
                LlmRequestMeta.Response(tokenCount, elapsedNanoseconds = 1_000_000L, outputTokens = 0),
            )
        }
    }
}
