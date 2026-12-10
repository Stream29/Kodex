package io.github.stream29.kodex.agentsession.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.plus
import kotlinx.serialization.json.Json
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val awaitEventSingleTerminalLintTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("rejects single running opaque terminal_id wait without timeout and continues turn") {
            val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val observer = FakeTerminalLifecycleObserver(
                mapOf(terminal to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running)),
            )
            var requests = 0
            val session = openAwaitLintSession(
                observer = observer,
                client = mockOpenAiClient {
                    createResponse {
                        when (++requests) {
                            1 -> awaitEventResponse(
                                id = "resp-1",
                                calls = listOf("call-1" to AwaitEventArguments(
                                    events = listOf(AwaitEventInput.TerminalExited(terminal)),
                                    name = "Wait for terminal",
                                )),
                            )
                            else -> assistantDoneResponse("resp-$requests", "Recovered with timeout")
                        }
                    }
                },
            )
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("Check repo")))
            session.runtime.resume()

            assertEquals(2, requests)
            assertEquals(KodexAgentStateValue.AssistantMessage, session.runtime.state.value)
            assertNull(session.runtime.runningTurn.value)
            val awaitCommit = session.storage.getCommitsIn(0..session.runtime.latestIndex.value, AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableAwait>()
                .single { it.callId == "call-1" }
            val failure = assertIs<StableAwaitEventResult.Failure>(awaitCommit.result)
            assertEquals(
                "Awaiting only terminal ${terminal.value} can wait indefinitely. Add a timeout event.",
                failure.message,
            )
        }

        test("rejects duplicate single running opaque terminal_id wait") {
            val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val observer = FakeTerminalLifecycleObserver(
                mapOf(terminal to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running)),
            )
            var requests = 0
            val session = openAwaitLintSession(
                observer = observer,
                client = mockOpenAiClient {
                    createResponse {
                        when (++requests) {
                            1 -> awaitEventResponse(
                                id = "resp-1",
                                calls = listOf("call-dup" to AwaitEventArguments(
                                    events = listOf(
                                        AwaitEventInput.TerminalExited(terminal),
                                        AwaitEventInput.TerminalExited(terminal),
                                    ),
                                    name = "Wait for duplicated terminal",
                                )),
                            )
                            else -> assistantDoneResponse("resp-$requests", "Done")
                        }
                    }
                },
            )
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("Wait")))
            session.runtime.resume()

            assertEquals(2, requests)
            val awaitCommit = session.storage.getCommitsIn(0..session.runtime.latestIndex.value, AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableAwait>()
                .single { it.callId == "call-dup" }
            val failure = assertIs<StableAwaitEventResult.Failure>(awaitCommit.result)
            assertContains(failure.message, "Awaiting only terminal ${terminal.value} can wait indefinitely.")
        }

        test("completes single opaque terminal_id wait immediately when already exited or disconnected") {
            val cases = listOf(
                AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Exited, exitCode = 0) to
                    AwaitEventTrigger.TerminalExited.Status.Exited,
                AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Disconnected, exitCode = null) to
                    AwaitEventTrigger.TerminalExited.Status.Disconnected,
            )
            for ((terminalState, expectedStatus) in cases) {
                val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
                val observer = FakeTerminalLifecycleObserver(mapOf(terminal to terminalState))
                var requests = 0
                val session = openAwaitLintSession(
                    observer = observer,
                    client = mockOpenAiClient {
                        createResponse {
                            when (++requests) {
                                1 -> awaitEventResponse(
                                    id = "resp-1",
                                    calls = listOf("call-done" to AwaitEventArguments(
                                        events = listOf(AwaitEventInput.TerminalExited(terminal)),
                                        name = "Wait for finished terminal",
                                    )),
                                )
                                else -> assistantDoneResponse("resp-$requests", "Saw terminal exit")
                            }
                        }
                    },
                )
                session.runtime.appendUserMessage(listOf(ContentItem.InputText("Check finished terminal")))
                session.runtime.resume()

                assertEquals(2, requests)
                val awaitCommit = session.storage.getCommitsIn(0..session.runtime.latestIndex.value, AgentCommitType.WorkTypes)
                    .map { it.commit }
                    .filterIsInstance<StableAwait>()
                    .single { it.callId == "call-done" }
                val output = assertIs<StableAwaitEventResult.Output>(awaitCommit.result).value
                assertEquals(
                    listOf(AwaitEventTrigger.TerminalExited(terminal, expectedStatus, terminalState.exitCode)),
                    output.triggered,
                )
            }
        }

        test("allows single running opaque terminal_id wait with timeout, second terminal, or other explicit event") {
            val t1 = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val t2 = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ")
            val combinations = listOf(
                "with-timeout" to listOf(AwaitEventInput.TerminalExited(t1), AwaitEventInput.Timeout(5_000L)),
                "two-terminals" to listOf(AwaitEventInput.TerminalExited(t1), AwaitEventInput.TerminalExited(t2)),
                "with-user-message" to listOf(AwaitEventInput.TerminalExited(t1), AwaitEventInput.UserMessage),
            )
            for ((label, events) in combinations) {
                val observer = FakeTerminalLifecycleObserver(
                    mapOf(
                        t1 to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running),
                        t2 to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running),
                    ),
                )
                var requests = 0
                val session = openAwaitLintSession(
                    observer = observer,
                    client = mockOpenAiClient {
                        createResponse {
                            requests++
                            awaitEventResponse(
                                id = "resp-$label",
                                calls = listOf("call-$label" to AwaitEventArguments(events = events, name = "Wait $label")),
                            )
                        }
                    },
                )
                session.runtime.appendUserMessage(listOf(ContentItem.InputText("Run $label")))
                session.runtime.resume()

                assertEquals(1, requests, label)
                val pending = assertIs<KodexAgentStateValue.ToolPending>(session.runtime.state.value)
                val awaitPending = assertIs<PendingAwait>(pending.events.single())
                assertEquals("call-$label", awaitPending.callId)
                if (label == "with-timeout") {
                    assertNotNull(awaitPending.armedForAgentId)
                }
                assertNull(session.runtime.runningTurn.value)
            }
        }

        test("reports unknown opaque terminal_id before single-terminal lint") {
            val missing = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val observer = FakeTerminalLifecycleObserver(emptyMap())
            var requests = 0
            val session = openAwaitLintSession(
                observer = observer,
                client = mockOpenAiClient {
                    createResponse {
                        when (++requests) {
                            1 -> awaitEventResponse(
                                id = "resp-1",
                                calls = listOf("call-missing" to AwaitEventArguments(
                                    events = listOf(AwaitEventInput.TerminalExited(missing)),
                                    name = "Wait for missing terminal",
                                )),
                            )
                            else -> assistantDoneResponse("resp-$requests", "Handled missing terminal")
                        }
                    }
                },
            )
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("Wait missing")))
            session.runtime.resume()

            assertEquals(2, requests)
            val awaitCommit = session.storage.getCommitsIn(0..session.runtime.latestIndex.value, AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableAwait>()
                .single { it.callId == "call-missing" }
            val failure = assertIs<StableAwaitEventResult.Failure>(awaitCommit.result)
            assertEquals("Unknown or expired terminal ID: ${missing.value}", failure.message)
        }

        test("parallel awaits fail only the unguarded single-terminal call while keeping the bounded call parked") {
            val t1 = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val t2 = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ")
            val observer = FakeTerminalLifecycleObserver(
                mapOf(
                    t1 to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running),
                    t2 to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running),
                ),
            )
            var requests = 0
            val session = openAwaitLintSession(
                observer = observer,
                client = mockOpenAiClient {
                    createResponse {
                        requests++
                        awaitEventResponse(
                            id = "resp-1",
                            calls = listOf(
                                "call-unguarded" to AwaitEventArguments(
                                    events = listOf(AwaitEventInput.TerminalExited(t1)),
                                    name = "Unguarded wait",
                                ),
                                "call-bounded" to AwaitEventArguments(
                                    events = listOf(
                                        AwaitEventInput.TerminalExited(t2),
                                        AwaitEventInput.Timeout(5_000L),
                                    ),
                                    name = "Bounded wait",
                                ),
                            ),
                        )
                    }
                },
            )
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("Wait in parallel")))
            session.runtime.resume()

            assertEquals(1, requests)
            val failed = session.storage.getCommitsIn(0..session.runtime.latestIndex.value, AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableAwait>()
                .single { it.callId == "call-unguarded" }
            val failure = assertIs<StableAwaitEventResult.Failure>(failed.result)
            assertEquals(
                "Awaiting only terminal ${t1.value} can wait indefinitely. Add a timeout event.",
                failure.message,
            )
            val pending = assertIs<KodexAgentStateValue.ToolPending>(session.runtime.state.value)
            val remaining = assertIs<PendingAwait>(pending.events.single())
            assertEquals("call-bounded", remaining.callId)
            assertNotNull(remaining.armedForAgentId)
        }

        test("prefers queued steer over single-terminal lint") {
            val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val observer = FakeTerminalLifecycleObserver(
                mapOf(terminal to AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running)),
            )
            var requests = 0
            val session = openAwaitLintSession(
                observer = observer,
                client = mockOpenAiClient {
                    createResponse {
                        requests++
                        assistantDoneResponse("resp-$requests", "Consumed steer")
                    }
                },
            )
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("Initial")))
            session.runtime.modify { storage ->
                storage.commit(
                    UnstableSnapshot(
                        listOf(
                            PendingAwait(
                                callId = "call-preexisting",
                                arguments = AwaitEventArguments(
                                    events = listOf(AwaitEventInput.TerminalExited(terminal)),
                                    name = "Preexisting wait",
                                ),
                            ),
                        ),
                    ),
                )
            }
            session.runtime.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Wake up")))))
            session.runtime.resume()

            assertEquals(1, requests)
            val awaitCommit = session.storage.getCommitsIn(0..session.runtime.latestIndex.value, AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableAwait>()
                .single { it.callId == "call-preexisting" }
            assertIs<StableAwaitEventResult.Output>(awaitCommit.result)
        }
    }
}

private class FakeTerminalLifecycleObserver(
    initialTerminals: Map<EnvironmentTerminalRef, AwaitLifecycleObserver.Terminal>,
) : AwaitLifecycleObserver {
    private val terminals = MutableStateFlow(initialTerminals)

    override suspend fun terminal(id: EnvironmentTerminalRef): AwaitLifecycleObserver.Terminal? = terminals.value[id]

    override suspend fun agent(id: AgentId): AwaitLifecycleObserver.Agent? = null

    override fun observeTerminal(id: EnvironmentTerminalRef): Flow<AwaitLifecycleObserver.Terminal?> =
        terminals.map { it[id] }

    override fun observeAgent(id: AgentId): Flow<AwaitLifecycleObserver.Agent?> = flowOf(null)
}

private suspend fun CoroutineScope.openAwaitLintSession(
    observer: AwaitLifecycleObserver,
    client: OpenAiClient,
    settings: KodexAgentSettings = KodexAgentSettings(
        cwd = AgentCwd(TestDaemonId, "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
    ),
): KodexAgentSession {
    val repository = (this + AwaitLifecycleObserverContext(observer)).InMemoryKodexSessionRepository(
        testKodexAgentDependencies(client),
    )
    return repository.open(repository.create(settings.cwd, settings.runner.providerConfig)).also { session ->
        session.runtime.modify { it.initialize(settings) }
    }
}

private fun awaitEventResponse(
    id: String,
    calls: List<Pair<String, AwaitEventArguments>>,
): Flow<ResponsesStreamEvent> = flowOf(
    *calls.mapIndexed { index, (callId, arguments) ->
        ResponsesStreamEvent.OutputItemDone(
            outputIndex = index.toLong(),
            item = ResponseItem.FunctionCall(
                name = "await_event",
                callId = callId,
                arguments = Json.encodeToString(arguments),
            ),
        )
    }.toTypedArray(),
    ResponsesStreamEvent.Completed(Response(id = id, endTurn = false)),
)

private fun assistantDoneResponse(id: String, text: String): Flow<ResponsesStreamEvent> = flowOf(
    ResponsesStreamEvent.OutputItemDone(
        outputIndex = 0,
        item = ResponseItem.Message(
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText(text)),
        ),
    ),
    ResponsesStreamEvent.Completed(Response(id = id, endTurn = true)),
)
