package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.backend.InMemoryAcpClientConfigStore
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.impl.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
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
                ContinuationCursor.Acp("agy-cfg", initialSettings.cwd, "ext-e2e", lastDispatchedCommitIndex = 0),
                storage.cacheNonce(),
            ))
            val leaseTtlMs = 500L
            val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
            val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
            val modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")))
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
                monotonicTimeMs = { testScheduler.currentTime },
            )
            val dependencies = KodexAgentDependencies(
                client = client,
                modelCatalog = modelCatalog,
                contextSettings = TestAgentContextSettings,
                turnStore = turnStore,
                clock = object : Clock {
                    override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                },
                toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
            )
            val runtime = state.buildMasterAgentRuntime(
                dependencies = dependencies,
                turnStore = turnStore,
                recoverInterruptedTurns = true,
                acpBridgeRegistry = bridges,
            )

            suspend fun inspectInMemorySnapshot(id: AgentId): TurnAgentSnapshot? {
                return if (id == agentId) storage.watchdogSnapshot() else null
            }

            suspend fun steer(command: String, text: String) {
                turnStore.enqueueControl(agentId, TurnControl.Steer(
                    command, storage.currentHead().revertClock, listOf(StableUserMessage(listOf(ContentItem.InputText(text)))),
                ))
            }

            val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { entry -> inspectInMemorySnapshot(entry.agentId) })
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
                assertEquals(WatchdogAgentPhase.NeedsResume, checkNotNull(inspectInMemorySnapshot(agentId)).phase)

                // 2. Watchdog sweep #1 while environment is STILL offline -> enqueues Resume, attempt fails recoverably and re-arms Watchdog.
                advanceTimeBy(leaseTtlMs + 1)
                assertEquals(1, watchdog.reconcileExpired())
                val obligation = assertIs<TurnControl.Resume>(turnStore.listControlsWithVersion(agentId).commands.single())
                assertEquals(storage.currentMainTrackFrontier().mainTrackIndex, obligation.interruptedAtIndex)
                assertFailsWith<RecoverableTurnInterruptionException> {
                    runtime.drainControls()
                }
                assertEquals(WatchdogAgentPhase.NeedsResume, checkNotNull(inspectInMemorySnapshot(agentId)).phase)

                // 3. Environment comes back online -> Watchdog sweep #2 enqueues Resume -> continuation prompt completes the turn.
                envOnline.set(true)
                advanceTimeBy(leaseTtlMs + 1)
                assertEquals(1, watchdog.reconcileExpired())
                runtime.drainControls()

                assertEquals(2, promptsSeen.size)
                assertEquals("ext-e2e" to listOf("Deploy v0.12.1"), promptsSeen[0])
                assertEquals(
                    "ext-e2e" to listOf("Connection was briefly interrupted; continue your previous task in the conversation's language."),
                    promptsSeen[1],
                )
                assertEquals(WatchdogAgentPhase.Parked, checkNotNull(inspectInMemorySnapshot(agentId)).phase)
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

    test("#2728: agy credits alert parks in Error; switching to Responses permits an explicit clean Resume") {
        runTest {
            val agentId = AgentId(2728)
            val userText = "Continue the original task."
            val input = StableUserMessage(listOf(ContentItem.InputText(userText)))
            val alert = "\n⚠ Your AI credits balance is too low to continue.\n"
            val finalText = "Resumed the original task."
            val provider = ProviderExecutionTarget(
                "test-provider", ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2,
            )
            val acpPrompts = mutableListOf<List<String>>()
            val responsesRequests = mutableListOf<ResponsesApiRequest>()
            val generation = 1L
            val descriptor = AcpEnvironmentDescriptor("env-e2e", "MacBook", online = true, generation = generation)
            val envProvider = object : AcpEnvironmentBridgeProvider {
                override fun listAcpEnvironments() = listOf(descriptor)
                override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }

                override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
                    generation to EndToEndAcpTransport { sid, texts, emitUpdate ->
                        acpPrompts += texts
                        emitUpdate(sid, buildJsonObject {
                            put("sessionUpdate", "agent_message_chunk")
                            put("content", buildJsonObject {
                                put("type", "text")
                                put("text", alert)
                            })
                        }.toString())
                        "end_turn"
                    }
            }
            val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
            configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", listOf("acp"), emptyMap())
            val settings = KodexAgentSettings(
                cwd = AgentCwd(descriptor.environmentId, "/repo"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
            )
            val storage = InMemoryKodexAgentStorage(settings, agentId = agentId)
            val leaseTtlMs = 500L
            val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
            val client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                createResponseWithTarget { request, _, target ->
                    assertEquals(provider.target, target)
                    responsesRequests += request
                    val message = ResponseItem.Message(
                        id = ResponseItemId("resume-final-message"),
                        role = MessageRole.Assistant,
                        content = listOf(ContentItem.OutputText(finalText)),
                        phase = MessagePhase.FinalAnswer,
                    )
                    flowOf(
                        ResponsesStreamEvent.OutputItemAdded(0, message.copy(content = emptyList())),
                        ResponsesStreamEvent.OutputItemDone(0, message),
                        ResponsesStreamEvent.Completed(Response(id = "resume-final-response", endTurn = true)),
                    )
                }
            }
            val bridges = DefaultAcpBridgeRegistry(
                scope = backgroundScope,
                configService = configService,
                envProvider = envProvider,
                storageForAgent = { id -> storage.also { check(id == agentId) } },
                injectKodexSystemPrompt = false,
                monotonicTimeMs = { testScheduler.currentTime },
            )
            val dependencies = KodexAgentDependencies(
                client = client,
                modelCatalog = ownedProviderModelCatalog(client, ProviderCatalogConfig(provider.providerId, provider.target)),
                providerResolver = { id -> provider.takeIf { it.providerId == id } },
                contextSettings = TestAgentContextSettings,
                turnStore = turnStore,
                clock = object : Clock {
                    override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                },
                toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
            )
            val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused in alert recovery") })
                .buildMasterAgentRuntime(
                    dependencies = dependencies,
                    turnStore = turnStore,
                    recoverInterruptedTurns = true,
                    acpBridgeRegistry = bridges,
                )
            val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { entry ->
                if (entry.agentId == agentId) storage.watchdogSnapshot() else null
            })
            suspend fun currentState(): AgentState = storage.currentMainTrackFrontier().let {
                storage.getStateAt(it.revertClock, it.mainTrackIndex)
            }
            try {
                turnStore.enqueueControl(agentId, TurnControl.Steer("initial", storage.currentHead().revertClock, listOf(input)))
                val failure = assertFailsWith<IllegalStateException> { runtime.drainControls() }
                assertEquals(alert.trim(), failure.message)
                assertEquals(listOf(listOf(userText)), acpPrompts)

                val failedHead = storage.latestIndex()
                val failedHistory = storage.getCommitsIn(0..failedHead, AgentCommitType.All).map { it.commit }
                assertEquals(StableError(alert.trim()), failedHistory.filterIsInstance<StableError>().single())
                assertTrue(failedHistory.none { it is StableAssistantMessage })
                assertEquals(AgentState.Error, currentState())
                assertEquals(WatchdogAgentPhase.Parked, storage.watchdogSnapshot().phase)
                advanceTimeBy(leaseTtlMs + 1)
                assertEquals(0, watchdog.reconcileExpired())
                assertTrue(turnStore.listControlsWithVersion(agentId).commands.isEmpty())

                val model = OpenAiModelId("test-model")
                turnStore.enqueueControl(agentId, TurnControl.ReconfigureExecution(
                    "switch-to-responses",
                    storage.currentHead().revertClock,
                    ExecutionConfigurationIntent.Patch.Runner(ExecutionRunnerTarget.Responses(model, providerId = provider.providerId)),
                ))
                runtime.drainControls()
                assertEquals(AgentState.Error, currentState())
                assertTrue(responsesRequests.isEmpty())
                val switchCommits = storage.getCommitsIn((failedHead + 1)..storage.latestIndex(), AgentCommitType.All).map { it.commit }
                val switchedSettings = switchCommits.filterIsInstance<KodexAgentSettings>().single()
                val switchedProvider = assertIs<AgentRunnerSettings.Responses>(switchedSettings.runner).providerConfig
                assertEquals(provider.providerId, switchedProvider.providerId)
                assertEquals(model, switchedProvider.model)
                assertEquals(StableContinuationInvalid("switch_llm"), switchCommits.filterIsInstance<StableContinuationInvalid>().single())

                turnStore.enqueueControl(agentId, TurnControl.Resume("resume", storage.currentHead().revertClock))
                runtime.drainControls()
                val replay = responsesRequests.single().input
                val userMessages = replay.filterIsInstance<ResponseItem.Message>().filter { message ->
                    message.role == MessageRole.User &&
                        message.content.none { item -> item is ContentItem.InputText && "<environment_context>" in item.text }
                }
                assertEquals(input.content, userMessages.single().content)
                assertTrue(replay.none { "⚠" in it.toString() || "StableError" in it.toString() })
                assertEquals(AgentState.AssistantFinal, currentState())
                val final = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                    .map { it.commit }.filterIsInstance<StableAssistantMessage>().single()
                assertEquals(MessagePhase.FinalAnswer, final.phase)
                assertEquals(listOf(ContentItem.OutputText(finalText)), final.content)
            } finally {
                bridges.close()
                dependencies.close()
                turnStore.close()
            }
        }
    }

    test("agy empty catalog recovers once in-turn; persistent empty catalog and online timeout settle single StableError with zero Watchdog spin and preserve D1/D5 boundaries") {
        runTest {
            // Part 1: Resumed agy session with valid watermark w -> consecutive empty catalog settles single StableError,
            // zero Watchdog recovery across multiple leases, cursor w preserved; subsequent Resume catches up I(w, h).
            run {
                val agentId = AgentId(2849)
                var openIndex = 0
                val promptsSeen = mutableListOf<Pair<String, List<String>>>()
                val descriptor = AcpEnvironmentDescriptor("env-e2e", "MacBook", online = true, generation = 1L)
                val envProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments() = listOf(descriptor)
                    override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> {
                        val attempt = ++openIndex
                        val openOptions = if (attempt <= 2) "[]" else HealthyE2eAgyConfigOptionsJson
                        return 1L to EndToEndAcpTransport(
                            openConfigOptionsJson = openOptions,
                            setConfigOptionsJson = openOptions,
                            onPrompt = { sid, texts, emitUpdate ->
                                promptsSeen += sid to texts
                                emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Caught up cleanly."}}""")
                                "end_turn"
                            },
                        )
                    }
                }
                val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
                configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", listOf("acp"), emptyMap())
                val initialSettings = KodexAgentSettings(
                    cwd = AgentCwd(descriptor.environmentId, "/repo"),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
                )
                val storage = InMemoryKodexAgentStorage(initialSettings, agentId = agentId)
                storage.seedCommits(
                    StableContinuation(
                        ContinuationCursor.Acp("agy-cfg", initialSettings.cwd, "ext-e2e-resume", lastDispatchedCommitIndex = 0),
                        storage.cacheNonce(),
                    ),
                )
                val leaseTtlMs = 500L
                val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
                val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
                val bridges = DefaultAcpBridgeRegistry(
                    scope = backgroundScope,
                    configService = configService,
                    envProvider = envProvider,
                    storageForAgent = { id -> storage.also { check(id == agentId) } },
                    injectKodexSystemPrompt = false,
                    monotonicTimeMs = { testScheduler.currentTime },
                )
                val dependencies = KodexAgentDependencies(
                    client = client,
                    modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))),
                    contextSettings = TestAgentContextSettings,
                    turnStore = turnStore,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                    },
                    toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                    acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
                )
                val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused") })
                    .buildMasterAgentRuntime(
                        dependencies = dependencies,
                        turnStore = turnStore,
                        recoverInterruptedTurns = true,
                        acpBridgeRegistry = bridges,
                    )
                val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { entry ->
                    if (entry.agentId == agentId) storage.watchdogSnapshot() else null
                })
                try {
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.Steer(
                            "msg-1",
                            storage.currentHead().revertClock,
                            listOf(StableUserMessage(listOf(ContentItem.InputText("Original unsent input")))),
                        ),
                    )
                    val failure = assertFailsWith<IllegalStateException> { runtime.drainControls() }
                    assertFalse(failure is RecoverableTurnInterruptionException)
                    assertEquals(2, openIndex, "Must open at most 1 extra bridge for empty catalog")
                    assertTrue(promptsSeen.isEmpty(), "Zero prompt may be sent on exhausted empty catalog")

                    val history = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
                    val errorCommit = history.filterIsInstance<StableError>().single()
                    assertTrue("2 attempts" in errorCommit.message, errorCommit.message)
                    assertTrue(history.none { it is StableContinuationInvalid }, "Empty catalog must not invalidate w")
                    assertEquals(TurnState.NotActive, turnStore.getTurnState(agentId))
                    assertEquals(WatchdogAgentPhase.Parked, storage.watchdogSnapshot().phase)

                    // Advance across multiple lease TTLs: Watchdog MUST NOT enqueue Resume or open new bridges.
                    repeat(4) {
                        advanceTimeBy(leaseTtlMs + 1)
                        assertEquals(0, watchdog.reconcileExpired())
                    }
                    assertEquals(2, openIndex)
                    assertTrue(turnStore.listControlsWithVersion(agentId).commands.isEmpty())

                    // D1/D5: Explicit Resume after agy recovers delivers I(w, h) = ["Original unsent input"] on same s!
                    turnStore.enqueueControl(agentId, TurnControl.Resume("resume-after-recovery", storage.currentHead().revertClock))
                    runtime.drainControls()
                    assertEquals(3, openIndex)
                    assertEquals(listOf("ext-e2e-resume" to listOf("Original unsent input")), promptsSeen)
                    assertEquals(WatchdogAgentPhase.Parked, storage.watchdogSnapshot().phase)
                } finally {
                    bridges.close()
                    dependencies.close()
                    turnStore.close()
                }
            }

            // Part 2: Cold session (no prior valid w) -> online 45 s cold-attach budget exhaustion settles single StableError,
            // zero Watchdog recovery, and D5 Error stop boundary prevents blind replay of pre-Error input on Resume.
            run {
                val agentId = AgentId(2829)
                var openIndex = 0
                val promptsSeen = mutableListOf<Pair<String, List<String>>>()
                val descriptor = AcpEnvironmentDescriptor("env-e2e", "MacBook", online = true, generation = 1L)
                val envProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments() = listOf(descriptor)
                    override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> {
                        val attempt = ++openIndex
                        return 1L to EndToEndAcpTransport(
                            openConfigOptionsJson = if (attempt == 1) "[]" else HealthyE2eAgyConfigOptionsJson,
                            setConfigOptionsJson = HealthyE2eAgyConfigOptionsJson,
                            onOpen = {
                                when (attempt) {
                                    1 -> {
                                        delay(20.seconds)
                                        false
                                    }
                                    2 -> true // Hang attempt 2 until 45 s total monotonic budget expires (25 s remaining < 30 s RPC timeout)
                                    else -> false
                                }
                            },
                            onPrompt = { sid, texts, emitUpdate ->
                                promptsSeen += sid to texts
                                emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Resumed cold."}}""")
                                "end_turn"
                            },
                        )
                    }
                }
                val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
                configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", listOf("acp"), emptyMap())
                val initialSettings = KodexAgentSettings(
                    cwd = AgentCwd(descriptor.environmentId, "/repo"),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
                )
                val storage = InMemoryKodexAgentStorage(initialSettings, agentId = agentId)
                val leaseTtlMs = 5_000L
                val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
                val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
                val bridges = DefaultAcpBridgeRegistry(
                    scope = backgroundScope,
                    configService = configService,
                    envProvider = envProvider,
                    storageForAgent = { id -> storage.also { check(id == agentId) } },
                    injectKodexSystemPrompt = false,
                    monotonicTimeMs = { testScheduler.currentTime },
                )
                val dependencies = KodexAgentDependencies(
                    client = client,
                    modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))),
                    contextSettings = TestAgentContextSettings,
                    turnStore = turnStore,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                    },
                    toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                    acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
                )
                val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused") })
                    .buildMasterAgentRuntime(
                        dependencies = dependencies,
                        turnStore = turnStore,
                        recoverInterruptedTurns = true,
                        acpBridgeRegistry = bridges,
                    )
                val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { entry ->
                    if (entry.agentId == agentId) storage.watchdogSnapshot() else null
                })
                try {
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.Steer(
                            "cold-1",
                            storage.currentHead().revertClock,
                            listOf(StableUserMessage(listOf(ContentItem.InputText("Cold pre-error input")))),
                        ),
                    )
                    val draining = launch {
                        val failure = assertFailsWith<IllegalStateException> { runtime.drainControls() }
                        assertFalse(failure is RecoverableTurnInterruptionException)
                    }
                    advanceTimeBy(45.seconds)
                    runCurrent()
                    draining.join()

                    assertEquals(2, openIndex)
                    assertTrue(promptsSeen.isEmpty())
                    val errors = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                        .map { it.commit }
                        .filterIsInstance<StableError>()
                    assertEquals(1, errors.size)
                    assertTrue("45000" in errors.single().message, errors.single().message)
                    assertEquals(WatchdogAgentPhase.Parked, storage.watchdogSnapshot().phase)

                    repeat(3) {
                        advanceTimeBy(leaseTtlMs + 1)
                        assertEquals(0, watchdog.reconcileExpired())
                    }
                    assertEquals(2, openIndex)

                    // D5 cold-start Error stop boundary: explicit Resume does NOT replay pre-Error input directly,
                    // instead supplies bounded SQL history instruction + neutral resume prompt.
                    turnStore.enqueueControl(agentId, TurnControl.Resume("cold-resume", storage.currentHead().revertClock))
                    runtime.drainControls()
                    assertEquals(3, openIndex)
                    val delivered = promptsSeen.single().second
                    assertTrue(delivered.none { "Cold pre-error input" in it }, delivered.toString())
                    assertTrue(delivered.any { "kodex agent sql --stdin" in it }, delivered.toString())
                } finally {
                    bridges.close()
                    dependencies.close()
                    turnStore.close()
                }
            }

            // Part 3: Single-attempt empty catalog recovers cleanly on Attempt 2 within one TurnRunner drain (zero StableError).
            run {
                val agentId = AgentId(2818)
                var openIndex = 0
                val promptsSeen = mutableListOf<Pair<String, List<String>>>()
                val descriptor = AcpEnvironmentDescriptor("env-e2e", "MacBook", online = true, generation = 1L)
                val envProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments() = listOf(descriptor)
                    override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> {
                        val attempt = ++openIndex
                        val openOptions = if (attempt == 1) "[]" else HealthyE2eAgyConfigOptionsJson
                        return 1L to EndToEndAcpTransport(
                            openConfigOptionsJson = openOptions,
                            setConfigOptionsJson = openOptions,
                            onPrompt = { sid, texts, emitUpdate ->
                                promptsSeen += sid to texts
                                emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Recovered in-turn."}}""")
                                "end_turn"
                            },
                        )
                    }
                }
                val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
                configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", listOf("acp"), emptyMap())
                val initialSettings = KodexAgentSettings(
                    cwd = AgentCwd(descriptor.environmentId, "/repo"),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
                )
                val storage = InMemoryKodexAgentStorage(initialSettings, agentId = agentId)
                val turnStore = InMemoryTurnStore(leaseTtlMs = 5_000L, nowMs = { testScheduler.currentTime })
                val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
                val bridges = DefaultAcpBridgeRegistry(
                    scope = backgroundScope,
                    configService = configService,
                    envProvider = envProvider,
                    storageForAgent = { id -> storage.also { check(id == agentId) } },
                    injectKodexSystemPrompt = false,
                    monotonicTimeMs = { testScheduler.currentTime },
                )
                val dependencies = KodexAgentDependencies(
                    client = client,
                    modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))),
                    contextSettings = TestAgentContextSettings,
                    turnStore = turnStore,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                    },
                    toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                    acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
                )
                val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused") })
                    .buildMasterAgentRuntime(
                        dependencies = dependencies,
                        turnStore = turnStore,
                        recoverInterruptedTurns = true,
                        acpBridgeRegistry = bridges,
                    )
                try {
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.Steer(
                            "recover-1",
                            storage.currentHead().revertClock,
                            listOf(StableUserMessage(listOf(ContentItem.InputText("First prompt on fresh agy")))),
                        ),
                    )
                    runtime.drainControls()
                    assertEquals(2, openIndex)
                    assertEquals(listOf("ext-e2e" to listOf("First prompt on fresh agy")), promptsSeen)
                    val history = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
                    assertTrue(history.none { it is StableError })
                    val frontier = storage.currentMainTrackFrontier()
                    assertEquals(AgentState.AssistantFinal, storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
                } finally {
                    bridges.close()
                    dependencies.close()
                    turnStore.close()
                }
            }
        }
    }

    test("agy session/new -32603 recovers once after 100 ms backoff and immediate EOF; exhausted -32603 and online timeouts park in Error without Watchdog spin while still accepting Resume and ReconfigureExecution") {
        runTest {
            val agyInternalMessage = "Failed to start Antigravity conversation"
            val ppsArgs = listOf("acp", "--process-per-session", "--dangerously-skip-permissions")

            // Part 1: Single -32603 followed by immediate EOF recovers in-turn after 100 ms backoff (zero StableError).
            run {
                val agentId = AgentId(26961)
                var openIndex = 0
                val openedArgs = mutableListOf<List<String>>()
                val promptsSeen = mutableListOf<Pair<String, List<String>>>()
                val descriptor = AcpEnvironmentDescriptor("env-e2e", "ThinkPad", online = true, generation = 1L)
                val envProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments() = listOf(descriptor)
                    override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> {
                        val attempt = ++openIndex
                        openedArgs += args
                        return 1L to EndToEndAcpTransport(
                            onOpenSession = { method, id, _, _ ->
                                if (attempt == 1 && method == "session/new") {
                                    fail(id, agyInternalMessage, code = -32603)
                                    finishIncoming()
                                    yield()
                                    yield()
                                    true
                                } else {
                                    false
                                }
                            },
                            onPrompt = { sid, texts, emitUpdate ->
                                promptsSeen += sid to texts
                                emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Recovered from -32603."}}""")
                                "end_turn"
                            },
                        )
                    }
                }
                val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
                configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", ppsArgs, emptyMap())
                val settings = KodexAgentSettings(
                    cwd = AgentCwd(descriptor.environmentId, "/repo/DeviceManagement"),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
                )
                val storage = InMemoryKodexAgentStorage(settings, agentId = agentId)
                val turnStore = InMemoryTurnStore(leaseTtlMs = 5_000L, nowMs = { testScheduler.currentTime })
                val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
                val bridges = DefaultAcpBridgeRegistry(
                    scope = backgroundScope,
                    configService = configService,
                    envProvider = envProvider,
                    storageForAgent = { id -> storage.also { check(id == agentId) } },
                    injectKodexSystemPrompt = false,
                    monotonicTimeMs = { testScheduler.currentTime },
                )
                val dependencies = KodexAgentDependencies(
                    client = client,
                    modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))),
                    contextSettings = TestAgentContextSettings,
                    turnStore = turnStore,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                    },
                    toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                    acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
                )
                val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused") })
                    .buildMasterAgentRuntime(
                        dependencies = dependencies,
                        turnStore = turnStore,
                        recoverInterruptedTurns = true,
                        acpBridgeRegistry = bridges,
                    )
                try {
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.Steer(
                            "msg-recover",
                            storage.currentHead().revertClock,
                            listOf(StableUserMessage(listOf(ContentItem.InputText("Run after cwd switch")))),
                        ),
                    )
                    val draining = launch { runtime.drainControls() }
                    advanceTimeBy(100.milliseconds)
                    runCurrent()
                    draining.join()

                    assertEquals(2, openIndex)
                    assertEquals(listOf(ppsArgs, ppsArgs), openedArgs)
                    assertEquals(listOf("ext-e2e" to listOf("Run after cwd switch")), promptsSeen)
                    val history = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
                    assertTrue(history.none { it is StableError })
                    val frontier = storage.currentMainTrackFrontier()
                    assertEquals(AgentState.AssistantFinal, storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
                } finally {
                    bridges.close()
                    dependencies.close()
                    turnStore.close()
                }
            }

            // Part 2: Two consecutive -32603 errors (both with immediate EOF) settle a single StableError,
            // park in AgentState.Error / WatchdogAgentPhase.Parked with zero Watchdog spin across expired leases,
            // and still accept ReconfigureExecution + Resume afterwards.
            run {
                val agentId = AgentId(26962)
                var openIndex = 0
                val promptsSeen = mutableListOf<Pair<String, List<String>>>()
                val descriptor = AcpEnvironmentDescriptor("env-e2e", "ThinkPad", online = true, generation = 1L)
                val envProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments() = listOf(descriptor)
                    override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> {
                        val attempt = ++openIndex
                        return 1L to EndToEndAcpTransport(
                            onOpenSession = { method, id, _, _ ->
                                if (attempt <= 2 && method == "session/new") {
                                    fail(id, agyInternalMessage, code = -32603)
                                    finishIncoming()
                                    yield()
                                    yield()
                                    true
                                } else {
                                    false
                                }
                            },
                            onPrompt = { sid, texts, emitUpdate ->
                                promptsSeen += sid to texts
                                emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Resumed cleanly after reconfig."}}""")
                                "end_turn"
                            },
                        )
                    }
                }
                val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
                configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", ppsArgs, emptyMap())
                val settings = KodexAgentSettings(
                    cwd = AgentCwd(descriptor.environmentId, "/repo/DeviceManagement"),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
                )
                val storage = InMemoryKodexAgentStorage(settings, agentId = agentId)
                val leaseTtlMs = 500L
                val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
                val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
                val bridges = DefaultAcpBridgeRegistry(
                    scope = backgroundScope,
                    configService = configService,
                    envProvider = envProvider,
                    storageForAgent = { id -> storage.also { check(id == agentId) } },
                    injectKodexSystemPrompt = false,
                    monotonicTimeMs = { testScheduler.currentTime },
                )
                val dependencies = KodexAgentDependencies(
                    client = client,
                    modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))),
                    contextSettings = TestAgentContextSettings,
                    turnStore = turnStore,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                    },
                    toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                    acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
                )
                val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused") })
                    .buildMasterAgentRuntime(
                        dependencies = dependencies,
                        turnStore = turnStore,
                        recoverInterruptedTurns = true,
                        acpBridgeRegistry = bridges,
                    )
                val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { entry ->
                    if (entry.agentId == agentId) storage.watchdogSnapshot() else null
                })
                suspend fun currentState(): AgentState = storage.currentMainTrackFrontier().let {
                    storage.getStateAt(it.revertClock, it.mainTrackIndex)
                }
                try {
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.Steer(
                            "msg-exhaust",
                            storage.currentHead().revertClock,
                            listOf(StableUserMessage(listOf(ContentItem.InputText("Initial request")))),
                        ),
                    )
                    val draining = launch {
                        val failure = assertFailsWith<IllegalStateException> { runtime.drainControls() }
                        assertFalse(failure is RecoverableTurnInterruptionException)
                    }
                    advanceTimeBy(100.milliseconds)
                    runCurrent()
                    draining.join()

                    assertEquals(2, openIndex)
                    assertTrue(promptsSeen.isEmpty())
                    val errors = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                        .map { it.commit }
                        .filterIsInstance<StableError>()
                    assertEquals(1, errors.size)
                    assertTrue("2 attempts" in errors.single().message, errors.single().message)
                    assertTrue("-32603" in errors.single().message, errors.single().message)
                    assertFalse('\u0000' in errors.single().message)
                    assertEquals(AgentState.Error, currentState())
                    assertEquals(WatchdogAgentPhase.Parked, storage.watchdogSnapshot().phase)
                    assertEquals(TurnState.NotActive, turnStore.getTurnState(agentId))

                    repeat(4) {
                        advanceTimeBy(leaseTtlMs + 1)
                        assertEquals(0, watchdog.reconcileExpired())
                    }
                    assertEquals(2, openIndex)
                    assertTrue(turnStore.listControlsWithVersion(agentId).commands.isEmpty())

                    // Parked Error still accepts ReconfigureExecution + Resume.
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.ReconfigureExecution(
                            "reconf-cwd",
                            storage.currentHead().revertClock,
                            ExecutionConfigurationIntent.Patch.WorkingDirectory("/repo/Recovered"),
                        ),
                    )
                    runtime.drainControls()
                    assertEquals(AgentState.Error, currentState())
                    assertEquals(2, openIndex)

                    turnStore.enqueueControl(agentId, TurnControl.Resume("resume-after-exhaust", storage.currentHead().revertClock))
                    runtime.drainControls()
                    assertEquals(3, openIndex)
                    assertEquals(1, promptsSeen.size)
                    assertEquals(AgentState.AssistantFinal, currentState())
                } finally {
                    bridges.close()
                    dependencies.close()
                    turnStore.close()
                }
            }

            // Part 3: Inner 30 s RPC timeout on Attempt 1 AND 45 s total budget timeout on Attempt 2
            // both park in AgentState.Error / WatchdogAgentPhase.Parked with zero Watchdog spin.
            for (scenario in listOf("inner_30s", "outer_45s")) {
                val agentId = AgentId(if (scenario == "inner_30s") 26963 else 26964)
                var openIndex = 0
                val promptsSeen = mutableListOf<Pair<String, List<String>>>()
                val descriptor = AcpEnvironmentDescriptor("env-e2e", "ThinkPad", online = true, generation = 1L)
                val envProvider = object : AcpEnvironmentBridgeProvider {
                    override fun listAcpEnvironments() = listOf(descriptor)
                    override fun resolveEnvironmentByName(name: String) = descriptor.takeIf { it.displayName == name }
                    override fun resolveEnvironmentById(environmentId: String) = descriptor.takeIf { it.environmentId == environmentId }
                    override suspend fun openTransport(
                        environmentId: String,
                        command: String,
                        args: List<String>,
                        agentId: AgentId?,
                    ): Pair<Long, AcpTransport> {
                        val attempt = ++openIndex
                        return 1L to EndToEndAcpTransport(
                            onOpenSession = { method, id, _, _ ->
                                if (method != "session/new") {
                                    false
                                } else if (scenario == "inner_30s") {
                                    attempt == 1 // Hang attempt 1 until inner 30 s RPC timeout
                                } else {
                                    when (attempt) {
                                        1 -> {
                                            delay(20.seconds)
                                            fail(id, agyInternalMessage, code = -32603)
                                            true
                                        }
                                        2 -> true // Hang attempt 2 until 45 s shared budget expires
                                        else -> false
                                    }
                                }
                            },
                            onPrompt = { sid, texts, emitUpdate ->
                                promptsSeen += sid to texts
                                emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Recovered after timeout."}}""")
                                "end_turn"
                            },
                        )
                    }
                }
                val configService = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
                configService.upsertClientConfig("agy-cfg", "Agy", descriptor.environmentId, "agy", ppsArgs, emptyMap())
                val settings = KodexAgentSettings(
                    cwd = AgentCwd(descriptor.environmentId, "/repo"),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
                )
                val storage = InMemoryKodexAgentStorage(settings, agentId = agentId)
                val leaseTtlMs = 5_000L
                val turnStore = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = { testScheduler.currentTime })
                val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
                val bridges = DefaultAcpBridgeRegistry(
                    scope = backgroundScope,
                    configService = configService,
                    envProvider = envProvider,
                    storageForAgent = { id -> storage.also { check(id == agentId) } },
                    injectKodexSystemPrompt = false,
                    monotonicTimeMs = { testScheduler.currentTime },
                )
                val dependencies = KodexAgentDependencies(
                    client = client,
                    modelCatalog = ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))),
                    contextSettings = TestAgentContextSettings,
                    turnStore = turnStore,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
                    },
                    toolSetFactory = { _, _, _ -> emptyList<Tool>() to UnusedSpawnTerminalClient() },
                    acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(id, bridges) },
                )
                val runtime = KodexAgentState(storage = storage, answerAskUser = { _, _ -> error("Unused") })
                    .buildMasterAgentRuntime(
                        dependencies = dependencies,
                        turnStore = turnStore,
                        recoverInterruptedTurns = true,
                        acpBridgeRegistry = bridges,
                    )
                val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { entry ->
                    if (entry.agentId == agentId) storage.watchdogSnapshot() else null
                })
                try {
                    turnStore.enqueueControl(
                        agentId,
                        TurnControl.Steer(
                            "timeout-$scenario",
                            storage.currentHead().revertClock,
                            listOf(StableUserMessage(listOf(ContentItem.InputText("Timeout test $scenario")))),
                        ),
                    )
                    val draining = launch {
                        val failure = assertFailsWith<IllegalStateException> { runtime.drainControls() }
                        assertFalse(failure is RecoverableTurnInterruptionException)
                    }
                    advanceTimeBy(if (scenario == "inner_30s") 30.seconds else 45.seconds)
                    runCurrent()
                    draining.join()

                    val expectedOpens = if (scenario == "inner_30s") 1 else 2
                    assertEquals(expectedOpens, openIndex, scenario)
                    assertTrue(promptsSeen.isEmpty(), scenario)
                    val errors = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                        .map { it.commit }
                        .filterIsInstance<StableError>()
                    assertEquals(1, errors.size, scenario)
                    if (scenario == "outer_45s") {
                        assertTrue("45000" in errors.single().message, errors.single().message)
                    }
                    val frontier = storage.currentMainTrackFrontier()
                    assertEquals(AgentState.Error, storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex), scenario)
                    assertEquals(WatchdogAgentPhase.Parked, storage.watchdogSnapshot().phase, scenario)

                    repeat(3) {
                        advanceTimeBy(leaseTtlMs + 1)
                        assertEquals(0, watchdog.reconcileExpired(), scenario)
                    }
                    assertEquals(expectedOpens, openIndex, scenario)

                    turnStore.enqueueControl(agentId, TurnControl.Resume("resume-$scenario", storage.currentHead().revertClock))
                    runtime.drainControls()
                    assertEquals(expectedOpens + 1, openIndex, scenario)
                    assertEquals(1, promptsSeen.size, scenario)
                } finally {
                    bridges.close()
                    dependencies.close()
                    turnStore.close()
                }
            }
        }
    }
}

private const val HealthyE2eAgyConfigOptionsJson: String =
    """[{"id":"mode","name":"Mode","currentValue":"accept-edits","options":[{"value":"accept-edits","name":"Accept Edits"}]},{"id":"model","name":"Model","currentValue":"gemini-pro","options":[{"value":"gemini-pro","name":"Gemini Pro"}]}]"""

private suspend fun InMemoryKodexAgentStorage.watchdogSnapshot(): TurnAgentSnapshot {
    val frontier = currentMainTrackFrontier()
    val state = getStateAt(frontier.revertClock, frontier.mainTrackIndex)
    val phase = when (state) {
        AgentState.Empty, AgentState.AssistantFinal, is AgentState.AwaitPending, AgentState.Compacted,
        AgentState.Error -> WatchdogAgentPhase.Parked
        is AgentState.ToolPending -> WatchdogAgentPhase.ToolPending
        AgentState.UserMessage, AgentState.AssistantCommentary, AgentState.ToolCompleted -> WatchdogAgentPhase.NeedsResume
    }
    return TurnAgentSnapshot(
        frontier = frontier,
        phase = phase,
        isError = state == AgentState.Error,
        lastErrorTurnClock = lastErrorTurnClock(),
    )
}

private class EndToEndAcpTransport(
    private val openConfigOptionsJson: String = HealthyE2eAgyConfigOptionsJson,
    private val setConfigOptionsJson: String = HealthyE2eAgyConfigOptionsJson,
    private val onOpen: (suspend () -> Boolean)? = null,
    private val onOpenSession: (suspend EndToEndAcpTransport.(method: String, id: JsonElement, sid: String, params: JsonObject) -> Boolean)? = null,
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
                val params = message["params"]?.jsonObject ?: buildJsonObject {}
                val sid = params["sessionId"]?.jsonPrimitive?.content ?: "ext-e2e"
                if (onOpenSession != null && onOpenSession.invoke(this, method, id, sid, params)) return
                if (onOpen != null && onOpen.invoke()) return
                incoming.send(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        put("result", AcpContractJson.parseToJsonElement("""{"sessionId":"$sid","configOptions":$openConfigOptionsJson}"""))
                    }.toString(),
                )
            }
            "session/set_config_option" -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", AcpContractJson.parseToJsonElement("""{"configOptions":$setConfigOptionsJson}"""))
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

    suspend fun fail(id: JsonElement, message: String, code: Int = -32603) {
        incoming.send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put(
                    "error",
                    buildJsonObject {
                        put("code", code)
                        put("message", message)
                    },
                )
            }.toString(),
        )
    }

    fun finishIncoming() {
        incoming.close()
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}

private class UnusedSpawnTerminalClient : SpawnTerminalClient {
    override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> = MutableStateFlow(emptyMap())
    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart =
        error("Unused in ACP E2E recovery test")
    override fun close() = Unit
}
