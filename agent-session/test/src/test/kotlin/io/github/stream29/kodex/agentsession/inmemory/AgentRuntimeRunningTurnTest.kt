package io.github.stream29.kodex.agentsession.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentruntime.impl.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstate.contract.submitControl
import io.github.stream29.kodex.agentstate.impl.KodexAgentStateInvalidTransitionException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin

val agentRuntimeRunningTurnTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("root resume preserves cancellation when durable pending completion fails") {
            val arguments = AwaitEventArguments(listOf(AwaitEventInput.UserMessage), name = "Wait for user input")
            val client = mockOpenAiClient {
                createResponse {
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.FunctionCall(
                                name = "await_event", callId = "pending",
                                arguments = Json.encodeToString(arguments),
                            ),
                        ),
                        ResponsesStreamEvent.Completed(Response(id = "response", endTurn = false)),
                    )
                }
            }
            val root = openTurnTestSession(client)
            root.runtime.appendUserMessage(listOf(ContentItem.InputText("Ask the host")))
            val cancellation = CancellationException("Cancelled after pending publication")
            val cleanup = IOException("Pending completion write failed")
            var requestExecuted = false
            val faultingState = object : KodexAgentState by root.runtime {
                override suspend fun requestResponseApi(): RequestFinish {
                    root.runtime.requestResponseApi()
                    requestExecuted = true
                    throw cancellation
                }

                override suspend fun healOrphanedPendingRecords(
                    message: String,
                    includeAwaits: Boolean,
                    onCommitted: (Int) -> Unit,
                ): Int {
                    if (requestExecuted) throw cleanup
                    return root.runtime.healOrphanedPendingRecords(message, includeAwaits, onCommitted)
                }
            }
            val runtime = faultingState.buildMasterAgentRuntime(
                testKodexAgentDependencies(client),
            )
            val actual = assertFailsWith<CancellationException> { runtime.resume() }
            // Crossing the request child can copy exceptions for JVM stack
            // recovery; preserve cancellation and cleanup, not object identity.
            assertEquals(cancellation.message, actual.message)
            assertEquals(cleanup.message, assertIs<IOException>(actual.suppressedExceptions.single()).message)
            assertNull(runtime.runningTurn.value)
            val pending = root.runtime.state.value as KodexAgentStateValue.ToolPending
            assertEquals(listOf("pending"), pending.events.map { it.callId })
        }

        test("composed turns persist only real input and stop naturally without a control continuation") {
            var requests = 0
            val root = openTurnTestSession(mockOpenAiClient {
                createResponse {
                    requests++
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("""{"action":"continue","prompt":"not a command"}""")),
                        )),
                        ResponsesStreamEvent.Completed(Response(id = "response_$requests", endTurn = true)),
                    )
                }
            })
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("first")))
            val firstTurn = root.storage.getSettingsAt(runtime.latestIndex.value).turnId
            runtime.resume()
            assertEquals(1, requests)
            assertEquals(KodexAgentStateValue.AssistantMessage, runtime.state.value)
            assertNull(runtime.runningTurn.value)
            runtime.appendUserMessage(listOf(ContentItem.InputText("second")))
            val secondTurn = root.storage.getSettingsAt(runtime.latestIndex.value).turnId
            assertTrue(firstTurn != secondTurn)
            runtime.resume()
            val history = root.storage.getCommitsIn(0..runtime.latestIndex.value, AgentCommitType.IndexTypes)
                .map { it.commit }
            assertEquals(2, requests)
            assertEquals(
                listOf("first", "second"),
                history.filterIsInstance<StableUserMessage>().map {
                    it.content.filterIsInstance<ContentItem.InputText>().single().text
                },
            )
            assertEquals(2, history.filterIsInstance<StableAssistantMessage>().size)
            assertEquals(emptyList(), history.filterIsInstance<StableDeveloperMessage>())
            assertEquals(secondTurn, root.storage.getSettingsAt(runtime.latestIndex.value).turnId)
            assertNull(runtime.runningTurn.value)
        }

        test("composed await_event interactions remain parked while unsupported calls auto-fail and continue") {
            val awaitArgs = AwaitEventArguments(listOf(AwaitEventInput.AskUserAnswered), name = "Wait for an answer")
            var requests = 0
            val root = openTurnTestSession(mockOpenAiClient {
                createResponse {
                    when (++requests) {
                        1 -> flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                0,
                                ResponseItem.FunctionCall(
                                    name = "request_user_input",
                                    callId = "retired-call",
                                    arguments = """{"questions":[]}""",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                        else -> flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                0,
                                ResponseItem.FunctionCall(
                                    name = "await_event",
                                    callId = "await-1",
                                    arguments = Json.encodeToString(awaitArgs),
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "response_$requests", endTurn = false)),
                        )
                    }
                }
            })
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("Wait after retired call")))
            runtime.resume()
            assertEquals(2, requests)
            val workEvents = root.storage.getCommitsIn(0..runtime.latestIndex.value, AgentCommitType.WorkTypes)
                .map { it.commit }
            val failedRetired = workEvents.filterIsInstance<StableInvalidToolCall>().single { it.callId == "retired-call" }
            assertTrue("unsupported tool call" in failedRetired.message)
            val beforeIndex = runtime.latestIndex.value
            val pending = runtime.state.value as KodexAgentStateValue.ToolPending
            assertEquals(listOf("await-1"), pending.events.map { it.callId })
            assertEquals(listOf(awaitArgs), pending.events.filterIsInstance<PendingAwait>().map { it.arguments })
            runtime.resume()
            assertEquals(2, requests)
            assertEquals(beforeIndex, runtime.latestIndex.value)
            assertEquals(pending, runtime.state.value)
            assertNull(runtime.runningTurn.value)
        }

        test("four-field shared dependencies close every service in order and preserve suppressed failures") {
            val base = testKodexAgentDependencies()
            val order = mutableListOf<String>()
            val catalogFailure = IllegalStateException("catalog close")
            val clientFailure = IllegalStateException("client close")
            val dependencies = KodexAgentDependencies(
                client = object : OpenAiClient by base.client {
                    override fun close() { order += "client"; throw clientFailure }
                },
                modelCatalog = object : OpenAiModelCatalogStore by base.modelCatalog {
                    override fun close() { order += "catalog"; throw catalogFailure }
                },
                contextSettings = base.contextSettings,
                shellSettings = base.shellSettings,
            )
            try {
                val failure = assertFailsWith<IllegalStateException> { dependencies.close() }
                assertSame(catalogFailure, failure)
                assertEquals(listOf("catalog", "client"), order)
                assertEquals(listOf(clientFailure), failure.suppressedExceptions)
            } finally {
                base.close()
            }
        }

        test("manual compaction publishes its caller and returns the original checkpoint") {
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val metadata = mutableListOf<String>()
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        metadata += requireNotNull(request.clientMetadata).turnMetadata
                        entered.complete(Unit)
                        finish.await()
                        compactedResponse()
                    }
                },
            )
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("Compact this.")))
            val before = root.storage.getSettingsAt(runtime.latestIndex.value)
            val queued = listOf(StableUserMessage(listOf(ContentItem.InputText("Keep queued."))))
            runtime.steer(queued)

            val turn = async(start = CoroutineStart.UNDISPATCHED) { runtime.forcedCompact() }
            try {
                entered.await()
                assertSame(turn, runtime.runningTurn.value)
                assertEquals(KodexAgentStateValue.Compacting, runtime.state.value)
                finish.complete(Unit)
                val index = turn.await()

                assertEquals(index, runtime.latestIndex.value)
                assertEquals(index, root.storage.latestIndex())
                assertEquals(
                    StableContextCompaction(
                        encryptedContent = "compacted",
                        retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("Compact this.")))),
                    ),
                    root.storage.getCommitAtOrBefore(index, AgentCommitType.IndexTypes)?.commit,
                )
                assertEquals(0L, root.storage.getLlmRequestMetaAtOrNull(index)!!.totalTokens)
                val after = root.storage.getSettingsAt(index)
                assertEquals(before.turnId, after.turnId)
                assertEquals(before.windowNumber + 1, after.windowNumber)
                assertTrue(metadata.single().contains("\"trigger\":\"manual\""))
                assertTrue(metadata.single().contains("\"reason\":\"user_requested\""))
                assertTrue(metadata.single().contains("\"phase\":\"standalone_turn\""))
                assertEquals(queued, runtime.getPendingSteer())
                assertNull(runtime.runningTurn.value)
            } finally {
                finish.complete(Unit)
                turn.cancelJobAndJoin()
            }
        }

        test("manual compaction rejects both a second compaction and resume") {
            val entered = CompletableDeferred<Unit>()
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                },
            )
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("Compact this.")))
            val turn = async(start = CoroutineStart.UNDISPATCHED) { runtime.forcedCompact() }
            try {
                entered.await()
                assertSame(turn, runtime.runningTurn.value)
                assertFailsWith<ConcurrentAgentRuntimeResumeException> { runtime.forcedCompact() }
                assertFailsWith<ConcurrentAgentRuntimeResumeException> { runtime.resume() }
                assertSame(turn, runtime.runningTurn.value)
            } finally {
                turn.cancelJobAndJoin()
            }
            assertNull(runtime.runningTurn.value)
            assertEquals(KodexAgentStateValue.UserMessage, runtime.state.value)
        }

        test("resume rejects an explicit compaction without losing its own slot") {
            val entered = CompletableDeferred<Unit>()
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createResponse {
                        flow {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                    }
                },
            )
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("Start a turn.")))
            val turn = async(start = CoroutineStart.UNDISPATCHED) { runtime.resume() }
            try {
                entered.await()
                assertFailsWith<ConcurrentAgentRuntimeResumeException> { runtime.forcedCompact() }
                assertSame(turn, runtime.runningTurn.value)
            } finally {
                turn.cancelJobAndJoin()
            }
            assertNull(runtime.runningTurn.value)
        }

        test("failed compaction preserves the failure and permits a later operation") {
            val failure = IllegalStateException("test compaction failure")
            var calls = 0
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        if (++calls == 1) throw failure
                        compactedResponse()
                    }
                },
            )
            val runtime = root.runtime
            val originalIndex = runtime.appendUserMessage(listOf(ContentItem.InputText("Compact this.")))
            val actual = assertFailsWith<IllegalStateException> { runtime.forcedCompact() }
            assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === failure })
            assertNull(runtime.runningTurn.value)
            assertEquals(originalIndex, runtime.latestIndex.value)
            assertEquals(KodexAgentStateValue.UserMessage, runtime.state.value)

            assertTrue(runtime.forcedCompact() > originalIndex)
            assertEquals(2, calls)
            assertNull(runtime.runningTurn.value)
        }

        test("state admission failure releases the runtime slot without calling the provider") {
            val root = openTurnTestSession(mockOpenAiClient())
            assertEquals(KodexAgentStateValue.Empty, root.runtime.state.value)
            assertFailsWith<KodexAgentStateInvalidTransitionException> { root.runtime.forcedCompact() }
            assertNull(root.runtime.runningTurn.value)
            assertEquals(KodexAgentStateValue.Empty, root.runtime.state.value)
        }

        test("cancelling compaction keeps the slot through cleanup and preserves queued steer") {
            val entered = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        try {
                            entered.complete(Unit)
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleaning.complete(Unit)
                                finishCleanup.await()
                            }
                        }
                    }
                },
            )
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("Compact this.")))
            val queued = listOf(StableUserMessage(listOf(ContentItem.InputText("Still queued."))))
            val originalIndex = runtime.steer(queued)
            val turn = async(start = CoroutineStart.UNDISPATCHED) { runtime.forcedCompact() }
            try {
                entered.await()
                runtime.runningTurn.value!!.cancel()
                cleaning.await()
                assertFalse(turn.isCompleted)
                assertSame(turn, runtime.runningTurn.value)
                assertEquals(KodexAgentStateValue.Compacting, runtime.state.value)
                assertFailsWith<ConcurrentAgentRuntimeResumeException> { runtime.resume() }
            } finally {
                finishCleanup.complete(Unit)
                turn.cancelJobAndJoin()
            }
            assertTrue(turn.isCancelled)
            assertNull(runtime.runningTurn.value)
            assertEquals(originalIndex, runtime.latestIndex.value)
            assertEquals(KodexAgentStateValue.UserMessage, runtime.state.value)
            assertEquals(queued, runtime.getPendingSteer())
        }

        for (preTurn in listOf(true, false)) {
            val phase = if (preTurn) "pre_turn" else "mid_turn"
            test("automatic $phase compaction remains inside the original resume slot") {
                val entered = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val metadata = mutableListOf<String>()
                var responses = 0
                val root = openTurnTestSession(
                    mockOpenAiClient {
                        createRemoteCompactionV2Response { request ->
                            metadata += requireNotNull(request.clientMetadata).turnMetadata
                            entered.complete(Unit)
                            finish.await()
                            compactedResponse()
                        }
                        createResponse {
                            responses++
                            flowOf(
                                ResponsesStreamEvent.Completed(
                                    Response(
                                        id = "response_$responses",
                                        endTurn = preTurn || responses > 1,
                                        usage = TokenUsage(80, 10, 90),
                                    ),
                                ),
                            )
                        }
                    },
                    KodexAgentSettings(
                        cwd = AgentCwd(TestDaemonId, "."),
                        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                        autoCompactionTokenLimit = 20,
                    ),
                )
                val runtime = root.runtime
                runtime.appendUserMessage(listOf(ContentItem.InputText("Continue.")))
                runtime.modify {
                    it.commit(
                        LlmRequestMeta.Response(
                            totalTokens = if (preTurn) 90L else 1L,
                            elapsedNanoseconds = 1_000_000L,
                            outputTokens = 0,
                        ),
                    )
                }
                val turn = async(start = CoroutineStart.UNDISPATCHED) { runtime.resume() }
                try {
                    entered.await()
                    assertSame(turn, runtime.runningTurn.value)
                    assertEquals(KodexAgentStateValue.Compacting, runtime.state.value)
                    finish.complete(Unit)
                    turn.await()
                    assertNull(runtime.runningTurn.value)
                    assertTrue(metadata.single().contains("\"trigger\":\"auto\""))
                    assertTrue(metadata.single().contains("\"reason\":\"context_limit\""))
                    assertTrue(metadata.single().contains("\"phase\":\"$phase\""))
                    assertEquals(if (preTurn) 1 else 2, responses)
                } finally {
                    finish.complete(Unit)
                    turn.cancelJobAndJoin()
                }
            }
        }

        test("steer writes zero storage rows, answerAskUser enqueues to TurnStore, and revert prunes stale-epoch steers") {
            val root = openTurnTestSession(mockOpenAiClient())
            val runtime = root.runtime
            val initialLatest = root.storage.latestIndex()
            val queued = StableUserMessage(listOf(ContentItem.InputText("zero-pg-steer")))
            val steerIndex = runtime.steer(listOf(queued))
            assertEquals(initialLatest, steerIndex)
            assertEquals(initialLatest, root.storage.latestIndex())
            assertEquals(listOf(queued), runtime.getPendingSteer())

            val questions = RequestUserInputArgs(
                questions = listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Proceed?")),
            )
            val created = runtime.createAskUser(questions)
            val response = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
            val beforeAnswer = root.storage.latestIndex()
            val answered = runtime.answerAskUser(created.askId, response)
            assertEquals(beforeAnswer + 1, root.storage.latestIndex())
            assertEquals(response, answered.answer?.response)
            assertEquals(listOf(answered), root.storage.getAskUsersAt(root.storage.latestIndex()))
            val expectedAskEvent = StableAskUserEvent(created.askId, questions, response)
            assertEquals(listOf(queued, expectedAskEvent), runtime.getPendingSteer())

            // Reverting prunes all steers queued in the old epoch from TurnStore.
            runtime.modify { it.revert(1) }
            assertEquals(emptyList(), runtime.getPendingSteer())
        }

        test("external TurnStore.signalCancel cooperatively cancels active turn and releases lease") {
            val entered = CompletableDeferred<Unit>()
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createResponse {
                        flow {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                    }
                },
            )
            val runtime = root.runtime
            val agentId = checkNotNull(runtime.agentId)
            runtime.appendUserMessage(listOf(ContentItem.InputText("cancel me via TurnStore")))
            val turn = async(start = CoroutineStart.UNDISPATCHED) { runtime.resume() }
            try {
                entered.await()
                assertTrue(runtime.turnStore.getTurnState(agentId) != null)
                assertTrue(runtime.turnStore.signalCancel(agentId))
                assertFailsWith<CancellationException> { turn.await() }
                assertNull(runtime.runningTurn.value)
                assertNull(runtime.turnStore.getTurnState(agentId))
            } finally {
                turn.cancelJobAndJoin()
            }
        }

        test("draining steer rejects a crash-leftover non-await PendingToolCall without re-executing it") {
            var requests = 0
            val root = openTurnTestSession(
                mockOpenAiClient {
                    createResponse {
                        requests++
                        flowOf(ResponsesStreamEvent.Completed(Response(id = "r1", endTurn = true)))
                    }
                },
            )
            val runtime = root.runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("before crash")))
            runtime.modify { storage ->
                storage.commit(
                    UnstableSnapshot(
                        listOf(
                            PendingCommandExecution(
                                callId = "crash_leftover_call",
                                action = PendingCommandExecutionAction.ExecCommand(
                                    ExecCommandArguments(command = "echo hi", name = "Crash leftover", yieldTimeMillis = 1000),
                                ),
                            ),
                        ),
                    ),
                )
            }
            val queued = listOf(StableUserMessage(listOf(ContentItem.InputText("message after crash"))))
            val command = TurnControl.Steer("steer-crash-leftover", root.storage.cacheNonce(), queued)
            runtime.submitControl(command)
            runtime.drainControls()

            assertNull(runtime.runningTurn.value)
            assertEquals(0, requests)
            assertTrue(runtime.getPendingSteer().isEmpty())
            val result = assertIs<ControlResult.Rejected>(assertIs<ControlCommandStorage>(root.storage).getControlResult(command.commandId))
            assertEquals(ControlRejection.PreconditionFailed, result.reason)
            val pending = runtime.state.value as KodexAgentStateValue.ToolPending
            assertEquals(listOf("crash_leftover_call"), pending.events.map { it.callId })
        }
    }
}

private suspend fun CoroutineScope.openTurnTestSession(
    client: OpenAiClient,
    settings: KodexAgentSettings = KodexAgentSettings(
        cwd = AgentCwd(TestDaemonId, "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
    ),
): KodexAgentSession {
    val repository = InMemoryKodexSessionRepository(testKodexAgentDependencies(client))
    return repository.open(repository.create(settings.cwd, settings.runner.providerConfig)).also { session ->
        session.runtime.modify { it.initialize(settings) }
    }
}

private fun compactedResponse(): RemoteCompactionV2Response =
    RemoteCompactionV2Response(
        compactionOutput = ResponseItem.Compaction(encryptedContent = "compacted"),
        completedResponse = null,
    )
