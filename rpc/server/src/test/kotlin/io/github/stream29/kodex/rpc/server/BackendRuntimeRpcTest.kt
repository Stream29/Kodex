@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.InMemoryAcpClientConfigStore
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerationResult
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.attachSessionTitleGeneration
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.client.rpcCachedAgentStorage
import io.github.stream29.kodex.rpc.contract.*
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin as cancelScopeAndJoin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.withService
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val backendRuntimeRpcTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("six concrete services retain real sparse values and frontend cache semantics") {
        runtimeFixture { repository, index, backend ->
            withInMemoryRpc(registerServices = {
                registerService(AgentRuntimeRpc::class) { backend }
            }) { raw ->
                val client = RestoringRpcClient(raw)
                val runtime = repository.openSessions.value.getValue(index).runtime
                runtime.appendUserMessage(listOf(ContentItem.InputText("one")))
                runtime.modify {
                    val frontier = it.currentFrontier()
                    val settings = it.getSettingsAt(frontier.latestIndex)
                    val runner = assertIs<AgentRunnerSettings.Responses>(settings.runner)
                    it.commit(
                        listOf(
                            StableReasoning(ResponseItem.Reasoning(encryptedContent = "test-reasoning")),
                            StableContinuation(
                                ContinuationCursor.Responses(
                                    runner.providerConfig.providerId, runner.providerConfig.model, settings.cwd, turnState = "test-state",
                                ),
                                frontier.epoch,
                            ),
                            UnstableSnapshot(emptyList()),
                            LlmRequestMeta.Response(
                                totalTokens = 0,
                                elapsedNanoseconds = 1_000_000L,
                                outputTokens = 0,
                                usage = TokenUsage(0, 0, 0),
                                diagnostics = TokenCountDiagnostics(requestId = "test", turnStateReceived = true),
                            ),
                        ),
                    )
                }
                val storage = runtime.storage as ObservableKodexAgentStorage
                val rpc = client.withService<AgentRuntimeRpc>()
                checkTimeline(index, rpc, storage, AgentCommitType.IndexTypes) { it as IndexCommit }
                checkTimeline(index, rpc, storage, AgentCommitType.WorkTypes) { it as WorkCommit }
                checkTimeline(index, rpc, storage, AgentCommitType.SettingsTypes) { it as KodexAgentSettings }
                checkTimeline(index, rpc, storage, AgentCommitType.ContinuationTypes) { it as ContinuationCommit }
                checkTimeline(index, rpc, storage, AgentCommitType.LlmRequestMetaTypes) { it as LlmRequestMeta }
                checkTimeline(index, rpc, storage, AgentCommitType.UnstableTypes) { (it as UnstableSnapshot).events }
                val nonce = rpc.getCacheNonce(index)
                assertEquals(
                    emptyList(),
                    (rpc.getFirstCommitsIn(
                        index,
                        nonce,
                        runtime.latestIndex.value,
                        runtime.latestIndex.value,
                        AgentCommitType.UnstableTypes,
                    ).singleOrNull()?.commit as? UnstableSnapshot)?.events,
                )
                assertEquals(emptyList(), rpc.getFirstCommitsIn(index, nonce, 999, 999, AgentCommitType.UnstableTypes))
            }
        }
    }

    test("settings CAS uses actual current value and equal writes leave the tail unchanged") {
        runtimeFixture { _, index, rpc ->
            val nonce = rpc.getCacheNonce(index)
            val old = rpc.getLastCommitsIn(
                index,
                nonce,
                0,
                rpc.getLatestIndex(index),
                AgentCommitType.SettingsTypes,
                1,
            ).single().commit as KodexAgentSettings
            val tail = rpc.getLatestIndex(index)
            assertTrue(rpc.compareAndSetSettings(index, old, old))
            assertEquals(tail, rpc.getLatestIndex(index))
            assertTrue(rpc.compareAndSetSettings(index, old, old.copy(name = "changed")))
            assertFalse(rpc.compareAndSetSettings(index, old, old.copy(name = "stale")))
            assertEquals(nonce, rpc.getCacheNonce(index))
        }
    }

    test("revert checks nonce at write admission clears steer and invalidates the frontend cache") {
        runtimeFixture { repository, index, rpc ->
            val session = repository.openSessions.value.getValue(index)
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("old")))
            val nonce = rpc.getCacheNonce(index)
            session.runtime.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("queued")))))
            assertFailsWith<CacheNonceMismatch> { rpc.revertHistory(index, 1, nonce xor 1) }
            assertFailsWith<IllegalArgumentException> { rpc.revertHistory(index, 0, nonce) }
            rpc.revertHistory(index, 1, nonce)
            assertEquals(0, rpc.getLatestIndex(index))
            assertEquals(emptyList(), rpc.getPendingSteer(index))
            assertNotEquals(nonce, rpc.getCacheNonce(index))
            assertFailsWith<CacheNonceMismatch> { rpc.getFirstCommitsIn(index, nonce, 1, 1, AgentCommitType.IndexTypes) }
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("replacement")))
            assertEquals(
                "replacement",
                (rpc.getFirstCommitsIn(
                    index,
                    rpc.getCacheNonce(index),
                    1,
                    1,
                    AgentCommitType.IndexTypes,
                ).single().commit as StableUserMessage)
                    .content.filterIsInstance<ContentItem.InputText>().single().text,
            )
        }
    }

    test("owner disappearance ends old RPC subscriptions without ending the connection") {
        runtimeFixture { repository, index, backend ->
            withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend } }) { raw ->
                val rpc = RestoringRpcClient(raw).withService<AgentRuntimeRpc>()
                val started = CompletableDeferred<Unit>()
                val subscription = async {
                    assertFailsWith<AgentNotActive> {
                        rpc.getLatestIndexFlow(index).onEach { started.complete(Unit) }.collect()
                    }
                }
                started.await()
                repository.delete(index)
                subscription.await()
                assertFailsWith<AgentNotFound> { rpc.getLatestIndex(index) }
                val replacement = repository.seedTestAgent()
                repository.open(replacement)
                assertEquals(-1, rpc.getLatestIndex(replacement))
            }
        }
    }

    test("stream nonce binds replay and live collection to one original output") {
        val item = ResponseItem.Message(id = ResponseItemId("message"), role = MessageRole.Assistant, content = emptyList())
        val added = ResponsesStreamEvent.OutputItemAdded(0, item)
        val delta = ResponsesStreamEvent.OutputTextDelta(itemId = "message", outputIndex = 0, contentIndex = 0, delta = "answer")
        val release = CompletableDeferred<Unit>()
        val done = ResponsesStreamEvent.OutputItemDone(0, item.copy(content = listOf(ContentItem.OutputText("answer"))))
        val client = mockOpenAiClient {
            createResponse {
                flow {
                    emit(added)
                    release.await()
                    emit(delta)
                    emit(done)
                    emit(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
                }
            }
        }
        runtimeFixture(client) { repository, index, backend ->
            withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend } }) { raw ->
                val rpc = RestoringRpcClient(raw).withService<AgentRuntimeRpc>()
                repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("question")))
                val waiter = async { rpc.resume(index) }
                val active = rpc.getStateFlow(index).filterIsInstance<AgentStateValue.RequestResponse.Message>().first()
                val replay = rpc.currentFlow(index, active.nonce).first()
                assertEquals(AgentStreamEvent.MessageStarted("assistant"), replay)
                assertEquals(active, rpc.getState(index))
                assertTrue(rpc.getRunningTurn(index))
                assertFailsWith<NoMatchException> { rpc.currentFlow(index, active.nonce xor 1).first() }
                val liveSubscribed = CompletableDeferred<Unit>()
                val values = async(start = CoroutineStart.UNDISPATCHED) {
                    rpc.currentFlow(index, active.nonce)
                        .onEach { liveSubscribed.complete(Unit) }
                        .toList()
                }
                liveSubscribed.await()
                waiter.cancelAndJoin()
                assertTrue(repository.openSessions.value.getValue(index).runtime.runningTurn.value != null)
                release.complete(Unit)
                assertEquals(
                    listOf(
                        AgentStreamEvent.MessageStarted("assistant"),
                        AgentStreamEvent.TextDelta("0", "answer"),
                    ),
                    values.await(),
                )
                rpc.getRunningTurnFlow(index).first { !it }
                assertFailsWith<NoMatchException> { rpc.currentFlow(index, active.nonce).first() }
                assertEquals(AgentStateValue.AssistantMessage, rpc.getState(index))
                repository.closeSession(index)
            }
        }
    }

    test("async resume acknowledges its own admission while the model is still blocked") {
        val entered = CompletableDeferred<Unit>()
        val client = mockOpenAiClient { createResponse { flow { entered.complete(Unit); awaitCancellation() } } }
        runtimeFixture(client) { repository, index, backend ->
            val session = repository.openSessions.value.getValue(index)
            assertFalse(backend.requestResume(index), "An empty Agent cannot admit a new turn.")
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("fixture question")))
            val messages = setOf(AgentCommitType.UserMessage)
            val before = session.storage.countCommitsIn(0..Int.MAX_VALUE, messages)
            withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend } }) { raw ->
                val rpc = RestoringRpcClient(raw).withService<AgentRuntimeRpc>()
                assertTrue(rpc.requestResume(index))
                entered.await()
            }
            assertTrue(backend.getRunningTurn(index), "Closing the admitting connection must not stop the turn.")
            assertEquals(before, session.storage.countCommitsIn(0..Int.MAX_VALUE, messages), "Resume must not append a user message.")
            backend.cancelRunningTurn(index)
            backend.getRunningTurnFlow(index).first { !it }
            backend.cancelRunningTurn(index)
        }
    }

    test("an archived root can still resume") {
        val entered = CompletableDeferred<Unit>()
        val client = mockOpenAiClient { createResponse { flow { entered.complete(Unit); awaitCancellation() } } }
        runtimeFixture(client) { repository, index, backend ->
            val entry = repository.getEntry(index)
            entry.archive()
            assertTrue(repository.getEntry(index).archived)
            assertFalse(checkNotNull(repository.getAgentRecord(entry.rootAgentId)).completed)
            val session = repository.openSessions.value.getValue(index)
            session.runtime.modify { storage ->
                storage.commit(StableUserMessage(listOf(ContentItem.InputText("resume archived root"))))
            }
            withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend } }) { raw ->
                val rpc = RestoringRpcClient(raw).withService<AgentRuntimeRpc>()
                assertTrue(
                    rpc.requestResume(entry.rootAgentId),
                    "latest=${session.storage.latestIndex()}, state=${session.runtime.state.value}, turn=${session.runtime.runningTurn.value}",
                )
                entered.await()
                rpc.cancelRunningTurn(entry.rootAgentId)
                rpc.getRunningTurnFlow(entry.rootAgentId).first { !it }
            }
            assertTrue(repository.getEntry(index).archived)
        }
    }

    test("stop cancels current operation while a cancelled waiter does not") {
        val entered = CompletableDeferred<Unit>()
        val client = mockOpenAiClient {
            createResponse {
                flow {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        runtimeFixture(client) { repository, index, rpc ->
            repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("run")))
            val waiter = async { rpc.resume(index) }
            entered.await()
            waiter.cancelAndJoin()
            assertTrue(rpc.getRunningTurn(index))
            rpc.cancelRunningTurn(index)
            rpc.getRunningTurnFlow(index).first { !it }
            val storage = repository.openSessions.value.getValue(index).storage
            val stoppedAt = storage.latestIndex()
            rpc.cancelRunningTurn(index)
            assertEquals(stoppedAt, storage.latestIndex())
            val abort = assertIs<StableTurnAborted>(
                storage.getCommitAtOrBefore(stoppedAt, AgentCommitType.IndexTypes)?.commit,
            )
            assertEquals(TurnAbortReason.Cancelled, abort.reason)
        }
    }

    test("manual compaction shares the FIFO with subsequent steer") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = mockOpenAiClient {
            createResponse { flowOf(ResponsesStreamEvent.Completed(Response(id = "after-compact", endTurn = true))) }
            createRemoteCompactionV2Response { _ ->
                entered.complete(Unit)
                release.await()
                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "test"), null)
            }
        }
        runtimeFixture(client) { repository, index, rpc ->
            repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("compact")))
            val operation = async { rpc.forcedCompact(index) }
            entered.await()
            assertEquals(AgentStateValue.Compacting, rpc.getState(index))
            assertTrue(rpc.getRunningTurn(index))
            assertFailsWith<NoMatchException> { rpc.currentFlow(index, 0).first() }
            rpc.submit(index, listOf(ContentItem.InputText("queued")))
            release.complete(Unit)
            assertTrue(operation.await() > 1)
            rpc.getRunningTurnFlow(index).first { !it }
            assertEquals(emptyList(), rpc.getPendingSteer(index))
            assertFalse(rpc.getRunningTurn(index))
        }
    }

    test("real RPC settings CAS accepted during compaction survives its published checkpoint") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = mockOpenAiClient {
            createRemoteCompactionV2Response {
                entered.complete(Unit)
                release.await()
                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compacted"), null)
            }
        }
        runtimeFixture(client) { repository, index, backendRuntime ->
            withInMemoryRpc(registerServices = {
                registerService(AgentRuntimeRpc::class) { backendRuntime }
            }) { raw ->
                val restored = RestoringRpcClient(raw)
                val runtime = restored.withService<AgentRuntimeRpc>()
                repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("compact")))
                val before = runtime.getLastCommitsIn(
                    index,
                    runtime.getCacheNonce(index),
                    0,
                    runtime.getLatestIndex(index),
                    AgentCommitType.SettingsTypes,
                    1,
                ).single().commit as KodexAgentSettings
                val operation = async { runtime.forcedCompact(index) }
                try {
                    entered.await()
                    val first = before.copy(name = "accepted-during-compaction")
                    assertTrue(runtime.compareAndSetSettings(index, before, first))
                    val latest = first.copy(instructions = "updated-instructions")
                    assertTrue(runtime.compareAndSetSettings(index, first, latest))
                    release.complete(Unit)
                    val checkpoint = operation.await()
                    val published = runtime.getLastCommitsIn(
                        index,
                        runtime.getCacheNonce(index),
                        0,
                        checkpoint,
                        AgentCommitType.SettingsTypes,
                        1,
                    ).single().commit as KodexAgentSettings
                    assertEquals(latest.name, published.name)
                    assertEquals(latest.instructions, published.instructions)
                    assertEquals(
                        checkpoint,
                        runtime.getLastCommitsIn(
                            index,
                            runtime.getCacheNonce(index),
                            0,
                            checkpoint,
                            AgentCommitType.SettingsTypes,
                            1,
                        ).single().index,
                    )
                    assertEquals(AgentStateValue.UserMessage, runtime.getState(index))
                } finally {
                    release.complete(Unit)
                    operation.cancelAndJoin()
                }
            }
        }
    }

    test("submitAskUserAnswer commits AskUserSnapshot and wakes parked await_event") {
        var callCount = 0
        val client = mockOpenAiClient {
            createResponse {
                callCount++
                when (callCount) {
                    1 -> flowOf(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.FunctionCall(
                                name = "await_event",
                                arguments = """{"name":"Wait for user input","events":[{"type":"user_message"}]}""",
                                callId = "await_1",
                            ),
                        ),
                        ResponsesStreamEvent.Completed(Response(id = "resp_1", endTurn = false)),
                    )

                    else -> flowOf(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.Message(
                                id = ResponseItemId("msg_2"),
                                role = MessageRole.Assistant,
                                content = listOf(ContentItem.OutputText("received answer")),
                            ),
                        ),
                        ResponsesStreamEvent.Completed(Response(id = "resp_2", endTurn = true)),
                    )
                }
            }
        }
        runtimeFixture(client) { repository, index, backend ->
            withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend } }) { raw ->
                val rpc = RestoringRpcClient(raw).withService<AgentRuntimeRpc>()
                val session = repository.openSessions.value.getValue(index)
                val createdAsk = session.runtime.createAskUser(
                    RequestUserInputArgs(
                        questions = listOf(
                            RequestUserInputQuestion(id = "q1", header = "H", question = "Pick one?"),
                        ),
                    ),
                )
                session.runtime.appendUserMessage(listOf(ContentItem.InputText("wait for my answer")))
                rpc.resume(index)
                assertFalse(rpc.getRunningTurn(index))
                assertIs<AgentStateValue.ToolPending>(rpc.getState(index))

                val response = RequestUserInputResponse(
                    answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                )
                rpc.submitAskUserAnswer(index, createdAsk.askId, response)
                withTimeout(5.seconds) {
                    rpc.getStateFlow(index).first { it == AgentStateValue.AssistantMessage }
                }
                rpc.getRunningTurnFlow(index).first { !it }
                val latest = session.storage.latestIndex()
                val entry = session.storage.getAskUsersAt(latest).single()
                assertEquals(createdAsk.askId, entry.askId)
                assertEquals(response, entry.answer?.response)
            }
        }
    }

    test("createAskUser rejects NoQuestion mode and runWebSearch uses session model") {
        var capturedSearchModel: OpenAiModelId? = null
        val client = mockOpenAiClient {
            search { request ->
                capturedSearchModel = request.model
                OpenAiResult.Success(
                    SearchResponse(
                        output = "search result",
                    ),
                )
            }
        }
        runtimeFixture(client) { repository, index, backend ->
            withInMemoryRpc(registerServices = { registerService(AgentRuntimeRpc::class) { backend } }) { raw ->
                val rpc = RestoringRpcClient(raw).withService<AgentRuntimeRpc>()
                val session = repository.openSessions.value.getValue(index)
                val searchResponse = rpc.runWebSearch(
                    index,
                    SearchCommands(searchQuery = listOf(SearchQuery(q = "kodex"))),
                )
                assertEquals(DefaultWebSearchModel, capturedSearchModel)
                assertEquals("search result", searchResponse.output)

                val current = session.storage.getSettingsAt(session.storage.latestIndex())
                session.runtime.compareAndSetSettings(
                    current,
                    current.copy(requestUserInputMode = RequestUserInputMode.NoQuestion),
                )
                assertFails {
                    rpc.createAskUser(
                        index,
                        RequestUserInputArgs(
                            questions = listOf(RequestUserInputQuestion("q1", "H", "Blocked?")),
                        ),
                    )
                }
            }
        }
    }

    test("switching outputs deletes the old stream and preserves the new nonce until Session close") {
        val first = ResponseItem.Message(
            id = ResponseItemId("first"), role = MessageRole.Assistant, content = emptyList(),
        )
        val second = first.copy(id = ResponseItemId("second"))
        val next = CompletableDeferred<Unit>()
        val client = mockOpenAiClient {
            createResponse {
                flow {
                    emit(ResponsesStreamEvent.OutputItemAdded(0, first))
                    next.await()
                    emit(ResponsesStreamEvent.OutputItemDone(0, first))
                    emit(ResponsesStreamEvent.OutputItemAdded(1, second))
                    awaitCancellation()
                }
            }
        }
        runtimeFixture(client) { repository, index, rpc ->
            repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("question")))
            assertTrue(rpc.requestResume(index))
            val states = rpc.getStateFlow(index).filterIsInstance<AgentStateValue.RequestResponse.Message>()
            val before = states.first()
            assertEquals(before, rpc.getState(index))
            next.complete(Unit)
            val after = states.first { it != before }
            assertFailsWith<NoMatchException> { rpc.currentFlow(index, before.nonce).first() }
            val observed = CompletableDeferred<Unit>()
            val output = async {
                assertFailsWith<AgentNotActive> {
                    rpc.currentFlow(index, after.nonce).collect {
                        assertEquals(AgentStreamEvent.MessageStarted("assistant"), it)
                        observed.complete(Unit)
                    }
                }
            }
            observed.await()
            repository.closeSession(index)
            output.await()
        }
    }

    test("automatic title preserves a winning manual name without repeating the model") {
        val entered = CompletableDeferred<Unit>()
        val titleJob = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        runtimeFixture(
            generator = SessionTitleGenerator { _, _, _ ->
                calls++
                titleJob.complete(currentCoroutineContext().job)
                entered.complete(Unit)
                release.await()
                SessionTitleGenerationResult.Generated("automatic")
            },
            settings = SessionTitleSettings(),
        ) { repository, index, rpc ->
            val session = repository.openSessions.value.getValue(index)
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("title")))
            entered.await()
            val nonce = rpc.getCacheNonce(index)
            val old = rpc.getLastCommitsIn(
                index,
                nonce,
                0,
                rpc.getLatestIndex(index),
                AgentCommitType.SettingsTypes,
                1,
            ).single().commit as KodexAgentSettings
            assertTrue(rpc.compareAndSetSettings(index, old, old.copy(name = "manual")))
            release.complete(Unit)
            titleJob.await().join()
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("second")))
            assertEquals(
                "manual",
                (rpc.getLastCommitsIn(
                    index,
                    nonce,
                    0,
                    rpc.getLatestIndex(index),
                    AgentCommitType.SettingsTypes,
                    1,
                ).single().commit as KodexAgentSettings).name,
            )
            assertEquals(1, calls)
        }
    }

    test("closing the backend Session owner cancels its pending title request") {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val job = CompletableDeferred<Job>()
        runtimeFixture(
            generator = SessionTitleGenerator { _, _, _ ->
                job.complete(currentCoroutineContext().job)
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            },
            settings = SessionTitleSettings(),
        ) { repository, index, rpc ->
            assertEquals(1, repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("Pending title"))))
            entered.await()
            repository.delete(index)
            stopped.await()
            job.await().join()
            assertTrue(job.await().isCancelled)
            assertFailsWith<AgentNotFound> { rpc.getLatestIndex(index) }
        }
    }

    test("automatic title keeps unrelated setting updates and failed titles do not fail append") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        runtimeFixture(
            generator = SessionTitleGenerator { _, _, _ ->
                entered.complete(Unit)
                release.await()
                SessionTitleGenerationResult.Generated("automatic")
            },
            settings = SessionTitleSettings(),
        ) { repository, index, rpc ->
            repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("title")))
            entered.await()
            val nonce = rpc.getCacheNonce(index)
            val old = rpc.getLastCommitsIn(
                index,
                nonce,
                0,
                rpc.getLatestIndex(index),
                AgentCommitType.SettingsTypes,
                1,
            ).single().commit as KodexAgentSettings
            val changed = old.copy(instructions = "new instructions")
            assertTrue(rpc.compareAndSetSettings(index, old, changed))
            release.complete(Unit)
            rpc.getLatestIndexFlow(index).first {
                (rpc.getLastCommitsIn(index, nonce, 0, it, AgentCommitType.SettingsTypes, 1)
                    .single().commit as KodexAgentSettings).name == "automatic"
            }
            assertEquals(
                changed.instructions,
                (rpc.getLastCommitsIn(
                    index,
                    nonce,
                    0,
                    rpc.getLatestIndex(index),
                    AgentCommitType.SettingsTypes,
                    1,
                ).single().commit as KodexAgentSettings).instructions,
            )
        }
        runtimeFixture(
            generator = SessionTitleGenerator { _, _, _ -> error("optional title failure") },
            settings = SessionTitleSettings(),
        ) { repository, index, rpc ->
            assertEquals(1, repository.openSessions.value.getValue(index).runtime.appendUserMessage(listOf(ContentItem.InputText("persist"))))
            assertEquals(AgentStateValue.UserMessage, rpc.getState(index))
        }
    }

    test("renameSession marks manually_renamed and prevents auto-title overwrite") {
        var calls = 0
        runtimeFixture(
            generator = SessionTitleGenerator { _, _, _ ->
                calls++
                SessionTitleGenerationResult.Generated("Auto-generated title")
            },
            settings = SessionTitleSettings(enabled = true),
        ) { repository, index, rpc ->
            val repo = repository as InMemoryKodexSessionRepository
            assertFalse(repo.isManuallyRenamed(index))
            rpc.renameSession(index, "Explicit User Name")
            assertTrue(repo.isManuallyRenamed(index))
            val session = repository.openSessions.value.getValue(index)
            assertEquals("Explicit User Name", session.storage.getSettingsAt(session.storage.latestIndex()).name)

            session.runtime.appendUserMessage(listOf(ContentItem.InputText("First user message after manual rename")))
            delay(50)
            assertEquals(0, calls)
            assertEquals("Explicit User Name", session.storage.getSettingsAt(session.storage.latestIndex()).name)
        }
    }

    test("reconfiguration validates targets and replays history without summarizing when source ACP is offline") {
        var summaryCalls = 0
        val summaryClient = mockOpenAiClient {
            listModels { OpenAiResult.Success(ModelsResponse()) }
            createResponse {
                summaryCalls++
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(
                        0,
                        ResponseItem.Message(
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("Handoff summary for cross-provider switch")),
                        ),
                    ),
                    ResponsesStreamEvent.Completed(Response(id = "sum-1", endTurn = true)),
                )
            }
        }
        val providerRepo = InMemoryProviderRepository()
        val unified = UnifiedSettingsStore.open(
            object : UnifiedSettingsPersistence {
                private var value: UnifiedSettings? = null
                override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = value ?: defaults
                override suspend fun save(value: UnifiedSettings) {
                    this.value = value
                }
            },
            defaultBackendSettings(),
        )
        val loginClient = object : OpenAiLoginClient {
            override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("unused")
            override suspend fun exchangeAuthorizationCode(request: OpenAiAuthorizationCodeExchange) = error("unused")
            override suspend fun refreshSubscriptionTokens(refreshToken: String) = error("unused")
        }
        coroutineScope {
            val providerStore = BackendProviderStore(
                owner = this,
                repository = providerRepo,
                settingsStore = unified.backendStore,
                loginClient = loginClient,
                openAiClient = summaryClient,
                waitMaintenance = { awaitCancellation() },
            )
            providerStore.start()
            try {
                val p1 = providerStore.upsertCodexApiProvider(
                    UpsertCodexApiProviderRequest(
                        label = "provider-1",
                        baseUrl = "https://p1.example.test/v1",
                        apiKey = "sk-p1-secret-123456",
                        capabilities = setOf(ProviderCapability.Llm),
                    ),
                )
                val p2 = providerStore.upsertCodexApiProvider(
                    UpsertCodexApiProviderRequest(
                        label = "provider-2",
                        baseUrl = "https://p2.example.test/v1",
                        apiKey = "sk-p2-secret-123456",
                        capabilities = setOf(ProviderCapability.Llm),
                    ),
                )
                var acpEnvs = listOf(
                    AcpEnvironmentDescriptor(FixtureDaemonId, "Fixture daemon", online = true, agyAcp = true),
                    AcpEnvironmentDescriptor("other-env", "Other daemon", online = true, agyAcp = true),
                )
                val acpStore = InMemoryAcpClientConfigStore()
                val acpEnvironmentProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = acpEnvs
                    override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
                        acpEnvs.firstOrNull { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
                        acpEnvs.firstOrNull { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> = error("Switching must not attach an ACP transport")
                }
                val acpService = AcpClientConfigService(
                    scope = this,
                    store = acpStore,
                    envProvider = acpEnvironmentProvider,
                )
                acpService.upsertClientConfig(
                    id = "acp-1",
                    name = "ACP Worker",
                    environmentId = FixtureDaemonId,
                    command = "acp-bin",
                    args = emptyList(),
                    defaults = emptyMap(),
                )
                val acpOtherEnv = acpService.upsertClientConfig(
                    id = "acp-other",
                    name = "Other Env ACP",
                    environmentId = "other-env",
                    command = "acp-bin",
                    args = emptyList(),
                    defaults = emptyMap(),
                )

                val base = testKodexAgentDependencies(summaryClient)
                val persistence = InMemoryBackendPersistence(
                    owner = this,
                    dependencies = KodexAgentDependencies(
                        client = base.client,
                        modelCatalog = base.modelCatalog,
                        contextSettings = base.contextSettings,
                        shellSettings = base.shellSettings,
                        turnStore = base.turnStore,
                        toolSetFactory = base.toolSetFactory,
                        providerResolver = providerStore::resolveLlmExecutionTarget,
                        acpProviderFactory = { state, agentId, _, _, _ ->
                            AcpLlmProvider(state, agentId, acpService, acpEnvironmentProvider)
                        },
                    ),
                    acpClientConfigService = acpService,
                )
                try {
                    val eventBus = AgentEventBus(persistence.sessionRepository)
                    val initialSettings = KodexAgentSettings(
                        cwd = AgentCwd(FixtureDaemonId, "/workspace/a"),
                        name = "Reconfigure Test",
                        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(p1.id, OpenAiModelId("m1"))),
                    )
                    val agentId = persistence.sessionRepository.create(initialSettings.cwd, initialSettings.runner.providerConfig)
                    val session = persistence.sessionRepository.open(agentId)
                    session.runtime.modify { it.initialize(initialSettings) }
                    val rpc = BackendAgentRuntimeRpc(
                        repository = persistence.sessionRepository,
                        eventBus = eventBus,
                        client = summaryClient,
                        providerStore = providerStore,
                        persistence = persistence,
                    )

                    // 1. compareAndSetSettings rejects runner, cwd, and environmentId changes.
                    val current = session.storage.getSettingsAt(session.storage.latestIndex())
                    assertFailsWith<IllegalArgumentException> {
                        rpc.compareAndSetSettings(agentId, current, current.copy(cwd = current.cwd.copy(path = "/workspace/b")))
                    }
                    assertFailsWith<IllegalArgumentException> {
                        rpc.compareAndSetSettings(agentId, current, current.copy(cwd = current.cwd.copy(environmentId = "other-env")))
                    }
                    assertFailsWith<IllegalArgumentException> {
                        rpc.compareAndSetSettings(
                            agentId,
                            current,
                            current.copy(runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(p1.id, OpenAiModelId("m2")))),
                        )
                    }

                    // Small plaintext history can be replayed across provider and protocol boundaries.
                    session.runtime.appendUserMessage(listOf(ContentItem.InputText("Work on task A")))

                    // 2. Directory validation rejects invalid directory ("not-a-directory" in fixture).
                    val invalidDir = assertIs<ReconfigureAgentExecutionResult.Rejected>(
                        rpc.reconfigureAgentExecution(
                            agentId,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = current.cwd.copy(path = "not-a-directory"),
                                targetProviderConfig = current.runner.providerConfig,
                            ),
                        ),
                    )
                    assertEquals(ReconfigureAgentExecutionRejection.NotDirectory, invalidDir.reason)

                    // 3. Same-provider model change keeps window & does NOT compact.
                    val windowBefore = session.storage.getSettingsAt(session.storage.latestIndex()).windowNumber
                    val sameProviderResult = assertIs<ReconfigureAgentExecutionResult.Updated>(
                        rpc.reconfigureAgentExecution(
                            agentId,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = current.cwd,
                                targetProviderConfig = AgentProviderConfig.Responses(p1.id, OpenAiModelId("m2")),
                            ),
                        ),
                    )
                    assertFalse(sameProviderResult.compacted)
                    assertEquals(windowBefore, session.storage.getSettingsAt(sameProviderResult.commitIndex).windowNumber)
                    assertEquals(
                        OpenAiModelId("m2"),
                        assertIs<AgentRunnerSettings.Responses>(sameProviderResult.runner).providerConfig.model,
                    )

                    // 4. Cross-provider switch replays compatible history without a checkpoint.
                    val crossProviderResult = assertIs<ReconfigureAgentExecutionResult.Updated>(
                        rpc.reconfigureAgentExecution(
                            agentId,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = current.cwd,
                                targetProviderConfig = AgentProviderConfig.Responses(p2.id, OpenAiModelId("m3")),
                            ),
                        ),
                    )
                    assertFalse(crossProviderResult.compacted)
                    assertEquals(windowBefore, session.storage.getSettingsAt(crossProviderResult.commitIndex).windowNumber)

                    // 5. ACP switch rejects mismatched environment and can replay into a valid binding.
                    val wrongEnvAcp = assertIs<ReconfigureAgentExecutionResult.Rejected>(
                        rpc.reconfigureAgentExecution(
                            agentId,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = current.cwd,
                                targetProviderConfig = AgentProviderConfig.Acp(acpOtherEnv.id),
                            ),
                        ),
                    )
                    assertEquals(ReconfigureAgentExecutionRejection.AcpEnvironmentMismatch, wrongEnvAcp.reason)

                    session.runtime.appendUserMessage(listOf(ContentItem.InputText("Continue on ACP")))
                    val acpResult = assertIs<ReconfigureAgentExecutionResult.Updated>(
                        rpc.reconfigureAgentExecution(
                            agentId,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = current.cwd,
                                targetProviderConfig = AgentProviderConfig.Acp("acp-1"),
                            ),
                        ),
                    )
                    assertFalse(acpResult.compacted)
                    assertEquals("acp-1", assertIs<AgentRunnerSettings.Acp>(acpResult.runner).providerConfig.clientConfigId)
                    assertEquals(0, summaryCalls)

                    // The ACP source can be offline; replay depends on the target and the retained window.
                    val sourceEnv = persistence.getEnvironments().single()
                    persistence.upsertRemoteEnvironment(sourceEnv.copy(status = EnvironmentStatus.Offline))
                    persistence.upsertRemoteEnvironment(sourceEnv.copy(environmentId = EnvironmentId("other-env")))
                    acpEnvs = acpEnvs.map { if (it.environmentId == FixtureDaemonId) it.copy(online = false) else it }
                    session.runtime.appendUserMessage(listOf(ContentItem.InputText("retained source history")))
                    val beforeSwitch = session.storage.currentFrontier()
                    val migrated = assertIs<ReconfigureAgentExecutionResult.Updated>(
                        rpc.reconfigureAgentExecution(
                            agentId,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = AgentCwd("other-env", "/workspace/b"),
                                targetProviderConfig = AgentProviderConfig.Responses(p1.id, OpenAiModelId("m4")),
                                expectNonce = beforeSwitch.epoch.toString(),
                            ),
                        ),
                    )
                    assertFalse(migrated.compacted)
                    assertEquals(beforeSwitch.latestIndex + 1, migrated.commitIndex)
                    assertEquals(AgentCwd("other-env", "/workspace/b"), migrated.workspace)
                    assertEquals(windowBefore, session.storage.getSettingsAt(migrated.commitIndex).windowNumber)
                    val retained = assertNotNull(session.storage.getCommitAtOrBefore(migrated.commitIndex, setOf(AgentCommitType.UserMessage)))
                    assertEquals(beforeSwitch.latestIndex, retained.index)
                    assertEquals(listOf(ContentItem.InputText("retained source history")), assertIs<StableUserMessage>(retained.commit).content)
                    assertEquals(0, summaryCalls)
                } finally {
                    persistence.closeAndDrain()
                }
            } finally {
                providerStore.close()
            }
        }
    }
}

private suspend fun <T : Any> CoroutineScope.checkTimeline(
    index: AgentId,
    rpc: AgentRuntimeRpc,
    storage: ObservableKodexAgentStorage,
    types: Set<AgentCommitType>,
    extract: (AgentCommit) -> T,
) {
    val nonce = rpc.getCacheNonce(index)
    val expectedValues = storage.getCommitsIn(0..100, types).map { it.index to extract(it.commit) }
    val expectedLatest = expectedValues.lastOrNull()?.first ?: -1
    assertEquals(storage.cacheNonce.value, nonce)
    assertEquals(storage.latestIndex(), rpc.getLatestIndex(index))
    assertEquals(expectedValues.size, rpc.countCommitsIn(index, nonce, 0, 100, types))
    assertEquals(expectedValues, rpc.getFirstCommitsIn(index, nonce, 0, 100, types).map { it.index to extract(it.commit) })
    assertEquals(emptyList(), rpc.getFirstCommitsIn(index, nonce, 4, 3, types))
    assertEquals(expectedLatest.takeIf { it >= 0 }, rpc.getLastCommitsIn(index, nonce, 0, 100, types, 1).lastOrNull()?.index)
    assertEquals(expectedValues.firstOrNull()?.first, rpc.getFirstCommitsIn(index, nonce, 0, 100, types, 1).firstOrNull()?.index)
    assertEquals(emptyList(), rpc.getFirstCommitsIn(index, nonce, 100, 100, types))
    assertFailsWith<CacheNonceMismatch> { rpc.getFirstCommitsIn(index, nonce xor 1, 0, 0, types) }
    val job = Job(coroutineContext[Job])
    try {
        val cached = CoroutineScope(coroutineContext + job).rpcCachedAgentStorage(index, rpc)
        for ((position, value) in expectedValues) {
            assertEquals(value, extract(checkNotNull(cached.getCommitExact(position, types)).commit))
            assertEquals(value, extract(cached.getLastCommitsIn(0..position, types, 1).single().commit))
        }
    } finally {
        job.cancelAndJoin()
    }
}

internal suspend fun runtimeFixture(
    client: OpenAiClient = mockOpenAiClient(),
    generator: SessionTitleGenerator = SessionTitleGenerator { _, _, _ -> error("Titles disabled in fixture") },
    settings: SessionTitleSettings = SessionTitleSettings(enabled = false),
    execClient: UnifiedExecClient? = null,
    block: suspend CoroutineScope.(KodexSessionRepository, AgentId, BackendAgentRuntimeRpc) -> Unit,
) = withTimeout(30.seconds) {
    val root = Path(SystemTemporaryDirectory, "kodex-rpc-runtime-${Random.nextLong()}")
    val repoOwner = CoroutineScope(coroutineContext + SupervisorJob())
    try {
        SystemCoroutineFileSystem.createDirectories(root)
        val repository = repoOwner.InMemoryKodexSessionRepository(testKodexAgentDependencies(client, execClient = execClient))
        try {
            val eventBus = AgentEventBus(repository)
            val index = repository.seedTestAgent()
            val session = repository.open(index)
            session.runtime.modify {
                it.initialize(
                    FixtureAgentSettings.copy(name = "Session $index"),
                )
            }
            attachSessionTitleGeneration(
                scope = session.runtime,
                agentState = session.runtime,
                settings = { settings },
                generator = generator,
            )
            coroutineScope {
                block(
                    repository,
                    index,
                    BackendAgentRuntimeRpc(
                        repository = repository,
                        eventBus = eventBus,
                        client = client,
                        home = root,
                    ),
                )
            }
        } finally {
            withContext(NonCancellable) {
                repository.closeAllSessions()
                repository.cancelScopeAndJoin()
            }
        }
    } finally {
        withContext(NonCancellable) {
            repoOwner.cancelScopeAndJoin()
            suspend fun delete(path: Path) {
                val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
                if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { delete(it) }
                SystemCoroutineFileSystem.delete(path)
            }
            delete(root)
        }
    }
}
