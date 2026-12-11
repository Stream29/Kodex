package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpRecoveryContinuationPrompt
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.backend.InMemoryAcpClientConfigStore
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.impl.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
val acpWatchdogEndToEndRecoveryTest by testSuite {
    test("end-to-end: mid-turn disconnect and offline retry recover via TurnWatchdog continuation prompt, and explicit Stop retires") {
        runTest {
            val agentId = AgentId(480)
            val envOnline = AtomicBoolean(true)
            val currentTransport = AtomicReference<EndToEndAcpTransport?>(null)
            val promptsSeen = mutableListOf<Pair<String, List<String>>>()
            val firstPromptStreaming = CompletableDeferred<Unit>()
            val stopPromptStreaming = CompletableDeferred<Unit>()
            var promptAttempt = 0

            val envProvider = object : AcpEnvironmentBridgeProvider {
                private fun descriptor() = AcpEnvironmentDescriptor(
                    environmentId = "env-e2e",
                    displayName = "MacBook",
                    online = envOnline.get(),
                    agyAcp = true,
                    generation = 1L,
                )

                override fun listAcpEnvironments() = listOf(descriptor())
                override fun resolveEnvironmentByName(name: String) = descriptor().takeIf { it.displayName == name }
                override fun resolveEnvironmentById(environmentId: String) = descriptor().takeIf { it.environmentId == environmentId }

                override suspend fun openTransport(
                    environmentId: String,
                    command: String,
                    args: List<String>,
                    agentId: AgentId?,
                ): Pair<Long, AcpTransport> {
                    val transport = EndToEndAcpTransport(
                        onPrompt = { sid, texts, emitUpdate ->
                            promptsSeen += sid to texts
                            when (++promptAttempt) {
                                1 -> {
                                    emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Working..."}}""")
                                    firstPromptStreaming.complete(Unit)
                                    null // Hang until simulated disconnect.
                                }
                                2 -> {
                                    emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Recovered cleanly."}}""")
                                    "end_turn"
                                }
                                else -> {
                                    emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Running before Stop..."}}""")
                                    stopPromptStreaming.complete(Unit)
                                    null // Hang until explicit Stop.
                                }
                            }
                        },
                    )
                    currentTransport.set(transport)
                    return 1L to transport
                }
            }

            val configStore = InMemoryAcpClientConfigStore()
            val configService = AcpClientConfigService(backgroundScope, configStore, envProvider)
            configService.upsertClientConfig("agy-cfg", "Agy", "env-e2e", "agy", listOf("acp"), emptyMap())

            val initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-e2e", "/repo"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
            )
            val storage = InMemoryKodexAgentStorage(initialSettings, agentId = agentId)
            storage.seedCommits(StableContinuation(
                ContinuationCursor.Acp("agy-cfg", initialSettings.cwd, "ext-e2e"), storage.cacheNonce(),
            ))
            val leaseTtlMs = 500L
            val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
            val client = mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse()) } }
            val modelCatalog = ownedOpenAiModelCatalog(client = client)
            val state = KodexAgentState(
                storage = storage,
                answerAskUser = { _, _ -> error("Unused in ACP recovery") },
            )
            val bridges = DefaultAcpBridgeRegistry(
                scope = backgroundScope,
                configService = configService,
                envProvider = envProvider,
                storageForAgent = { id -> storage.also { check(id == agentId) } },
                injectKodexSystemPrompt = false,
            )
            val dependencies = KodexAgentDependencies(
                client = client,
                modelCatalog = modelCatalog,
                contextSettings = TestAgentContextSettings,
                shellSettings = MutableStateFlow<ShellSettings>(object : ShellSettings {
                    override val shell: Shell = Shell(ShellType.Sh, Path("/bin/sh"))
                }).asStateFlow(),
                turnStore = turnStore,
                clock = object : Clock {
                    override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                },
                toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedUnifiedExecClient() },
                acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
            )
            val events = backgroundScope.InMemoryKodexSessionRepository(dependencies).eventRouter
            val runtime = state.buildMasterAgentRuntime(
                dependencies = dependencies,
                eventRouter = events,
                turnStore = turnStore,
                recoverInterruptedTurns = true,
                acpBridgeRegistry = bridges,
            )

            suspend fun inspectInMemorySnapshot(id: AgentId): TurnAgentSnapshot? {
                if (id != agentId) return null
                val frontier = storage.currentMainTrackFrontier()
                val isLegallyParked = when (storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)) {
                    AgentState.Empty, AgentState.AssistantFinal, is AgentState.AwaitPending, AgentState.Compacted -> true
                    AgentState.UserMessage, AgentState.AssistantCommentary, is AgentState.ToolPending, AgentState.ToolCompleted -> false
                }
                return TurnAgentSnapshot(frontier, isLegallyParked)
            }

            suspend fun steer(command: String, text: String) {
                turnStore.enqueueControl(agentId, TurnControl.Steer(
                    command, storage.currentHead().revertClock, listOf(StableUserMessage(listOf(ContentItem.InputText(text)))),
                ))
            }

            val watchdog = TurnWatchdog(turnStore = turnStore, inspectAgent = ::inspectInMemorySnapshot)
            try {
                // 1. Start ACP turn and disconnect the bridge mid-turn while marking the environment offline.
                steer("initial", "Deploy v0.12.1")
                val initialTurn = launch {
                    assertFailsWith<RecoverableTurnInterruptionException> {
                        runtime.drainControls()
                    }
                }
                firstPromptStreaming.await()
                envOnline.set(false)
                currentTransport.get()?.close()
                initialTurn.join()

                // Timeline must remain non-terminal so Watchdog schedules recovery.
                assertFalse(checkNotNull(inspectInMemorySnapshot(agentId)).isLegallyParked)

                // 2. Watchdog sweep #1 while environment is STILL offline -> enqueues Resume, attempt fails recoverably and re-arms Watchdog.
                advanceTimeBy(leaseTtlMs + 1)
                assertEquals(1, watchdog.reconcileExpired())
                val obligation = assertIs<TurnControl.Resume>(turnStore.listControlsWithVersion(agentId).commands.single())
                assertEquals(storage.currentMainTrackFrontier().mainTrackIndex, obligation.interruptedAtIndex)
                assertFailsWith<RecoverableTurnInterruptionException> {
                    runtime.drainControls()
                }
                assertFalse(checkNotNull(inspectInMemorySnapshot(agentId)).isLegallyParked)

                // 3. Environment comes back online -> Watchdog sweep #2 enqueues Resume -> continuation prompt completes the turn.
                envOnline.set(true)
                advanceTimeBy(leaseTtlMs + 1)
                assertEquals(1, watchdog.reconcileExpired())
                runtime.drainControls()

                assertEquals(2, promptsSeen.size)
                assertEquals("ext-e2e" to listOf("Deploy v0.12.1"), promptsSeen[0])
                assertEquals("ext-e2e" to listOf(AcpRecoveryContinuationPrompt), promptsSeen[1])
                assertTrue(checkNotNull(inspectInMemorySnapshot(agentId)).isLegallyParked)
                val finalAnswer = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                    .map { it.commit }
                    .filterIsInstance<StableAssistantMessage>()
                    .last { it.phase == MessagePhase.FinalAnswer }
                assertEquals("Recovered cleanly.", (finalAnswer.content.single() as ContentItem.OutputText).text)

                // 4. Explicit Stop retires the lease without recovering the unfinished prompt.
                steer("stop", "Long turn to cancel")
                val stoppedTurn = launch {
                    try {
                        runtime.drainControls()
                    } catch (_: CancellationException) {
                        // Expected on explicit Stop.
                    }
                }
                stopPromptStreaming.await()
                val leaseId = assertIs<TurnState.Active>(turnStore.getTurnState(agentId)).leaseId
                assertEquals(StopResult.Requested, turnStore.signalCancel(agentId, expectedLeaseId = leaseId))
                stoppedTurn.join()

                assertEquals(TurnState.NotActive, turnStore.getTurnState(agentId))
                advanceTimeBy(leaseTtlMs + 1)
                assertEquals(0, watchdog.reconcileExpired())
                assertTrue(turnStore.listControlsWithVersion(agentId).commands.isEmpty())
                assertEquals(3, promptsSeen.size)
            } finally {
                bridges.close()
                dependencies.close()
                turnStore.close()
            }
        }
    }
}

private class EndToEndAcpTransport(
    private val onPrompt: suspend (
        sessionId: String,
        texts: List<String>,
        emitUpdate: suspend (String, String) -> Unit,
    ) -> String?,
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    override val bridgeId: String = "e2e-watchdog-acp"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = message.getValue("method").jsonPrimitive.content
        val id = message["id"] ?: return
        when (method) {
            "initialize" -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", AcpContractJson.parseToJsonElement("""{"agentCapabilities":{}}"""))
                }.toString(),
            )
            "session/resume", "session/load", "session/new" -> {
                val sid = message["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content ?: "ext-e2e"
                incoming.send(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        put("result", AcpContractJson.parseToJsonElement("""{"sessionId":"$sid","configOptions":[]}"""))
                    }.toString(),
                )
            }
            "session/set_config_option" -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", AcpContractJson.parseToJsonElement("""{"configOptions":[]}"""))
                }.toString(),
            )
            "session/prompt" -> {
                val params = message.getValue("params").jsonObject
                val sid = params.getValue("sessionId").jsonPrimitive.content
                val texts = (params["prompt"] as? JsonArray).orEmpty().mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
                val stopReason = onPrompt(sid, texts) { updateSid, updateJson ->
                    incoming.send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("method", "session/update")
                            put(
                                "params",
                                buildJsonObject {
                                    put("sessionId", updateSid)
                                    put("update", AcpContractJson.parseToJsonElement(updateJson))
                                },
                            )
                        }.toString(),
                    )
                }
                if (stopReason != null) {
                    incoming.send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", AcpContractJson.parseToJsonElement("""{"stopReason":"$stopReason"}"""))
                        }.toString(),
                    )
                }
            }
        }
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}

private class UnusedUnifiedExecClient : UnifiedExecClient {
    override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, UnifiedExecProcessSession>> = MutableStateFlow(emptyMap())
    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput =
        error("Unused in ACP E2E recovery test")
    override fun close() = Unit
}
