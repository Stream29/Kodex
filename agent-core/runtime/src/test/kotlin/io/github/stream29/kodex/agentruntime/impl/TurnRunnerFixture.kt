package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.BoundTerminalInspector
import io.github.stream29.kodex.agentruntime.composition.BoundTerminalReadOnlyState
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.LlmProvider
import io.github.stream29.kodex.provider.llm.LlmTurn
import io.github.stream29.kodex.provider.llm.LlmWindowPlanner
import io.github.stream29.kodex.provider.llm.LocalCompactionCause
import io.github.stream29.kodex.provider.llm.LocalCompactionPlan
import io.github.stream29.kodex.provider.llm.ModelInput
import io.github.stream29.kodex.provider.llm.ProviderAuthority
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.SampleGroup
import io.github.stream29.kodex.provider.llm.SamplingFailure
import io.github.stream29.kodex.provider.llm.SwitchWindowPlan
import io.github.stream29.kodex.provider.llm.WindowPrice
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val testAgent = AgentId(101)
internal val testSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/test"),
    runner = AgentRunnerSettings.fresh(
        LlmConfig.Codex("test-provider", OpenAiModelId("test-model"), ReasoningEffort.Medium),
    ),
)

internal fun steer(id: String) = TurnControl.Steer(
    id,
    events = listOf(StableUserMessage(listOf(ContentItem.InputText(id)))),
)

internal val testNow = Instant.parse("2026-12-11T00:00:00Z")

internal fun pendingAwait(id: String) = PendingAwait(
    id,
    arguments = AwaitEventArguments(message = "Wait for event input", timeoutSeconds = 1),
    timeoutAt = testNow + 1.seconds,
)

internal fun pendingSpawnTerminalAwait(callId: String) = PendingSpawnTerminalAwait(
    callId = callId,
    arguments = SpawnTerminalArguments(cmd = "echo ok", name = "build", timeout = 10),
    terminalId = ScriptRunRef.forAgent(testAgent.value, 1L),
    startedAt = testNow,
    timeoutAt = testNow + 10.seconds,
)

internal fun finalReplyGroup(text: String = "done"): SampleGroup = SampleGroup(
    parts = listOf(AssistantMessage.Final(listOf(ContentItem.OutputText(text)))),
    tools = emptyList(),
)

internal fun runtimeForTest(
    storage: MutableKodexAgentStorage,
    store: TurnStore,
    provider: LlmProvider,
    turnNotificationCallbacks: TurnNotificationCallbacks,
    recoverInterruptedTurns: Boolean = false,
): AgentRuntime = buildMasterAgentRuntime(
    storage = storage,
    dependencies = KodexAgentDependencies(
        llm = provider,
        inspectBoundTerminal = BoundTerminalInspector { _, _ -> BoundTerminalReadOnlyState.MissingEvidence },
        contextSources = AgentContextSourceSettings(),
        cwdEnvironmentName = { "test" },
        loadAgentPath = { emptyList() },
        toolSetFactory = { _, _, _ -> emptyList<Tool>() to NoopSpawnTerminalClient },
    ),
    turnStore = store,
    recoverInterruptedTurns = recoverInterruptedTurns,
    executionReconfigureHooks = object : ExecutionReconfigureHooks {
        override suspend fun onReconfigured(
            agentId: AgentId,
            previous: KodexAgentSettings,
            applied: KodexAgentSettings,
            continuationReused: Boolean,
        ) = Unit

        override suspend fun onEnvironmentReverted(agentId: AgentId) = Unit
    },
    turnNotificationCallbacks = turnNotificationCallbacks,
    verifyBeforeStart = {},
)

internal val scriptedAdmission = ExecutionAdmission(
    resolveResponses = { recorded ->
        when (recorded) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> error("Unexpected legacy Responses configuration.")
        }
    },
    resolveGemini = { error("Unexpected Gemini configuration.") },
    acpDefaultModel = { _, _ -> error("Unexpected ACP configuration.") },
    guardDirectory = { _, target -> target to {} },
)

internal class ScriptedProvider(
    private val sample: suspend (ModelInput, ProviderStreamSink) -> SampleGroup,
) : LlmProvider {
    override val admission: ExecutionAdmission = scriptedAdmission

    override suspend fun retire(agentId: AgentId) = Unit

    override fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        authority: ProviderAuthority,
    ): LlmTurn = object : LlmTurn {
        override suspend fun price(input: ModelInput): WindowPrice = WindowPrice(
            inputTokens = 100L,
            reservedOutputTokens = 100L,
            capacity = 10_000L,
        )

        override suspend fun sampleOnce(
            input: ModelInput,
            preview: ProviderStreamSink,
        ): SampleGroup = sample(input, preview)

        override suspend fun compactOnce(
            input: ModelInput,
            commandId: String?,
        ): CompactionPoint.Artifact? = null

        override fun close() = Unit
    }

    override fun windowPlanner(specs: List<ToolSpec>): LlmWindowPlanner = object : LlmWindowPlanner {
        override suspend fun planLocalCompaction(
            agentId: AgentId,
            input: ModelInput,
            cause: LocalCompactionCause,
            settled: List<AgentCommit.CompletedTool>,
            interruptedPending: Boolean,
            incomingEvents: List<AgentCommit.Steerable>,
            rejectedCost: Long?,
            allowBareHandoff: Boolean,
            pendingEmptyAtGroup: (Long) -> Boolean,
        ): LocalCompactionPlan = LocalCompactionPlan.Unchanged

        override suspend fun planFailureDowngrade(
            agentId: AgentId,
            input: ModelInput,
            failure: SamplingFailure,
            sentCost: Long,
            priorRejectedCost: Long?,
            revokedOnce: Boolean,
            usedBareHandoff: Boolean,
            pendingEmptyAtGroup: (Long) -> Boolean,
        ): LocalCompactionPlan = LocalCompactionPlan.Unchanged

        override suspend fun planSwitch(
            agentId: AgentId,
            source: KodexAgentSettings,
            target: KodexAgentSettings,
            input: ModelInput,
            settled: List<AgentCommit.CompletedTool>,
            interruptedPending: Boolean,
            resolvedPrevious: LlmConfig.Responses?,
            pendingEmptyAtGroup: (Long) -> Boolean,
        ): SwitchWindowPlan = SwitchWindowPlan.Apply(nextSettings = target)
    }
}

internal fun scriptedProvider(
    admission: ExecutionAdmission = scriptedAdmission,
    priceInput: suspend (ModelInput) -> WindowPrice = {
        WindowPrice(
            inputTokens = 100L,
            reservedOutputTokens = 100L,
            capacity = 10_000L,
        )
    },
    planLocal: suspend (ModelInput, LocalCompactionCause) -> LocalCompactionPlan = { _, _ ->
        LocalCompactionPlan.Unchanged
    },
    sampleGroup: suspend (ModelInput, ProviderStreamSink) -> SampleGroup,
): LlmProvider = object : LlmProvider {
    override val admission: ExecutionAdmission = admission

    override suspend fun retire(agentId: AgentId) = Unit

    override fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        authority: ProviderAuthority,
    ): LlmTurn = object : LlmTurn {
        override suspend fun price(input: ModelInput): WindowPrice = priceInput(input)

        override suspend fun sampleOnce(
            input: ModelInput,
            preview: ProviderStreamSink,
        ): SampleGroup = sampleGroup(input, preview)

        override suspend fun compactOnce(
            input: ModelInput,
            commandId: String?,
        ): CompactionPoint.Artifact? = null

        override fun close() = Unit
    }

    override fun windowPlanner(specs: List<ToolSpec>): LlmWindowPlanner = object : LlmWindowPlanner {
        override suspend fun planLocalCompaction(
            agentId: AgentId,
            input: ModelInput,
            cause: LocalCompactionCause,
            settled: List<AgentCommit.CompletedTool>,
            interruptedPending: Boolean,
            incomingEvents: List<AgentCommit.Steerable>,
            rejectedCost: Long?,
            allowBareHandoff: Boolean,
            pendingEmptyAtGroup: (Long) -> Boolean,
        ): LocalCompactionPlan = planLocal(input, cause)

        override suspend fun planFailureDowngrade(
            agentId: AgentId,
            input: ModelInput,
            failure: SamplingFailure,
            sentCost: Long,
            priorRejectedCost: Long?,
            revokedOnce: Boolean,
            usedBareHandoff: Boolean,
            pendingEmptyAtGroup: (Long) -> Boolean,
        ): LocalCompactionPlan = LocalCompactionPlan.Unchanged

        override suspend fun planSwitch(
            agentId: AgentId,
            source: KodexAgentSettings,
            target: KodexAgentSettings,
            input: ModelInput,
            settled: List<AgentCommit.CompletedTool>,
            interruptedPending: Boolean,
            resolvedPrevious: LlmConfig.Responses?,
            pendingEmptyAtGroup: (Long) -> Boolean,
        ): SwitchWindowPlan = SwitchWindowPlan.Apply(nextSettings = target)
    }
}

internal object NoopSpawnTerminalClient : SpawnTerminalClient {
    override val activeSessions = MutableStateFlow<Map<ScriptRunRef, SpawnTerminalProcessSession>>(emptyMap())

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): SpawnTerminalStart = error("Unexpected terminal execution.")

    override fun close() = Unit
}
