@file:JvmName("ResponsesWireSmoke")

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.AcpClientScopeTransferResult
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.acp.contract.AcpCallPin
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJsonElement
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.PendingBoundary
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.LlmProvider
import io.github.stream29.kodex.provider.llm.ModelInput
import io.github.stream29.kodex.provider.llm.ProviderAuthority
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.createLlmProvider
import io.github.stream29.kodex.provider.llm.visibleToolSpecs
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock

private const val ProviderId: String = "smoke-codex"
private const val ModelSlug: String = "smoke-codex-model"
private const val EnvironmentId: String = "smoke-env"
private const val WorkspacePath: String = "/smoke/workspace"
private const val PrivateBindingGeneration: String = "smoke-private-gen-v1"
private const val SyntheticBearerToken: String = "sk-local-responses-wire-smoke-loopback-only"
private const val SampleReplyText: String = "Wire smoke reply OK."
private const val DefaultTimeoutSeconds: Long = 60L

private enum class WireRequestKind {
    Sample,
    RemoteV2Compact,
}

private data class CapturedWireRequest(
    val seq: Int,
    val kind: WireRequestKind,
    val path: String,
    val model: String,
    val parallelToolCalls: Boolean,
    val toolCount: Int,
    val inputCount: Int,
)

private data class ScenarioSpec(
    val label: String,
    val agentId: AgentId,
    val settingsJson: String,
    val expectedParallelToolCalls: Boolean,
)

public fun main() {
    val timeoutSeconds = System.getProperty("kodex.smoke.timeoutSeconds")
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.toLongOrNull()
        ?: DefaultTimeoutSeconds
    require(timeoutSeconds > 0L) { "kodex.smoke.timeoutSeconds must be positive, got $timeoutSeconds" }

    val startedAtNs = System.nanoTime()
    val serverExecutor = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "responses-wire-smoke-http").apply { isDaemon = true }
    }
    var stub: LoopbackResponsesStub? = null
    var providerScope: CoroutineScope? = null
    var openAiClient: OpenAiClient? = null
    var primaryFailure: Throwable? = null
    try {
        val localStub = LoopbackResponsesStub(serverExecutor).also { stub = it }
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { providerScope = it }
        val localClient = OpenAiClient(
            config = OpenAiClientConfig(
                baseUrl = localStub.baseUrl,
                requestTimeoutMillis = 15_000L,
                sseSocketTimeoutMillis = 15_000L,
                sseIdleTimeoutMillis = 15_000L,
                remoteCompactionMaxRetries = 0,
                retry = OpenAiClientRetryConfig(maxRetries = 0),
                responsesWebSocketEnabled = false,
            ),
        ).also { openAiClient = it }
        runBlocking {
            withTimeout(timeoutSeconds * 1_000L) {
                runSmokeSuite(
                    stub = localStub,
                    providerScope = localScope,
                    openAiClient = localClient,
                )
            }
        }
    } catch (failure: Throwable) {
        primaryFailure = failure
    } finally {
        primaryFailure = runCleanupStep(primaryFailure) { providerScope?.cancel() }
        primaryFailure = runCleanupStep(primaryFailure) { openAiClient?.close() }
        primaryFailure = runCleanupStep(primaryFailure) { stub?.close() }
        primaryFailure = runCleanupStep(primaryFailure) { serverExecutor.shutdownNow() }
        primaryFailure = runCleanupStep(primaryFailure) { serverExecutor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    if (primaryFailure != null) {
        throw primaryFailure
    }

    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNs)
    val finishedStub = checkNotNull(stub)
    println("PASS responses-wire-smoke (${finishedStub.captured.size} wire requests verified on ${finishedStub.baseUrl} in ${elapsedMs}ms)")
}

private suspend fun runSmokeSuite(
    stub: LoopbackResponsesStub,
    providerScope: CoroutineScope,
    openAiClient: OpenAiClient,
) {
    // Also verify Recorded.Legacy (pre-0.24.0 providerConfig shape without "family") ignores legacy key and defaults true.
    val legacyShapeSettings = decodeAndVerifySettings(
        label = "legacy_recorded_shape_false",
        rawJson = synthesizeLegacyRecordedSettingsJson(),
        expectedParallelToolCalls = true,
    )
    check(legacyShapeSettings.runner is AgentRunnerSettings.Responses)

    val scenarios = listOf(
        ScenarioSpec(
            label = "legacy_parallelToolCalls_false",
            agentId = AgentId(3101),
            settingsJson = synthesizeSettingsJson(
                suffix = "legacy-false",
                parallelFieldName = "parallelToolCalls",
                parallelFieldValue = false,
            ),
            expectedParallelToolCalls = true,
        ),
        ScenarioSpec(
            label = "explicit_allowParallelToolCalls_false",
            agentId = AgentId(3102),
            settingsJson = synthesizeSettingsJson(
                suffix = "explicit-false",
                parallelFieldName = "allowParallelToolCalls",
                parallelFieldValue = false,
            ),
            expectedParallelToolCalls = false,
        ),
    )

    val toolSpecs = visibleToolSpecs(emptyList())
    check(toolSpecs.isNotEmpty()) {
        "Expected non-empty production tool specs from visibleToolSpecs(emptyList())."
    }

    val modelId = OpenAiModelId(ModelSlug)
    val catalogIdentity = Any()
    val executionTarget = ProviderExecutionTarget(
        providerId = ProviderId,
        target = ProviderTarget(
            baseUrl = stub.baseUrl,
            bearerToken = SyntheticBearerToken,
            protocol = OpenAiResponsesProtocol.CodexApi,
        ),
        compactionMode = ResponsesCompactionMode.RemoteV2,
        baseModels = listOf(
            ModelInfo(
                slug = modelId,
                displayName = "Smoke Codex Model",
                defaultReasoningLevel = ReasoningEffort.Medium,
                supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "Medium")),
                contextWindow = 128_000L,
                maxOutputTokens = 8_192L,
                inputModalities = listOf("text"),
                supportedInApi = true,
            ),
        ),
        catalogIdentity = catalogIdentity,
        privateBindingGeneration = PrivateBindingGeneration,
    )

    val provider: LlmProvider = createLlmProvider(
        configService = AcpClientConfigService(
            scope = providerScope,
            store = UnusedAcpClientConfigStore,
            envProvider = UnusedAcpEnvironmentBridgeProvider,
            probe = { _, _, _, _ -> emptyList() },
        ),
        environments = UnusedAcpEnvironmentBridgeProvider,
        acpCalls = UnusedAcpLocalCallClient,
        injectKodexSystemPrompt = false,
        client = openAiClient,
        providerResolver = { id -> executionTarget.takeIf { it.providerId == id } },
        geminiProviderResolver = { null },
        admission = ExecutionAdmission(
            resolveResponses = { null },
            resolveGemini = { null },
            acpDefaultModel = { _, _ -> null },
            guardDirectory = { _, target -> target to {} },
        ),
        clock = Clock.System,
        activeOwner = { null },
    )

    val retiredAgentIds = mutableListOf<AgentId>()
    try {
        for (scenario in scenarios) {
            retiredAgentIds += scenario.agentId
            val decodedSettings = decodeAndVerifySettings(
                label = scenario.label,
                rawJson = scenario.settingsJson,
                expectedParallelToolCalls = scenario.expectedParallelToolCalls,
            )

            val authority = object : ProviderAuthority {
                override suspend fun requireSend(input: ModelInput) = Unit
                override suspend fun requireAcpMutation(
                    input: ModelInput,
                    externalSessionId: String,
                    commandId: String?,
                ): Unit = error("Unexpected ACP mutation in Responses wire smoke.")
            }

            val prefixSource = AgentContextPrefixSource { resolvedSettings, _ ->
                AgentContextPrefix(
                    qualifiedCwd = QualifiedCwd(
                        environmentName = resolvedSettings.cwd.environmentId,
                        path = resolvedSettings.cwd.path,
                    ),
                    sessionMeta = AgentSessionMeta(
                        agentId = scenario.agentId,
                        name = "smoke-${scenario.label}",
                        agentPath = emptyList(),
                    ),
                )
            }

            val modelInput = buildSeededModelInput(
                settings = decodedSettings,
                prefixSource = prefixSource,
            )

            val beforeCount = stub.captured.size
            val turn = provider.openTurn(
                agentId = scenario.agentId,
                specs = toolSpecs,
                authority = authority,
            )
            try {
                val priceBefore = turn.price(modelInput)
                check(priceBefore.fits && priceBefore.inputTokens > 0L) {
                    "[${scenario.label}] Expected seeded window to fit budget with positive cost, got $priceBefore"
                }

                // 1) Ordinary Responses sampling over real OpenAiClient -> local loopback HttpServer.
                val previewEvents = mutableListOf<AgentStreamEvent>()
                val sampleGroup = turn.sampleOnce(
                    input = modelInput,
                    preview = ProviderStreamSink { event -> previewEvents += event },
                )
                val finalMessage = sampleGroup.parts.filterIsInstance<AssistantMessage.Final>().singleOrNull()
                    ?: error("[${scenario.label}] Expected a single AssistantMessage.Final in sampleOnce result: ${sampleGroup.parts}")
                check(finalMessage.text == SampleReplyText) {
                    "[${scenario.label}] Unexpected AssistantMessage.Final text: '${finalMessage.text}'"
                }
                check(previewEvents.isNotEmpty()) {
                    "[${scenario.label}] Expected streamed preview events from SSE response."
                }

                // 2) RemoteV2 compaction over real OpenAiClient -> local loopback HttpServer.
                val compacted = turn.compactWindowOnce(
                    input = modelInput,
                    commandId = "smoke-compact-${scenario.label}",
                ) ?: error("[${scenario.label}] compactWindowOnce returned null instead of a RemoteV2 CompactionPoint.")

                val nativeArtifact = compacted.artifact as? CompactionPoint.Native
                    ?: error("[${scenario.label}] Expected CompactionPoint.Native artifact, got ${compacted.artifact}")
                check(nativeArtifact.encryptedContent.isNotBlank()) {
                    "[${scenario.label}] Expected non-blank encrypted content from RemoteV2 compaction."
                }
                val recordedBinding = compacted.windowState.privateBinding
                    ?: error("[${scenario.label}] Expected non-null privateBinding on RemoteV2 CompactionPoint.")
                check(recordedBinding.generation == PrivateBindingGeneration) {
                    "[${scenario.label}] Expected privateBinding.generation='$PrivateBindingGeneration', got '${recordedBinding.generation}'"
                }

                val compactedInput = ModelInput(
                    boundary = ExecutionBoundary(
                        frontier = MainTrackFrontier(
                            revertClock = RevertClock(0L),
                            turnClock = TurnClock(1L),
                            mainTrackIndex = 5L,
                        ),
                        head = HistoryPosition(5L, 0),
                        status = TurnStatus.Open,
                        pending = PendingBoundary(position = null, items = emptyList()),
                    ),
                    settings = decodedSettings,
                    window = ModelWindow(
                        checkpoint = IndexedAgentCommit(commitIndex = 5L, commit = compacted),
                        suffix = emptyList(),
                    ),
                    prefix = prefixSource,
                    workspacePrefix = prefixSource,
                    acpCursor = null,
                )
                val priceAfter = turn.price(compactedInput)
                check(priceAfter.fits) {
                    "[${scenario.label}] Expected compacted window to fit budget, got $priceAfter"
                }
                check(priceAfter.inputTokens < priceBefore.inputTokens) {
                    "[${scenario.label}] Expected RemoteV2 compaction to strictly reduce replay cost: before=${priceBefore.inputTokens}, after=${priceAfter.inputTokens}"
                }

                // 3) Verify exact captured HTTP wire payloads for this scenario.
                val scenarioRequests = stub.captured.subList(beforeCount, stub.captured.size).toList()
                check(scenarioRequests.size == 2) {
                    "[${scenario.label}] Expected exactly 2 HTTP wire requests (sample + remote_v2), got ${scenarioRequests.size}: $scenarioRequests"
                }
                val sampleReq = scenarioRequests[0]
                val compactReq = scenarioRequests[1]

                check(sampleReq.kind == WireRequestKind.Sample) {
                    "[${scenario.label}] Expected first request to be Sample, got $sampleReq"
                }
                check(sampleReq.parallelToolCalls == scenario.expectedParallelToolCalls) {
                    "[${scenario.label}] Sample wire parallel_tool_calls mismatch: expected=${scenario.expectedParallelToolCalls}, actual=${sampleReq.parallelToolCalls}"
                }
                check(sampleReq.toolCount == toolSpecs.size && sampleReq.toolCount > 0) {
                    "[${scenario.label}] Sample wire tools count mismatch: expected=${toolSpecs.size}, actual=${sampleReq.toolCount}"
                }

                check(compactReq.kind == WireRequestKind.RemoteV2Compact) {
                    "[${scenario.label}] Expected second request to be RemoteV2Compact, got $compactReq"
                }
                check(compactReq.parallelToolCalls == scenario.expectedParallelToolCalls) {
                    "[${scenario.label}] RemoteV2 wire parallel_tool_calls mismatch: expected=${scenario.expectedParallelToolCalls}, actual=${compactReq.parallelToolCalls}"
                }
                check(compactReq.toolCount == toolSpecs.size && compactReq.toolCount > 0) {
                    "[${scenario.label}] RemoteV2 wire tools count mismatch: expected=${toolSpecs.size}, actual=${compactReq.toolCount}"
                }

                println(
                    "OK [${scenario.label}] decoded=${scenario.expectedParallelToolCalls} " +
                        "sample_wire=${sampleReq.parallelToolCalls} remote_v2_wire=${compactReq.parallelToolCalls} " +
                        "tools=${toolSpecs.size} cost=${priceBefore.inputTokens}->${priceAfter.inputTokens}",
                )
            } finally {
                turn.close()
            }
        }
    } finally {
        withContext(NonCancellable) {
            for (agentId in retiredAgentIds) {
                provider.retire(agentId)
            }
        }
    }

    check(stub.errors.isEmpty()) {
        "Loopback stub recorded ${stub.errors.size} unexpected error(s): ${stub.errors.joinToString { it.stackTraceToString() }}"
    }
    check(stub.captured.size == 4) {
        "Expected 4 total HTTP wire requests across both scenarios, got ${stub.captured.size}: ${stub.captured}"
    }
}

private fun decodeAndVerifySettings(
    label: String,
    rawJson: String,
    expectedParallelToolCalls: Boolean,
): KodexAgentSettings {
    val decoded = CommitType.SnapshotLlmSettings.decodePayloadJson(rawJson, OpenAiJsonCodec) as? KodexAgentSettings
        ?: error("[$label] Expected decoded commit to be KodexAgentSettings.")
    val runner = decoded.runner as? AgentRunnerSettings.Responses
        ?: error("[$label] Expected AgentRunnerSettings.Responses, got ${decoded.runner}")
    check(runner.parallelToolCalls == expectedParallelToolCalls) {
        "[$label] Expected decoded runner.parallelToolCalls=$expectedParallelToolCalls, actual=${runner.parallelToolCalls}"
    }

    val reencodedRunner = decoded.encodePayloadJsonElement(OpenAiJsonCodec)
        .jsonObject
        .getValue("runner")
        .jsonObject
    check("parallelToolCalls" !in reencodedRunner) {
        "[$label] Re-encoded runner must not contain legacy key 'parallelToolCalls': $reencodedRunner"
    }
    val allowField = reencodedRunner["allowParallelToolCalls"] as? JsonPrimitive
        ?: error("[$label] Re-encoded runner missing 'allowParallelToolCalls': $reencodedRunner")
    check(!allowField.isString && allowField.booleanOrNull == expectedParallelToolCalls) {
        "[$label] Expected re-encoded allowParallelToolCalls=$expectedParallelToolCalls, got $allowField"
    }
    return decoded
}

private fun synthesizeSettingsJson(
    suffix: String,
    parallelFieldName: String,
    parallelFieldValue: Boolean,
): String = """
{
  "type": "Snapshot.LlmSettings",
  "cwd": {
    "environmentId": "$EnvironmentId",
    "path": "$WorkspacePath"
  },
  "threadId": "smoke-thread-$suffix",
  "turnId": "smoke-turn-$suffix",
  "windowNumber": 0,
  "firstWindowId": "smoke-window-$suffix",
  "windowId": "smoke-window-$suffix",
  "instructions": "Local loopback Responses wire smoke test.",
  "runner": {
    "type": "responses",
    "providerConfig": {
      "family": "codex",
      "providerId": "$ProviderId",
      "model": "$ModelSlug",
      "effort": "medium"
    },
    "$parallelFieldName": $parallelFieldValue
  }
}
""".trimIndent()

private fun synthesizeLegacyRecordedSettingsJson(): String = """
{
  "type": "Snapshot.LlmSettings",
  "cwd": {
    "environmentId": "$EnvironmentId",
    "path": "$WorkspacePath"
  },
  "threadId": "smoke-thread-legacy-recorded",
  "turnId": "smoke-turn-legacy-recorded",
  "windowNumber": 0,
  "firstWindowId": "smoke-window-legacy-recorded",
  "windowId": "smoke-window-legacy-recorded",
  "runner": {
    "type": "responses",
    "providerConfig": {
      "providerId": "$ProviderId",
      "model": "$ModelSlug",
      "reasoningEffort": "medium"
    },
    "parallelToolCalls": false
  }
}
""".trimIndent()

private fun buildSeededModelInput(
    settings: KodexAgentSettings,
    prefixSource: AgentContextPrefixSource,
): ModelInput {
    val suffix = listOf(
        IndexedAgentCommit(
            commitIndex = 1L,
            partIndex = 0,
            commit = StableUserMessage(
                content = listOf(ContentItem.InputText("Closed history prompt: " + "history ".repeat(400))),
            ),
        ),
        IndexedAgentCommit(
            commitIndex = 2L,
            partIndex = 0,
            commit = StableSpawnTerminal(
                callId = "call-closed-smoke-1",
                arguments = SpawnTerminalArguments(
                    cmd = "cat smoke-report.log",
                    name = "Inspect smoke report",
                    timeout = 5L,
                ),
                result = StableSpawnTerminalResult.Failure("trace ".repeat(350)),
            ),
        ),
        IndexedAgentCommit(
            commitIndex = 3L,
            partIndex = 0,
            commit = AssistantMessage.Final(
                content = listOf(ContentItem.OutputText("Closed assistant answer: " + "answer ".repeat(200))),
                phase = MessagePhase.FinalAnswer,
            ),
        ),
        IndexedAgentCommit(
            commitIndex = 3L,
            partIndex = 1,
            commit = StableResponsesObservation(
                diagnostics = TokenCountDiagnostics(
                    requestedModel = ModelSlug,
                    responses = ResponsesRequestDiagnostics(
                        logicalRequestId = "smoke-seed-receipt-1",
                        providerId = ProviderId,
                        startedAt = "2027-01-02T00:00:00Z",
                        durationNs = 1_000_000L,
                        outcome = "Success",
                        attempts = emptyList(),
                    ),
                ),
            ),
        ),
        IndexedAgentCommit(
            commitIndex = 4L,
            partIndex = 0,
            commit = StableUserMessage(
                content = listOf(ContentItem.InputText("Active follow-up turn for PT31 wire smoke.")),
            ),
        ),
    )

    val boundary = ExecutionBoundary(
        frontier = MainTrackFrontier(
            revertClock = RevertClock(0L),
            turnClock = TurnClock(1L),
            mainTrackIndex = 4L,
        ),
        head = HistoryPosition(4L, 0),
        status = TurnStatus.Open,
        pending = PendingBoundary(position = null, items = emptyList()),
    )
    return ModelInput(
        boundary = boundary,
        settings = settings,
        window = ModelWindow(checkpoint = null, suffix = suffix),
        prefix = prefixSource,
        workspacePrefix = prefixSource,
        acpCursor = null,
    )
}

private class LoopbackResponsesStub(
    private val executor: ExecutorService,
) : AutoCloseable {
    private val seqGen = AtomicInteger(0)
    private val loopbackIpv4: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val server: HttpServer = HttpServer.create(
        InetSocketAddress(loopbackIpv4, 0),
        0,
    )

    val captured: CopyOnWriteArrayList<CapturedWireRequest> = CopyOnWriteArrayList()
    val errors: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
    val baseUrl: String

    init {
        server.executor = executor
        server.createContext("/v1/responses") { exchange -> handleResponses(exchange) }
        server.createContext("/") { exchange -> handleUnexpected(exchange) }
        server.start()
        val boundHost = server.address.address.hostAddress
        check(boundHost == "127.0.0.1") { "Expected 127.0.0.1 binding, got $boundHost" }
        baseUrl = "http://$boundHost:${server.address.port}/v1"
    }

    private fun handleResponses(exchange: HttpExchange) {
        try {
            check(exchange.requestMethod.equals("POST", ignoreCase = true)) {
                "Expected POST /v1/responses, got ${exchange.requestMethod} ${exchange.requestURI}"
            }
            val auth = exchange.requestHeaders.getFirst("Authorization")
            check(auth == "Bearer $SyntheticBearerToken") {
                "Unexpected Authorization header on loopback stub."
            }

            val rawBytes = exchange.requestBody.use { it.readBytes() }
            val contentEncoding = exchange.requestHeaders.getFirst("Content-Encoding")?.trim()?.lowercase()
            val bodyBytes = when (contentEncoding) {
                null, "", "identity" -> rawBytes
                "gzip" -> GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
                else -> error("Unsupported Content-Encoding on loopback stub: '$contentEncoding'")
            }
            val bodyText = String(bodyBytes, StandardCharsets.UTF_8)
            val root = OpenAiJsonCodec.parseToJsonElement(bodyText) as? JsonObject
                ?: error("Expected JSON object request body on /v1/responses.")

            val seq = seqGen.incrementAndGet()
            val model = (root["model"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?: error("Request #$seq missing string field 'model'.")
            check(model == ModelSlug) {
                "Request #$seq expected model '$ModelSlug', got '$model'."
            }

            val storePrimitive = root["store"] as? JsonPrimitive
                ?: error("Request #$seq missing boolean field 'store'.")
            check(!storePrimitive.isString && storePrimitive.booleanOrNull == false) {
                "Request #$seq expected store=false, got $storePrimitive."
            }

            val streamPrimitive = root["stream"] as? JsonPrimitive
                ?: error("Request #$seq missing boolean field 'stream'.")
            check(!streamPrimitive.isString && streamPrimitive.booleanOrNull == true) {
                "Request #$seq expected stream=true, got $streamPrimitive."
            }

            val parallelElement = root["parallel_tool_calls"]
                ?: error("Request #$seq missing required field 'parallel_tool_calls'.")
            val parallelPrimitive = parallelElement as? JsonPrimitive
                ?: error("Request #$seq field 'parallel_tool_calls' must be a JSON boolean, got $parallelElement")
            check(!parallelPrimitive.isString) {
                "Request #$seq field 'parallel_tool_calls' must be a JSON boolean, got string $parallelPrimitive"
            }
            val parallelToolCalls = parallelPrimitive.booleanOrNull
                ?: error("Request #$seq field 'parallel_tool_calls' is not a JSON boolean: $parallelPrimitive")

            val toolsArray = root["tools"] as? JsonArray
                ?: error("Request #$seq missing array field 'tools'.")
            check(toolsArray.isNotEmpty()) {
                "Request #$seq expected non-empty 'tools' array."
            }

            val inputArray = root["input"] as? JsonArray
                ?: error("Request #$seq missing array field 'input'.")
            check(inputArray.isNotEmpty()) {
                "Request #$seq expected non-empty 'input' array."
            }

            val betaHeader = exchange.requestHeaders.getFirst("x-codex-beta-features")?.trim()
            val hasRemoteV2Header = betaHeader == "remote_compaction_v2"
            val lastInputType = (inputArray.last() as? JsonObject)
                ?.get("type")
                ?.let { it as? JsonPrimitive }
                ?.takeIf { it.isString }
                ?.contentOrNull
            val hasCompactionTrigger = lastInputType == "compaction_trigger"
            check(hasRemoteV2Header == hasCompactionTrigger) {
                "Request #$seq RemoteV2 header/body mismatch: betaHeader='$betaHeader', lastInputType='$lastInputType'."
            }
            val kind = if (hasRemoteV2Header) WireRequestKind.RemoteV2Compact else WireRequestKind.Sample

            captured += CapturedWireRequest(
                seq = seq,
                kind = kind,
                path = exchange.requestURI.path,
                model = model,
                parallelToolCalls = parallelToolCalls,
                toolCount = toolsArray.size,
                inputCount = inputArray.size,
            )

            val ssePayload = when (kind) {
                WireRequestKind.Sample -> buildSampleSse(seq, model)
                WireRequestKind.RemoteV2Compact -> buildRemoteV2CompactionSse(seq, model)
            }
            val responseBytes = ssePayload.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-cache")
            exchange.responseHeaders.add("x-request-id", "smoke-req-$seq")
            exchange.sendResponseHeaders(200, responseBytes.size.toLong())
            exchange.responseBody.use { out ->
                out.write(responseBytes)
                out.flush()
            }
        } catch (failure: Throwable) {
            errors += failure
            runCatching {
                val errBytes = """{"error":{"type":"smoke_stub_error","message":"Loopback stub assertion failed"}}"""
                    .toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.sendResponseHeaders(500, errBytes.size.toLong())
                exchange.responseBody.use { it.write(errBytes) }
            }
        } finally {
            exchange.close()
        }
    }

    private fun handleUnexpected(exchange: HttpExchange) {
        try {
            val message = "Unexpected HTTP request to loopback stub: ${exchange.requestMethod} ${exchange.requestURI}"
            errors += IllegalStateException(message)
            val bytes = """{"error":{"type":"not_found","message":"Unexpected path"}}""".toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(404, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        } finally {
            exchange.close()
        }
    }

    private fun buildSampleSse(seq: Int, model: String): String {
        val responseId = "resp_smoke_sample_$seq"
        val itemId = "msg_smoke_sample_$seq"
        val finalItem = """{"id":"$itemId","type":"message","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"$SampleReplyText"}]}"""
        return buildString {
            appendSse(
                "response.created",
                """{"type":"response.created","response":{"id":"$responseId","status":"in_progress","model":"$model","output":[]}}""",
            )
            appendSse(
                "response.output_item.added",
                """{"type":"response.output_item.added","output_index":0,"item":{"id":"$itemId","type":"message","role":"assistant","content":[]}}""",
            )
            appendSse(
                "response.content_part.added",
                """{"type":"response.content_part.added","item_id":"$itemId","output_index":0,"content_index":0,"part":{"type":"output_text","text":""}}""",
            )
            appendSse(
                "response.output_text.delta",
                """{"type":"response.output_text.delta","item_id":"$itemId","output_index":0,"content_index":0,"delta":"$SampleReplyText"}""",
            )
            appendSse(
                "response.output_text.done",
                """{"type":"response.output_text.done","item_id":"$itemId","output_index":0,"content_index":0,"text":"$SampleReplyText"}""",
            )
            appendSse(
                "response.content_part.done",
                """{"type":"response.content_part.done","item_id":"$itemId","output_index":0,"content_index":0,"part":{"type":"output_text","text":"$SampleReplyText"}}""",
            )
            appendSse(
                "response.output_item.done",
                """{"type":"response.output_item.done","output_index":0,"item":$finalItem}""",
            )
            appendSse(
                "response.completed",
                """{"type":"response.completed","response":{"id":"$responseId","status":"completed","model":"$model","end_turn":true,"output":[$finalItem],"usage":{"input_tokens":128,"output_tokens":12,"total_tokens":140}}}""",
            )
            append("data: [DONE]\n\n")
        }
    }

    private fun buildRemoteV2CompactionSse(seq: Int, model: String): String {
        val responseId = "resp_smoke_compact_$seq"
        val itemId = "cmp_smoke_$seq"
        val encrypted = "smoke-compact-v2-cipher-$seq"
        val compactionItem = """{"type":"compaction","id":"$itemId","encrypted_content":"$encrypted"}"""
        return buildString {
            appendSse(
                "response.created",
                """{"type":"response.created","response":{"id":"$responseId","status":"in_progress","model":"$model","output":[]}}""",
            )
            appendSse(
                "response.output_item.done",
                """{"type":"response.output_item.done","output_index":0,"item":$compactionItem}""",
            )
            appendSse(
                "response.completed",
                """{"type":"response.completed","response":{"id":"$responseId","status":"completed","model":"$model","output":[$compactionItem],"usage":{"input_tokens":128,"output_tokens":16,"total_tokens":144}}}""",
            )
            append("data: [DONE]\n\n")
        }
    }

    private fun StringBuilder.appendSse(event: String, data: String) {
        append("event: ").append(event).append('\n')
        append("data: ").append(data).append("\n\n")
    }

    override fun close() {
        var firstFailure: Throwable? = null
        firstFailure = runCleanupStep(firstFailure) { server.stop(0) }
        firstFailure = runCleanupStep(firstFailure) { executor.shutdownNow() }
        firstFailure = runCleanupStep(firstFailure) { executor.awaitTermination(5, TimeUnit.SECONDS) }
        if (firstFailure != null) {
            throw firstFailure
        }
    }
}

private fun runCleanupStep(primary: Throwable?, action: () -> Unit): Throwable? = try {
    action()
    primary
} catch (failure: Throwable) {
    if (primary == null) {
        failure
    } else {
        primary.addSuppressed(failure)
        primary
    }
}

private object UnusedAcpClientConfigStore : AcpClientConfigStore {
    override suspend fun listClientConfigs(caller: UserContext): List<AcpClientConfig> = emptyList()
    override suspend fun bindClientConfig(caller: UserContext, id: String): AcpClientConfig? = null
    override suspend fun upsertClientConfig(
        caller: UserContext,
        owner: ResourceOwner,
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = error("ACP store unused in Responses wire smoke.")

    override suspend fun deleteClientConfig(
        caller: UserContext,
        owner: ResourceOwner,
        id: String,
    ): Boolean = error("ACP store unused in Responses wire smoke.")

    override suspend fun cacheClientConfigOptions(
        caller: UserContext,
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = error("ACP store unused in Responses wire smoke.")

    override suspend fun transferClientConfigScope(
        caller: UserContext,
        id: String,
        targetScope: ResourceScope,
    ): AcpClientScopeTransferResult = error("ACP store unused in Responses wire smoke.")
}

private object UnusedAcpEnvironmentBridgeProvider : AcpEnvironmentBridgeProvider {
    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = emptyList()
    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? = null
    override suspend fun probe(
        environmentId: String,
        command: String,
        args: List<String>,
        cwd: String?,
        timeoutMs: Long,
    ): AcpLocalProbeOutcome = error("ACP probe unused in Responses wire smoke.")
}

private object UnusedAcpLocalCallClient : AcpLocalCallClient {
    override suspend fun acquire(target: AcpLocalTarget, mode: AcpLocalAcquireMode): AcpLocalAcquireOutcome =
        error("ACP call client unused in Responses wire smoke.")

    override suspend fun stagePrompt(binding: AcpCallBinding, stageId: String, payloadBytes: ByteArray): AcpLocalStageOutcome =
        error("ACP call client unused in Responses wire smoke.")

    override suspend fun abortStage(binding: AcpCallBinding, stageId: String): Unit =
        error("ACP call client unused in Responses wire smoke.")

    override suspend fun authorizePrompt(
        binding: AcpCallBinding,
        stageId: String,
        step: AcpWriteStep,
        writeTimeoutMs: Long,
    ): Boolean = error("ACP call client unused in Responses wire smoke.")

    override suspend fun cancelPrompt(
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
        allowCancellingPhase: Boolean,
    ): AcpLocalCancelStatus = error("ACP call client unused in Responses wire smoke.")

    override suspend fun writeConfig(
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        step: AcpWriteStep,
        timeoutMs: Long,
    ): AcpLocalConfigOutcome = error("ACP call client unused in Responses wire smoke.")

    override fun observeEventChunks(binding: AcpCallBinding): Flow<EnvironmentControlFrame.AcpLocalEventChunk> =
        emptyFlow()

    override suspend fun ackEvents(binding: AcpCallBinding, ackedChunks: Long): Unit =
        error("ACP call client unused in Responses wire smoke.")

    override suspend fun release(call: AcpCallIdentity, attachmentGeneration: Long?, retireAfterUse: Boolean): Unit =
        error("ACP call client unused in Responses wire smoke.")

    override suspend fun lookupLiveBinding(
        agentId: AgentId,
        envId: String,
        generation: Long,
        clientId: String,
        cwd: String,
        launchHash: String,
        externalSessionId: String?,
        pin: AcpCallPin,
    ): Pair<AcpCallIdentity, AcpCallBinding>? = null

    override suspend fun clearSettledCall(call: AcpCallIdentity): Boolean = false

    override suspend fun hasLiveProcess(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        false

    override suspend fun captureRetirement(agentId: AgentId): AcpRetirement? = null
}
