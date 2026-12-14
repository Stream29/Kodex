package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmTurnSession
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ResponsesProviderProtocol
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.client.OpenAiCompressionEndpoint
import io.github.stream29.kodex.openai.client.test.InMemoryOpenAiAuthStore
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.plan.updatePlanTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Inflater
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val RuntimeWsToken = "sk-proj-runtime-ws-v2-token-654321"
private const val RuntimeWsAccountId = "acct_runtime_ws_77"
private const val RuntimeWsAcceptGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

private val noRuntimeWsRetry = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

private class SpyTurnSession : AgentLlmTurnSession {
    val resetCount = AtomicInteger(0)
    val closeCount = AtomicInteger(0)

    override fun reset() {
        resetCount.incrementAndGet()
    }

    override fun close() {
        closeCount.incrementAndGet()
    }
}

val turnSessionLifecycleTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("TurnRunner reuses one TurnSession across multi-step tool loop and always closes on AssistantFinal, AwaitPending, cancel, and failure") {
        // 1. Multi-step tool loop -> AssistantFinal: open once, reuse across steps, close once
        coroutineScope {
            val openedSessions = CopyOnWriteArrayList<SpyTurnSession>()
            val observedSessions = CopyOnWriteArrayList<AgentLlmTurnSession?>()
            val samples = AtomicInteger(0)
            mockOpenAiClient {}.use { client ->
                val createSession: () -> AgentLlmTurnSession = { SpyTurnSession().also { openedSessions += it } }
                val provider = object : ScriptedProvider({
                    observedSessions += turnSession(createSession)
                    when (samples.incrementAndGet()) {
                        1 -> {
                            commit(
                                currentFrontier(),
                                listOf(
                                    UnstableSnapshot(
                                        listOf(
                                            PendingPlanUpdate(
                                                "plan-1",
                                                arguments = UpdatePlanArgs(plan = listOf(PlanItemArg("Step 1", StepStatus.InProgress))),
                                            ),
                                        ),
                                    ),
                                ),
                            )
                            RequestFinish.Continue
                        }
                        2 -> {
                            commit(
                                currentFrontier(),
                                listOf(
                                    UnstableSnapshot(
                                        listOf(
                                            PendingPlanUpdate(
                                                "plan-2",
                                                arguments = UpdatePlanArgs(plan = listOf(PlanItemArg("Step 2", StepStatus.InProgress))),
                                            ),
                                        ),
                                    ),
                                ),
                            )
                            RequestFinish.Continue
                        }
                        else -> {
                            commit(
                                currentFrontier(),
                                listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)),
                            )
                            RequestFinish.Finish
                        }
                    }
                }) {
                    override fun openTurnSession(): AgentLlmTurnSession = SpyTurnSession().also { openedSessions += it }
                    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
                        ResponsesLlmProvider(client).completeToolCall(host, completed)
                }
                updatePlanTool().use { tool ->
                    fixture(provider, tools = listOf(tool)) { f ->
                        f.store.enqueueControl(testAgent, steer("run two steps"))
                        f.runtime.drainControls()
                    }
                }
            }
            assertEquals(3, samples.get())
            assertEquals(1, openedSessions.size)
            assertSame(openedSessions.single(), observedSessions[0])
            assertSame(openedSessions.single(), observedSessions[1])
            assertSame(openedSessions.single(), observedSessions[2])
            assertEquals(0, openedSessions.single().resetCount.get())
            assertEquals(1, openedSessions.single().closeCount.get())
        }

        // 2. AwaitPending parked exit closes session
        coroutineScope {
            val openedSessions = CopyOnWriteArrayList<SpyTurnSession>()
            val provider = object : ScriptedProvider({
                commit(currentFrontier(), listOf(UnstableSnapshot(listOf(pendingAwait("await-1")))))
                RequestFinish.Finish
            }) {
                override fun openTurnSession(): AgentLlmTurnSession = SpyTurnSession().also { openedSessions += it }
            }
            fixture(provider) { f ->
                f.store.enqueueControl(testAgent, steer("park"))
                f.runtime.drainControls()
            }
            assertEquals(1, openedSessions.size)
            assertEquals(1, openedSessions.single().closeCount.get())
        }

        // 3. Mid-sampling cancellation closes session
        coroutineScope {
            val openedSessions = CopyOnWriteArrayList<SpyTurnSession>()
            val entered = CompletableDeferred<Unit>()
            val provider = object : ScriptedProvider({
                entered.complete(Unit)
                awaitCancellation()
            }) {
                override fun openTurnSession(): AgentLlmTurnSession = SpyTurnSession().also { openedSessions += it }
            }
            fixture(provider) { f ->
                f.store.enqueueControl(testAgent, steer("cancel-me"))
                val turnJob = async(Dispatchers.Default) { f.runtime.drainControls() }
                withTimeout(5.seconds) { entered.await() }
                turnJob.cancel()
                assertFailsWith<CancellationException> { turnJob.await() }
            }
            assertEquals(1, openedSessions.size)
            assertEquals(1, openedSessions.single().closeCount.get())
        }

        // 4. Unhandled exception in requestLlm closes session
        coroutineScope {
            val openedSessions = CopyOnWriteArrayList<SpyTurnSession>()
            val provider = object : ScriptedProvider({
                throw IllegalStateException("boom")
            }) {
                override fun openTurnSession(): AgentLlmTurnSession = SpyTurnSession().also { openedSessions += it }
            }
            fixture(provider) { f ->
                f.store.enqueueControl(testAgent, steer("fail"))
                assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
            }
            assertEquals(1, openedSessions.size)
            assertEquals(1, openedSessions.single().closeCount.get())
        }
    }

    test("TurnRunner resets TurnSession on ReconfigureExecution, Compact, and Revert and closes on Turn exit") {
        // 1. Mid-Turn ReconfigureExecution + Compact (enqueued from sample #1 so TurnSession is already active)
        coroutineScope {
            val openedSessions = CopyOnWriteArrayList<SpyTurnSession>()
            val samples = AtomicInteger(0)
            var enqueueAfterFirstSample: (suspend () -> Unit)? = null
            val provider = object : ScriptedProvider({
                val n = samples.incrementAndGet()
                commit(
                    currentFrontier(),
                    listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ans-$n")), phase = MessagePhase.FinalAnswer)),
                )
                if (n == 1) {
                    enqueueAfterFirstSample?.invoke()
                }
                RequestFinish.Finish
            }) {
                override fun openTurnSession(): AgentLlmTurnSession = SpyTurnSession().also { openedSessions += it }

                override suspend fun compact(
                    host: ProviderHost,
                    prefix: AgentContextPrefixSource,
                    trigger: CompactionTrigger,
                    reason: CompactionReason,
                    phase: CompactionPhase,
                ): Int {
                    val frontier = host.currentFrontier()
                    return host.commit(frontier, listOf(StableSummaryCompaction("summary", emptyList())))
                }
            }
            fixture(provider) { f ->
                val epoch = f.storage.currentHead().revertClock
                enqueueAfterFirstSample = {
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("reconf-1", epoch, Patch.Model(OpenAiModelId("gpt-next"))))
                    f.store.enqueueControl(testAgent, TurnControl.Compact("compact-1", epoch))
                    f.store.enqueueControl(testAgent, steer("msg-2"))
                }
                f.store.enqueueControl(testAgent, steer("msg-1"))
                f.runtime.drainControls()
            }
            assertEquals(2, samples.get())
            assertEquals(1, openedSessions.size)
            assertTrue(openedSessions.single().resetCount.get() >= 2, "Expected reset on both switchLlm and compact")
            assertEquals(1, openedSessions.single().closeCount.get())
        }

        // 2. Mid-Turn Revert resets and closes session (enqueued from sample #1 so TurnSession is already active)
        coroutineScope {
            val openedSessions = CopyOnWriteArrayList<SpyTurnSession>()
            var enqueueRevert: (suspend () -> Unit)? = null
            val provider = object : ScriptedProvider({
                commit(
                    currentFrontier(),
                    listOf(StableAssistantMessage(listOf(ContentItem.OutputText("before-revert")), phase = MessagePhase.FinalAnswer)),
                )
                enqueueRevert?.invoke()
                RequestFinish.Finish
            }) {
                override fun openTurnSession(): AgentLlmTurnSession = SpyTurnSession().also { openedSessions += it }
            }
            fixture(provider) { f ->
                val epoch = f.storage.currentHead().revertClock
                enqueueRevert = {
                    f.store.enqueueControl(testAgent, TurnControl.Revert("revert-1", epoch, untilExclusive = 1))
                }
                f.store.enqueueControl(testAgent, steer("msg-before-revert"))
                f.runtime.drainControls()
            }
            assertEquals(1, openedSessions.size)
            assertTrue(openedSessions.single().resetCount.get() >= 1, "Expected reset on revert")
            assertEquals(1, openedSessions.single().closeCount.get())
        }
    }

    test("production buildMasterAgentRuntime reuses one real WS socket across rebuilt ResponsesLlmProviders, isolates Turns and Agents, and closes sockets cleanly") {
        val args1 = UpdatePlanArgs(plan = listOf(PlanItemArg("Phase 1", StepStatus.InProgress)))
        val args2 = UpdatePlanArgs(plan = listOf(PlanItemArg("Phase 1", StepStatus.Completed), PlanItemArg("Phase 2", StepStatus.InProgress)))
        val args1Json = Json.encodeToString(UpdatePlanArgs.serializer(), args1)
        val args2Json = Json.encodeToString(UpdatePlanArgs.serializer(), args2)

        val server = RuntimeLoopbackServer(
            onWsRequest = { ctx, frame ->
                val parsed = OpenAiJsonCodec.parseToJsonElement(frame.decodedText).jsonObject
                val prevId = (parsed["previous_response_id"] as? JsonPrimitive)?.content
                when {
                    frame.decodedText.contains("TURN1-MARKER") && prevId == null -> {
                        val reasoning = ResponseItem.Reasoning(id = ResponseItemId("rs_rt_1"), encryptedContent = "enc_rt_1")
                        val call1 = ResponseItem.FunctionCall(
                            id = ResponseItemId("fc_rt_1"),
                            name = "update_plan",
                            arguments = args1Json,
                            callId = "rt_call_1",
                        )
                        ctx.sendOutputItemDone(0, reasoning)
                        ctx.sendOutputItemDone(1, call1)
                        ctx.sendCompleted("rt_resp_1", listOf(reasoning, call1), endTurn = false)
                    }
                    prevId == "rt_resp_1" -> {
                        val call2 = ResponseItem.FunctionCall(
                            id = ResponseItemId("fc_rt_2"),
                            name = "update_plan",
                            arguments = args2Json,
                            callId = "rt_call_2",
                        )
                        ctx.sendOutputItemDone(0, call2)
                        ctx.sendCompleted("rt_resp_2", listOf(call2), endTurn = false)
                    }
                    prevId == "rt_resp_2" -> {
                        val done = ResponseItem.Message(
                            id = ResponseItemId("msg_rt_final"),
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("turn1-complete")),
                            phase = MessagePhase.FinalAnswer,
                        )
                        ctx.sendOutputItemDone(0, done)
                        ctx.sendCompleted("rt_resp_3", listOf(done), endTurn = true)
                    }
                    else -> {
                        val reply = ResponseItem.Message(
                            id = ResponseItemId("msg_rt_${ctx.requestIndex}"),
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("ok-${ctx.requestIndex}")),
                            phase = MessagePhase.FinalAnswer,
                        )
                        ctx.sendOutputItemDone(0, reply)
                        ctx.sendCompleted("rt_resp_${ctx.requestIndex}", listOf(reply), endTurn = true)
                    }
                }
            },
        )
        try {
            val baseUrl = "${server.baseUrl}/backend-api/codex"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                ProviderExecutionTarget(
                    providerId = id,
                    target = ProviderTarget(baseUrl, RuntimeWsToken, RuntimeWsAccountId),
                    compactionMode = ResponsesCompactionMode.RemoteV2,
                    protocol = ResponsesProviderProtocol.ChatGptOAuth,
                )
            }
            OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(RuntimeWsToken, RuntimeWsAccountId)),
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noRuntimeWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { sharedClient ->
                mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse()) } }.use { catalogClient ->
                    ownedOpenAiModelCatalog(catalogClient).use { catalog ->
                    InMemoryTurnStore(leaseTtlMs = 10_000L).use { turnStore ->
                        updatePlanTool().use { planTool ->
                            fun buildRuntimeFor(agentId: AgentId, storage: InMemoryKodexAgentStorage) =
                                KodexAgentState(storage, { _, _ -> error("No AskUser expected") }).buildMasterAgentRuntime(
                                    dependencies = KodexAgentDependencies(
                                        client = sharedClient,
                                        modelCatalog = catalog,
                                        contextSettings = TestAgentContextSettings,
                                        turnStore = turnStore,
                                        providerResolver = resolver,
                                        toolSetFactory = { _, _, _ -> listOf(planTool) to NoopSpawnTerminalClient },
                                    ),
                                    turnStore = turnStore,
                                )

                            val agent1Id = AgentId(201)
                            val storage1 = InMemoryKodexAgentStorage(
                                KodexAgentSettings(
                                    cwd = AgentCwd("env", "/repo"),
                                    runner = AgentRunnerSettings.Responses(
                                        AgentProviderConfig.Responses("oauth-provider", OpenAiModelId("gpt-6.2-sol")),
                                    ),
                                    instructions = "runtime-ws-instructions",
                                ),
                                agent1Id,
                            )
                            val runtime1 = buildRuntimeFor(agent1Id, storage1)

                            // Turn 1: 2 sequential update_plan tool calls -> 3 LLM steps with fresh ResponsesLlmProvider each step!
                            val longPrompt = "TURN1-MARKER-9944 " + "context-chunk ".repeat(70)
                            turnStore.enqueueControl(
                                agent1Id,
                                TurnControl.Steer("turn1", events = listOf(StableUserMessage(listOf(ContentItem.InputText(longPrompt))))),
                            )
                            withTimeout(15.seconds) { runtime1.drainControls() }

                            assertEquals(1, server.wsHandshakes.size, "Entire multi-step Turn 1 must reuse 1 WS handshake")
                            assertEquals(0, server.httpPosts.size)
                            assertEquals(3, server.wsFrames.size)
                            val planCommits = storage1.getCommitsIn(0..storage1.latestIndex(), setOf(AgentCommitType.PlanUpdate))
                                .map { it.commit as StablePlanUpdate }
                            assertEquals(listOf("rt_call_1", "rt_call_2"), planCommits.map { it.callId })

                            val t1f1 = server.wsFrames[0]
                            val t1f2 = server.wsFrames[1]
                            val t1f3 = server.wsFrames[2]
                            val t1j1 = OpenAiJsonCodec.parseToJsonElement(t1f1.decodedText).jsonObject
                            val t1j2 = OpenAiJsonCodec.parseToJsonElement(t1f2.decodedText).jsonObject
                            val t1j3 = OpenAiJsonCodec.parseToJsonElement(t1f3.decodedText).jsonObject
                            assertFalse("previous_response_id" in t1j1)
                            assertEquals(JsonPrimitive("rt_resp_1"), t1j2["previous_response_id"])
                            assertEquals(1, t1j2["input"]?.jsonArray?.size)
                            assertFalse(t1f2.decodedText.contains("TURN1-MARKER-9944"))
                            assertTrue(t1f2.decodedUtf8Bytes.size < t1f1.decodedUtf8Bytes.size)
                            assertEquals(JsonPrimitive("rt_resp_2"), t1j3["previous_response_id"])
                            assertEquals(1, t1j3["input"]?.jsonArray?.size)
                            assertFalse(t1f3.decodedText.contains("TURN1-MARKER-9944"))
                            assertTrue(t1f3.decodedUtf8Bytes.size < t1f1.decodedUtf8Bytes.size)

                            // Zero WS previousResponseId persisted to storage
                            val conts = storage1.getCommitsIn(0..storage1.latestIndex(), setOf(AgentCommitType.Continuation))
                                .map { it.commit }
                                .filterIsInstance<StableContinuation>()
                            for (cont in conts) {
                                assertNull((cont.cursor as ContinuationCursor.Responses).previousResponseId)
                            }
                            waitForRuntimeCondition { server.activeSockets.get() == 0 }

                            // Turn 2 on same Agent: must open fresh WS handshake #2 and send full (no cross-Turn WS baseline)
                            turnStore.enqueueControl(agent1Id, steer("turn2-fresh"))
                            withTimeout(15.seconds) { runtime1.drainControls() }
                            assertEquals(2, server.wsHandshakes.size)
                            val t2j = OpenAiJsonCodec.parseToJsonElement(server.wsFrames[3].decodedText).jsonObject
                            assertFalse("previous_response_id" in t2j)
                            waitForRuntimeCondition { server.activeSockets.get() == 0 }

                            // Cross-Agent concurrency: 2 Agents running simultaneously on shared OpenAiClient never share WS sockets
                            val agent2Id = AgentId(202)
                            val storage2 = InMemoryKodexAgentStorage(
                                KodexAgentSettings(
                                    cwd = AgentCwd("env", "/repo-b"),
                                    runner = AgentRunnerSettings.Responses(
                                        AgentProviderConfig.Responses("oauth-provider", OpenAiModelId("gpt-6.2-sol")),
                                    ),
                                ),
                                agent2Id,
                            )
                            val runtime2 = buildRuntimeFor(agent2Id, storage2)
                            turnStore.enqueueControl(agent1Id, steer("concurrent-agent-1"))
                            turnStore.enqueueControl(agent2Id, steer("concurrent-agent-2"))
                            coroutineScope {
                                listOf(
                                    async(Dispatchers.Default) { runtime1.drainControls() },
                                    async(Dispatchers.Default) { runtime2.drainControls() },
                                ).awaitAll()
                            }
                            assertEquals(4, server.wsHandshakes.size, "Each concurrent Agent Turn must open its own WS socket")
                            waitForRuntimeCondition { server.activeSockets.get() == 0 }
                        }
                    }
                }
                }
            }
        } finally {
            server.close()
        }
    }
}

private suspend fun waitForRuntimeCondition(timeoutMillis: Long = 5_000L, predicate: () -> Boolean) {
    withTimeout(timeoutMillis) {
        while (!predicate()) {
            delay(15)
        }
    }
}

private class RuntimeCapturedHttpRequest(
    val method: String,
    val headers: Map<String, List<String>>,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]?.firstOrNull()
}

private class RuntimeCapturedWsFrame(
    val decodedUtf8Bytes: ByteArray,
) {
    val decodedText: String get() = decodedUtf8Bytes.decodeToString()
}

private class RuntimeWsContext(
    val requestIndex: Int,
    private val output: OutputStream,
) {
    fun sendText(text: String) {
        writeRuntimeServerWsFrame(output, opcode = 0x1, payload = text.encodeToByteArray())
    }

    fun sendOutputItemDone(outputIndex: Long, item: ResponseItem) {
        val itemJson = OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), item)
        sendText("""{"type":"response.output_item.done","output_index":$outputIndex,"item":$itemJson}""")
    }

    fun sendCompleted(responseId: String, outputItems: List<ResponseItem>, endTurn: Boolean) {
        val outputJson = outputItems.joinToString(prefix = "[", postfix = "]") {
            OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), it)
        }
        sendText(
            """{"type":"response.completed","response":{"id":"$responseId","end_turn":$endTurn,"output":$outputJson,"usage":{"input_tokens":50,"output_tokens":10,"total_tokens":60}}}""",
        )
    }
}

private class RuntimeLoopbackServer(
    private val onWsRequest: (RuntimeWsContext, RuntimeCapturedWsFrame) -> Unit,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val closed = AtomicBoolean(false)
    private val requestCounter = AtomicInteger(0)
    private val openSockets = CopyOnWriteArrayList<Socket>()

    val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"
    val activeSockets = AtomicInteger(0)
    val wsHandshakes = CopyOnWriteArrayList<RuntimeCapturedHttpRequest>()
    val wsFrames = CopyOnWriteArrayList<RuntimeCapturedWsFrame>()
    val httpPosts = CopyOnWriteArrayList<RuntimeCapturedHttpRequest>()

    init {
        executor.execute {
            while (!closed.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                openSockets += socket
                activeSockets.incrementAndGet()
                executor.execute { handleConnection(socket) }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val req = readRuntimeHttpRequest(input) ?: return
            val isUpgrade = req.method.equals("GET", ignoreCase = true) &&
                req.header("upgrade")?.equals("websocket", ignoreCase = true) == true
            if (isUpgrade) {
                wsHandshakes += req
                val key = req.header("sec-websocket-key") ?: return
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key.trim() + RuntimeWsAcceptGuid).encodeToByteArray()),
                )
                val deflate = req.header("sec-websocket-extensions").orEmpty().contains("permessage-deflate", ignoreCase = true)
                val responseHeader = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: $accept\r\n")
                    if (deflate) append("Sec-WebSocket-Extensions: permessage-deflate\r\n")
                    append("\r\n")
                }
                output.write(responseHeader.encodeToByteArray())
                output.flush()
                val inflater = Inflater(true)
                try {
                    while (!closed.get() && !socket.isClosed) {
                        val frame = readRuntimeClientWsFrame(input, output, inflater, deflate) ?: break
                        wsFrames += frame
                        val idx = requestCounter.incrementAndGet()
                        onWsRequest(RuntimeWsContext(idx, output), frame)
                    }
                } finally {
                    inflater.end()
                }
            } else {
                httpPosts += req
                val sse = """data: {"type":"response.completed","response":{"id":"rt_sse","end_turn":true}}""" + "\n\n"
                val bytes = sse.encodeToByteArray()
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                output.write(header.encodeToByteArray())
                output.write(bytes)
                output.flush()
            }
        } catch (_: Exception) {
            // Peer closed or aborted.
        } finally {
            openSockets.remove(socket)
            runCatching { socket.close() }
            activeSockets.decrementAndGet()
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { serverSocket.close() }
        for (s in openSockets.toList()) runCatching { s.close() }
        executor.shutdownNow()
    }
}

private fun readRuntimeHttpRequest(input: InputStream): RuntimeCapturedHttpRequest? {
    val out = ByteArrayOutputStream()
    var b3 = -1
    var b2 = -1
    var b1 = -1
    while (true) {
        val b = input.read()
        if (b < 0) return null
        out.write(b)
        if (b3 == '\r'.code && b2 == '\n'.code && b1 == '\r'.code && b == '\n'.code) break
        b3 = b2
        b2 = b1
        b1 = b
    }
    val lines = out.toByteArray().decodeToString().split("\r\n")
    val parts = lines.firstOrNull()?.split(' ') ?: return null
    if (parts.size < 2) return null
    val headers = linkedMapOf<String, MutableList<String>>()
    for (line in lines.drop(1)) {
        if (line.isEmpty()) break
        val sep = line.indexOf(':')
        if (sep <= 0) continue
        headers.getOrPut(line.substring(0, sep).trim().lowercase(Locale.ROOT)) { mutableListOf() }
            .add(line.substring(sep + 1).trim())
    }
    val len = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
    if (len > 0) readRuntimeExactBytes(input, len)
    return RuntimeCapturedHttpRequest(parts[0], headers)
}

private fun readRuntimeExactBytes(input: InputStream, count: Int): ByteArray {
    val buf = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val n = input.read(buf, offset, count - offset)
        if (n < 0) break
        offset += n
    }
    return if (offset == count) buf else buf.copyOf(offset)
}

private fun readRuntimeClientWsFrame(
    input: InputStream,
    output: OutputStream,
    inflater: Inflater,
    deflate: Boolean,
): RuntimeCapturedWsFrame? {
    val assembled = ByteArrayOutputStream()
    var firstRsv1 = false
    var started = false
    while (true) {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val rsv1 = (b0 and 0x40) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        val len7 = b1 and 0x7F
        val payloadLen: Long = when {
            len7 <= 125 -> len7.toLong()
            len7 == 126 -> {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                ((hi shl 8) or lo).toLong()
            }
            else -> {
                var value = 0L
                repeat(8) {
                    val b = input.read()
                    if (b < 0) return null
                    value = (value shl 8) or (b.toLong() and 0xFFL)
                }
                value
            }
        }
        val maskKey = if (masked) readRuntimeExactBytes(input, 4) else null
        val payload = readRuntimeExactBytes(input, payloadLen.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        when (opcode) {
            0x8 -> {
                runCatching { writeRuntimeServerWsFrame(output, opcode = 0x8, payload = byteArrayOf(0x03, 0xE8.toByte())) }
                return null
            }
            0x9 -> runCatching { writeRuntimeServerWsFrame(output, opcode = 0xA, payload = payload) }
            0xA -> Unit
            else -> {
                if (!started) {
                    started = true
                    firstRsv1 = rsv1
                }
                assembled.write(payload)
                if (fin) {
                    val raw = assembled.toByteArray()
                    val decoded = if (firstRsv1 && deflate) inflateRuntimeRfc7692(inflater, raw) else raw
                    return RuntimeCapturedWsFrame(decoded)
                }
            }
        }
    }
}

private fun inflateRuntimeRfc7692(inflater: Inflater, compressed: ByteArray): ByteArray {
    val withTrailer = ByteArray(compressed.size + 4)
    compressed.copyInto(withTrailer)
    withTrailer[compressed.size] = 0x00
    withTrailer[compressed.size + 1] = 0x00
    withTrailer[compressed.size + 2] = 0xFF.toByte()
    withTrailer[compressed.size + 3] = 0xFF.toByte()
    inflater.setInput(withTrailer)
    val out = ByteArrayOutputStream()
    val buf = ByteArray(4096)
    while (!inflater.needsInput()) {
        val n = inflater.inflate(buf)
        if (n > 0) out.write(buf, 0, n) else break
    }
    return out.toByteArray()
}

private fun writeRuntimeServerWsFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
    synchronized(output) {
        output.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> output.write(len)
            len <= 65535 -> {
                output.write(126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> {
                output.write(127)
                val len64 = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((len64 ushr shift) and 0xFFL).toInt())
                }
            }
        }
        output.write(payload)
        output.flush()
    }
}
