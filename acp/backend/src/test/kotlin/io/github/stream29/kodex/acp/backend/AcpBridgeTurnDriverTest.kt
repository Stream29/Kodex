package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.currentTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpBridgeTurnDriverTest {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stalledCancelWriteClosesThePromptAttachmentAndFailsRecoverably() = runTest {
        var cancelWrites = 0
        val transport = DriverRecoveryTransport(
            failResumeNotFound = false,
            onCancel = {
                cancelWrites++
                awaitCancellation()
            },
            onPrompt = { _, _, _ -> AcpPromptOutcome.Hang },
        )
        val envProvider = ScriptedAcpEnvironmentProvider(onlineProvider = { true }, transportFactory = { transport })
        val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), envProvider)
        val config = service.upsertClientConfig("test", "ACP fixture", "env-1", "test-acp", emptyList(), emptyMap())
        AcpBridgeHandle(backgroundScope, null, service, envProvider, injectKodexSystemPrompt = false).use { handle ->
            handle.ensureAttached(config, "/repo", "external-acp", emptyMap())
            val before = currentTime
            assertFailsWith<IllegalStateException> {
                handle.prompt("external-acp", listOf(AcpPromptPart.Text("A")), flowOf(Unit)) { true }
            }.also { assertTrue(AcpBridgeHandle.isDisconnectError(it)) }
            assertEquals(3_000L, currentTime - before)
            assertEquals(1, cancelWrites)
            assertFalse(transport.isOpen)
            assertFalse(handle.isAttached)
        }
    }

    @Test
    fun contextUsageNormalizesZeroSizeToNull() {
        assertNull(AcpContextUsage(used = 120L, size = 0L).normalizedContextWindowTokens())
        assertEquals(200_000L, AcpContextUsage(used = 120L, size = 200_000L).normalizedContextWindowTokens())
        assertFailsWith<IllegalArgumentException> { AcpContextUsage(used = -1L, size = 100L) }
        assertFailsWith<IllegalArgumentException> { AcpContextUsage(used = 1L, size = -1L) }
    }

    @Test
    fun formatSteerAsPromptPartsCoversUserMediaAskScheduleSubagentAndTerminalEvents() {
        val parts = formatSteerAsPromptParts(
            listOf(
                StableUserMessage(
                    listOf(
                        ContentItem.InputText("Hello ACP"),
                        ContentItem.InputImage("data:image/png;base64,iVBORw0KGgo="),
                    ),
                ),
                StableAskUserEvent(
                    askId = AskId(3),
                    arguments = RequestUserInputArgs(
                        listOf(RequestUserInputQuestion("q1", "Ship", "Ship now?")),
                    ),
                    response = RequestUserInputResponse(
                        mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                    ),
                ),
                StableScheduleEvent(scheduleId = 9L, description = "Run nightly check"),
                StableSubagentCompletedEvent(childAgentId = AgentId(12)),
                StableTerminalExitedEvent(sessionId = 4, name = "build", command = "gradle test", exitCode = 0),
                StableAgentMessage(
                    author = "/root",
                    recipient = "/root/child",
                    content = listOf(AgentMessageInputContent.InputText("Peer message")),
                ),
            ),
        )

        assertEquals(AcpPromptPart.Text("Hello ACP"), parts[0])
        assertEquals(AcpPromptPart.Image("image/png", "iVBORw0KGgo="), parts[1])
        assertTrue((parts[2] as AcpPromptPart.Text).text.contains("[User answered ask #3]"))
        assertTrue((parts[3] as AcpPromptPart.Text).text.contains("[Scheduled event #9]"))
        assertTrue((parts[4] as AcpPromptPart.Text).text.contains("12"))
        assertTrue((parts[5] as AcpPromptPart.Text).text.contains("Terminal #4 (build) exited with code 0"))
        assertEquals(AcpPromptPart.Text("Peer message"), parts[6])
    }

    @Test
    fun parsesNativeAskAndPlanPayloads() {
        val askObj = AcpContractJson.parseToJsonElement(
            """
            {
              "name": "ask_question",
              "args": {
                "questions": [
                  {
                    "id": "deploy",
                    "header": "Deploy",
                    "question": "Deploy to prod?",
                    "options": ["Yes", {"label": "No", "description": "Wait"}],
                    "is_multi_select": false
                  }
                ]
              }
            }
            """.trimIndent(),
        ).jsonObject
        val askArgs = assertNotNull(askObj.toNativeAskArgs())
        assertEquals(1, askArgs.questions.size)
        assertEquals("deploy", askArgs.questions.single().id)
        assertEquals(listOf("Yes", "No"), askArgs.questions.single().options?.map { it.label })

        val planObj = AcpContractJson.parseToJsonElement(
            """
            {
              "explanation": "Rolling out tests",
              "entries": [
                {"content": "Step A", "status": "completed"},
                {"content": "Step B", "status": "in_progress"},
                {"content": "Step C", "status": "pending"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val plan = assertNotNull(planObj.toUpdatePlanArgs())
        assertEquals("Rolling out tests", plan.explanation)
        assertEquals(
            listOf(
                PlanItemArg("Step A", StepStatus.Completed),
                PlanItemArg("Step B", StepStatus.InProgress),
                PlanItemArg("Step C", StepStatus.Pending),
            ),
            plan.plan,
        )
    }

    @Test
    fun bridgeHandleReusesResumesDetectsExternalMissingAndBlocksAgyModeChange() = runTest {
        val store = InMemoryAcpClientConfigStore()
        var failResumeNotFound = false
        var openedTransports = 0
        val envProvider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
                listOf(AcpEnvironmentDescriptor("env-1", "Dev", online = true, agyAcp = true, generation = 7L))

            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> {
                openedTransports++
                return 7L to HandleTestTransport(failResumeNotFound = failResumeNotFound)
            }
        }
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        val config = service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = AgentId(1),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            val created = assertIs<AcpAttachResult.Created>(
                handle.ensureAttached(config, "/repo", expectedExternalSessionId = null, configOverrides = emptyMap()),
            )
            assertEquals("ext-created", created.externalSessionId)
            assertTrue(handle.isAttached)
            assertEquals(1, openedTransports)

            // Same external session id reuses the open bridge without opening a new transport.
            val reused = assertIs<AcpAttachResult.Reused>(
                handle.ensureAttached(config, "/repo", expectedExternalSessionId = "ext-created", configOverrides = emptyMap()),
            )
            assertEquals("ext-created", reused.externalSessionId)
            assertEquals(1, openedTransports)

            // agy blocks mutating `mode`.
            assertFailsWith<IllegalArgumentException> {
                handle.setConfigOption(config, "/repo", "ext-created", emptyMap(), "mode", "plan")
            }

            // Environment disconnect closes the matching attachment.
            handle.onEnvironmentDisconnected("env-1", generation = 7L)
            assertFalse(handle.isAttached)

            // Missing remote session maps cleanly to ExternalMissing.
            failResumeNotFound = true
            val missing = handle.ensureAttached(config, "/repo", expectedExternalSessionId = "ext-gone", configOverrides = emptyMap())
            assertEquals(AcpAttachResult.ExternalMissing, missing)
            assertFalse(handle.isAttached)
        } finally {
            handle.close()
        }
    }

    @Test
    fun handleEmptySteerResumeResumesExistingSessionWithContinuationPrompt() = runTest {
        val promptsReceived = mutableListOf<Pair<String, List<String>>>()
        val store = InMemoryAcpClientConfigStore()
        val envProvider = ScriptedAcpEnvironmentProvider(
            onlineProvider = { true },
            transportFactory = {
                DriverRecoveryTransport(
                    failResumeNotFound = false,
                    onPrompt = { sid, texts, emitUpdate ->
                        promptsReceived += sid to texts
                        emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Resumed and finished."}}""")
                        AcpPromptOutcome.Reply("end_turn")
                    },
                )
            },
        )
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val initialSettings = KodexAgentSettings(
            environmentId = "env-1",
            cwd = "/repo",
            runner = AgentRunnerSettings.Acp(clientConfigId = "agy-cfg", externalSessionId = "ext-existing"),
        )
        val storage = InMemoryKodexAgentStorage(initialSettings)
        val turnStore = InMemoryTurnStore()
        val state = KodexAgentState(
            client = mockOpenAiClient {},
            storage = storage,
            contextSettings = TestAgentContextSettings,
            turnStore = turnStore,
        )
        val driver = AcpBridgeTurnDriver(
            scope = backgroundScope,
            agentId = AgentId(48),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            state.modify {
                it.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("Finish task X")))))
                it.commit(
                    listOf(
                        StableAssistantMessage(
                            phase = MessagePhase.Commentary,
                            content = listOf(ContentItem.OutputText("Working on step 1")),
                        ),
                    ),
                )
            }

            driver.runTurn(state, MutableStateFlow(emptyList()), hadResumeControl = true)

            assertEquals(1, promptsReceived.size)
            assertEquals("ext-existing", promptsReceived.single().first)
            assertEquals(listOf(AcpRecoveryContinuationPrompt), promptsReceived.single().second)
            val commits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
            assertTrue(commits.none { it.commit is StableTurnAborted })
            val finalMsg = commits.map { it.commit }.filterIsInstance<StableAssistantMessage>()
                .last { it.phase == MessagePhase.FinalAnswer }
            assertEquals("Resumed and finished.", (finalMsg.content.single() as ContentItem.OutputText).text)
        } finally {
            driver.close()
            state.coroutineContext.job.cancelAndJoin()
            turnStore.close()
        }
    }

    @Test
    fun handleEmptySteerResumeRebuildsWithSeedAndContinuationOnExternalMissing() = runTest {
        val promptsReceived = mutableListOf<Pair<String, List<String>>>()
        val store = InMemoryAcpClientConfigStore()
        val envProvider = ScriptedAcpEnvironmentProvider(
            onlineProvider = { true },
            transportFactory = {
                DriverRecoveryTransport(
                    failResumeNotFound = true,
                    createdSessionId = "ext-rebuilt",
                    onPrompt = { sid, texts, emitUpdate ->
                        promptsReceived += sid to texts
                        emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Rebuilt and finished."}}""")
                        AcpPromptOutcome.Reply("end_turn")
                    },
                )
            },
        )
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val initialSettings = KodexAgentSettings(
            environmentId = "env-1",
            cwd = "/repo",
            runner = AgentRunnerSettings.Acp(clientConfigId = "agy-cfg", externalSessionId = "ext-gone"),
        )
        val storage = InMemoryKodexAgentStorage(initialSettings)
        val turnStore = InMemoryTurnStore()
        val state = KodexAgentState(
            client = mockOpenAiClient {},
            storage = storage,
            contextSettings = TestAgentContextSettings,
            turnStore = turnStore,
        )
        val driver = AcpBridgeTurnDriver(
            scope = backgroundScope,
            agentId = AgentId(49),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            state.modify {
                it.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("Original prompt before crash")))))
            }

            driver.runTurn(state, MutableStateFlow(emptyList()), hadResumeControl = true)

            assertEquals(1, promptsReceived.size)
            val (sid, texts) = promptsReceived.single()
            assertEquals("ext-rebuilt", sid)
            assertEquals(2, texts.size)
            assertTrue(texts[0].contains("<context_handoff>"))
            assertTrue(texts[0].contains("Original prompt before crash"))
            assertEquals(AcpRecoveryContinuationPrompt, texts[1])

            val updatedSettings = storage.getSettingsAt(storage.latestIndex())
            assertEquals(1, updatedSettings.windowNumber)
            assertEquals("ext-rebuilt", (updatedSettings.runner as AgentRunnerSettings.Acp).externalSessionId)
            val commits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
            assertTrue(commits.none { it.commit is StableTurnAborted })
        } finally {
            driver.close()
            state.coroutineContext.job.cancelAndJoin()
            turnStore.close()
        }
    }

    @Test
    fun cancellationDuringStreamingFlushesAndHealsWithoutCommittingTurnAborted() = runTest {
        val promptStarted = CompletableDeferred<Unit>()
        val cancelObserved = CompletableDeferred<String>()
        val store = InMemoryAcpClientConfigStore()
        val envProvider = ScriptedAcpEnvironmentProvider(
            onlineProvider = { true },
            transportFactory = {
                DriverRecoveryTransport(
                    failResumeNotFound = false,
                    onCancel = { sid -> cancelObserved.complete(sid) },
                    onPrompt = { sid, _, emitUpdate ->
                        emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Partial before shutdown"}}""")
                        emitUpdate(sid, """{"sessionUpdate":"tool_call","toolCallId":"tc-1","title":"Run tests","status":"in_progress"}""")
                        promptStarted.complete(Unit)
                        AcpPromptOutcome.Hang
                    },
                )
            },
        )
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val initialSettings = KodexAgentSettings(
            environmentId = "env-1",
            cwd = "/repo",
            runner = AgentRunnerSettings.Acp(clientConfigId = "agy-cfg", externalSessionId = "ext-live"),
        )
        val storage = InMemoryKodexAgentStorage(initialSettings)
        val turnStore = InMemoryTurnStore()
        val state = KodexAgentState(
            client = mockOpenAiClient {},
            storage = storage,
            contextSettings = TestAgentContextSettings,
            turnStore = turnStore,
        )
        val driver = AcpBridgeTurnDriver(
            scope = backgroundScope,
            agentId = AgentId(50),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Start long task")))))
            val job = launch {
                driver.runTurn(state, MutableStateFlow(emptyList()), hadResumeControl = false)
            }
            promptStarted.await()
            job.cancelAndJoin()

            assertEquals("ext-live", cancelObserved.await())
            val commits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
            assertTrue(commits.none { it is StableTurnAborted }, "Shutdown cancellation must not seal timeline with TurnAborted")
            assertTrue(
                commits.filterIsInstance<StableAssistantMessage>().any {
                    it.phase == MessagePhase.Commentary && (it.content.single() as ContentItem.OutputText).text == "Partial before shutdown"
                },
            )
            assertTrue(commits.filterIsInstance<StableAcpToolCall>().any { it.toolCallId == "tc-1" && it.status == "failed" })
        } finally {
            driver.close()
            state.coroutineContext.job.cancelAndJoin()
            turnStore.close()
        }
    }

    @Test
    fun midTurnBridgeDisconnectThrowsRecoverableWithoutTurnAbortedAndNonRecoverableRpcErrorCommitsFailed() = runTest {
        val store = InMemoryAcpClientConfigStore()
        var currentTransport: DriverRecoveryTransport? = null
        var rpcErrorMode = false
        val promptStarted = CompletableDeferred<Unit>()
        val envProvider = ScriptedAcpEnvironmentProvider(
            onlineProvider = { true },
            transportFactory = {
                DriverRecoveryTransport(
                    failResumeNotFound = false,
                    onPrompt = { sid, _, emitUpdate ->
                        if (rpcErrorMode) {
                            AcpPromptOutcome.RpcError(-32000, "Invalid prompt arguments")
                        } else {
                            emitUpdate(sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Partial before disconnect"}}""")
                            emitUpdate(sid, """{"sessionUpdate":"tool_call","toolCallId":"tc-disc","title":"Build","status":"in_progress"}""")
                            promptStarted.complete(Unit)
                            AcpPromptOutcome.Hang
                        }
                    },
                ).also { currentTransport = it }
            },
        )
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val initialSettings = KodexAgentSettings(
            environmentId = "env-1",
            cwd = "/repo",
            runner = AgentRunnerSettings.Acp(clientConfigId = "agy-cfg", externalSessionId = "ext-disc"),
        )
        val storage = InMemoryKodexAgentStorage(initialSettings)
        val turnStore = InMemoryTurnStore()
        val state = KodexAgentState(
            client = mockOpenAiClient {},
            storage = storage,
            contextSettings = TestAgentContextSettings,
            turnStore = turnStore,
        )
        val driver = AcpBridgeTurnDriver(
            scope = backgroundScope,
            agentId = AgentId(51),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            // 1. Mid-turn bridge disconnect -> RecoverableTurnInterruptionException, no TurnAborted.
            state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Run build")))))
            val disconnectJob = launch {
                assertFailsWith<RecoverableTurnInterruptionException> {
                    driver.runTurn(state, MutableStateFlow(emptyList()), hadResumeControl = false)
                }
            }
            promptStarted.await()
            currentTransport?.close()
            disconnectJob.join()

            val afterDisconnect = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
            assertTrue(afterDisconnect.none { it is StableTurnAborted }, "Recoverable disconnect must not commit TurnAborted")
            assertTrue(afterDisconnect.filterIsInstance<StableAcpToolCall>().any { it.toolCallId == "tc-disc" && it.status == "failed" })

            // 2. Non-recoverable JSON-RPC error while bridge remains attached -> non-recoverable exception + TurnAborted(Failed).
            rpcErrorMode = true
            state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Trigger RPC error")))))
            val failure = assertFailsWith<IllegalStateException> {
                driver.runTurn(state, MutableStateFlow(emptyList()), hadResumeControl = false)
            }
            assertFalse(failure is RecoverableTurnInterruptionException)
            val aborted = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                .map { it.commit }
                .filterIsInstance<StableTurnAborted>()
                .single()
            assertEquals(TurnAbortReason.Failed, aborted.reason)
        } finally {
            driver.close()
            state.coroutineContext.job.cancelAndJoin()
            turnStore.close()
        }
    }

    @Test
    fun offlineEnvironmentThrowsRecoverableBeforeConsumingQueuedSteer() = runTest {
        val store = InMemoryAcpClientConfigStore()
        val envProvider = ScriptedAcpEnvironmentProvider(
            onlineProvider = { false },
            transportFactory = { error("Should not open transport while offline") },
        )
        val service = AcpClientConfigService(backgroundScope, store, envProvider)
        service.upsertClientConfig("agy-cfg", "Agy", "env-1", "agy", listOf("acp"), emptyMap())
        val initialSettings = KodexAgentSettings(
            environmentId = "env-1",
            cwd = "/repo",
            runner = AgentRunnerSettings.Acp(clientConfigId = "agy-cfg", externalSessionId = "ext-offline"),
        )
        val storage = InMemoryKodexAgentStorage(initialSettings)
        val turnStore = InMemoryTurnStore()
        val state = KodexAgentState(
            client = mockOpenAiClient {},
            storage = storage,
            contextSettings = TestAgentContextSettings,
            turnStore = turnStore,
        )
        val driver = AcpBridgeTurnDriver(
            scope = backgroundScope,
            agentId = AgentId(52),
            configService = service,
            envProvider = envProvider,
            injectKodexSystemPrompt = false,
        )
        try {
            state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Queued while offline")))))
            assertFailsWith<AcpEnvironmentOfflineException> {
                driver.runTurn(state, MutableStateFlow(emptyList()), hadResumeControl = false)
            }
            // Steer remains preserved in TurnStore for replay when the environment returns online.
            assertEquals(1, turnStore.listPendingSteers(AgentId(0)).size)
            val commits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
            assertTrue(commits.none { it is StableTurnAborted })
        } finally {
            driver.close()
            state.coroutineContext.job.cancelAndJoin()
            turnStore.close()
        }
    }
}

private sealed interface AcpPromptOutcome {
    data class Reply(val stopReason: String) : AcpPromptOutcome
    data class RpcError(val code: Int, val message: String) : AcpPromptOutcome
    data object Hang : AcpPromptOutcome
}

private class ScriptedAcpEnvironmentProvider(
    private val onlineProvider: () -> Boolean,
    private val transportFactory: () -> AcpTransport,
) : AcpEnvironmentBridgeProvider {
    private fun descriptor() = AcpEnvironmentDescriptor(
        environmentId = "env-1",
        displayName = "Dev",
        online = onlineProvider(),
        agyAcp = true,
        generation = 1L,
    )

    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = listOf(descriptor())
    override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? = descriptor().takeIf { it.displayName == name }
    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? = descriptor().takeIf { it.environmentId == environmentId }

    override suspend fun openTransport(
        environmentId: String,
        command: String,
        args: List<String>,
        agentId: AgentId?,
    ): Pair<Long, AcpTransport> = 1L to transportFactory()
}

private class DriverRecoveryTransport(
    private val failResumeNotFound: Boolean,
    private val createdSessionId: String = "ext-created",
    private val onCancel: suspend (String) -> Unit = {},
    private val onPrompt: suspend (
        sessionId: String,
        texts: List<String>,
        emitUpdate: suspend (String, String) -> Unit,
    ) -> AcpPromptOutcome = { _, _, _ -> AcpPromptOutcome.Reply("end_turn") },
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    override val bridgeId: String = "driver-recovery-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = message.getValue("method").jsonPrimitive.content
        val id = message["id"]
        if (method == "session/cancel") {
            val sid = message["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
            onCancel(sid)
            return
        }
        if (id == null) return
        if (failResumeNotFound && (method == "session/resume" || method == "session/load")) {
            incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put(
                        "error",
                        buildJsonObject {
                            put("code", -32004)
                            put("message", "Session not found")
                        },
                    )
                }.toString(),
            )
            return
        }
        when (method) {
            "initialize" -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", AcpContractJson.parseToJsonElement("""{"agentCapabilities":{}}"""))
                }.toString(),
            )
            "session/new" -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", AcpContractJson.parseToJsonElement("""{"sessionId":"$createdSessionId","configOptions":[]}"""))
                }.toString(),
            )
            "session/resume", "session/load" -> {
                val sid = message["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content ?: createdSessionId
                incoming.send(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        put("result", AcpContractJson.parseToJsonElement("""{"sessionId":"$sid","configOptions":[]}"""))
                    }.toString(),
                )
            }
            "session/prompt" -> {
                val params = message.getValue("params").jsonObject
                val sid = params.getValue("sessionId").jsonPrimitive.content
                val texts = (params["prompt"] as? JsonArray).orEmpty().mapNotNull { block ->
                    block.jsonObject["text"]?.jsonPrimitive?.content
                }
                val outcome = onPrompt(sid, texts) { updateSid, updateJson ->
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
                when (outcome) {
                    is AcpPromptOutcome.Reply -> incoming.send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", AcpContractJson.parseToJsonElement("""{"stopReason":"${outcome.stopReason}"}"""))
                        }.toString(),
                    )
                    is AcpPromptOutcome.RpcError -> incoming.send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put(
                                "error",
                                buildJsonObject {
                                    put("code", outcome.code)
                                    put("message", outcome.message)
                                },
                            )
                        }.toString(),
                    )
                    AcpPromptOutcome.Hang -> Unit
                }
            }
            else -> incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", buildJsonObject {})
                }.toString(),
            )
        }
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}

private class HandleTestTransport(
    private val failResumeNotFound: Boolean,
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    override val bridgeId: String = "handle-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val message = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = message.getValue("method").jsonPrimitive.content
        val id = message["id"] ?: return
        if (failResumeNotFound && (method == "session/resume" || method == "session/load")) {
            incoming.send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put(
                        "error",
                        buildJsonObject {
                            put("code", -32004)
                            put("message", "Session not found")
                        },
                    )
                }.toString(),
            )
            return
        }
        val result: JsonObject = when (method) {
            "initialize" -> AcpContractJson.parseToJsonElement("""{"agentCapabilities":{}}""").jsonObject
            "session/new" -> AcpContractJson.parseToJsonElement("""{"sessionId":"ext-created","configOptions":[]}""").jsonObject
            "session/resume", "session/load" -> AcpContractJson.parseToJsonElement("""{"sessionId":"ext-created","configOptions":[]}""").jsonObject
            else -> buildJsonObject {}
        }
        incoming.send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }.toString(),
        )
    }

    override fun close() {
        isOpen = false
        incoming.close()
    }
}
