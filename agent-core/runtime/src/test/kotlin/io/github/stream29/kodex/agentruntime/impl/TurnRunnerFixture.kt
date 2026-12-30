package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.agentturn.contract.SwitchDecisionStatus
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.asEvidence
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.provider.llm.CheckpointCommit
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.LlmProvider
import io.github.stream29.kodex.provider.llm.LlmTurn
import io.github.stream29.kodex.provider.llm.ModelResponse
import io.github.stream29.kodex.provider.llm.ProviderTurn
import io.github.stream29.kodex.provider.llm.RemoteToolWrites
import io.github.stream29.kodex.provider.llm.RequestControl
import io.github.stream29.kodex.provider.llm.RequestWrites
import io.github.stream29.kodex.provider.llm.SteerPreflightResult
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow

internal val testAgent = AgentId(101)
internal val testSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/test"),
    runner = AgentRunnerSettings.fresh(
        LlmConfig.Codex("test-provider", OpenAiModelId("test-model"), ReasoningEffort.Medium),
    ),
)

internal suspend fun MutableKodexAgentStorage.append(vararg commits: AgentCommit): Long {
    val at = currentMainTrackFrontier()
    return commitIfAt(at.revertClock, at.turnClock, at.mainTrackIndex, commits.toList())
}

internal fun steer(id: String) = TurnControl.Steer(id, events = listOf(
    StableUserMessage(listOf(ContentItem.InputText(id))),
))

internal val testNow = Instant.parse("2026-12-11T00:00:00Z")

internal fun pendingAwait(id: String) = PendingAwait(
    id, arguments = AwaitEventArguments(message = "Wait for event input", timeoutSeconds = 1),
    timeoutAt = testNow + 1.seconds,
)

internal fun pendingSpawnTerminalAwait(callId: String) = PendingSpawnTerminalAwait(
    callId = callId,
    arguments = SpawnTerminalArguments(cmd = "echo ok", name = "build", timeout = 10),
    terminalId = ScriptRunRef.forAgent(testAgent.value, 1L),
    startedAt = testNow,
    timeoutAt = testNow + 10.seconds,
)

internal fun runtimeForTest(
    storage: MutableKodexAgentStorage,
    store: TurnStore,
    provider: LlmProvider,
    turnNotificationCallbacks: TurnNotificationCallbacks,
    recoverInterruptedTurns: Boolean = false,
) = buildMasterAgentRuntime(
    storage = storage,
    dependencies = KodexAgentDependencies(
        llm = provider,
        contextSources = AgentContextSourceSettings(),
        cwdEnvironmentName = { "test" },
        loadAgentPath = { emptyList() },
        toolSetFactory = { _, _, _ -> emptyList<Tool>() to NoopSpawnTerminalClient },
    ),
    turnStore = store,
    recoverInterruptedTurns = recoverInterruptedTurns,
    executionReconfigureHooks = object : ExecutionReconfigureHooks {
        override suspend fun onReconfigured(
            agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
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
    guardDirectory = { _, _ -> error("Unexpected directory change.") },
)

internal class ScriptedProvider(
    private val sample: suspend RequestWrites.(ProviderTurn) -> RequestFinish,
) : LlmProvider {
    override val admission = scriptedAdmission
    override suspend fun retire(agentId: AgentId) = Unit

    override fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        writes: RequestWrites,
        control: RequestControl,
        remote: RemoteToolWrites,
    ): LlmTurn = object : LlmTurn {
        override suspend fun beforeConsumeSteer(settings: KodexAgentSettings, controlsVersion: Long) =
            SteerPreflightResult.Ready

        override suspend fun requestLlm(
            settings: KodexAgentSettings, turn: ProviderTurn,
            prefix: AgentContextPrefixSource, workspacePrefix: AgentContextPrefixSource,
        ) = ModelResponse(writes.sample(turn), batch = null)

        override suspend fun compact(
            settings: KodexAgentSettings, prefix: AgentContextPrefixSource, commandId: String, checkpoint: CheckpointCommit,
        ): Long = error("Unexpected compaction.")

        override suspend fun reconfigure(
            frontier: MainTrackFrontier, source: KodexAgentSettings, target: KodexAgentSettings,
            prefixSource: AgentContextPrefixSource, frozenPending: List<PendingRecord>,
            settled: List<AgentCommit.CompletedTool>, resume: Boolean, commandId: String,
            revalidateTarget: (suspend () -> Unit)?,
            decision: SwitchDecision,
        ): SwitchLlmResult {
            // Safepoint traces only change the Codex model and park without resuming.
            val runner = source.runner as? AgentRunnerSettings.Responses
            val next = target.runner as? AgentRunnerSettings.Responses
            val sourceConfig = (runner?.providerConfig as? Recorded.Current)?.value as? LlmConfig.Codex
            val nextConfig = (next?.providerConfig as? Recorded.Current)?.value as? LlmConfig.Codex
            val plannedPauseIndex = writes.storage.currentHead().headIndex + 1L
            val validPause = target.pausedThrough == null ||
                target.pausedThrough == source.pausedThrough ||
                target.pausedThrough == plannedPauseIndex
            if (resume || runner == null || next == null || sourceConfig == null || nextConfig == null ||
                !validPause ||
                target.copy(pausedThrough = source.pausedThrough) !=
                source.copy(runner = runner.copy(providerConfig = Recorded.Current(sourceConfig.copy(model = nextConfig.model))))
            ) return SwitchLlmResult.Rejected(SwitchLlmRejection.Unsupported)
            require(frozenPending.all { it is PendingAwait } && settled.size == frozenPending.size)
            require(writes.storage.agentId == decision.agentId) {
                "SwitchDecision.agentId (${decision.agentId.value}) does not match storage agentId (${writes.storage.agentId?.value})."
            }
            require(decision.revertClock == frontier.revertClock) {
                "SwitchDecision.revertClock (${decision.revertClock.value}) does not match frontier (${frontier.revertClock.value})."
            }
            require(decision.commandId == commandId) {
                "SwitchDecision.commandId (${decision.commandId}) does not match commandId ($commandId)."
            }
            require(decision.status == SwitchDecisionStatus.Applied) {
                "SwitchDecision.status must be Applied when changing settings, got ${decision.status}."
            }
            val commits = buildList<AgentCommit> {
                if (frozenPending.isNotEmpty()) {
                    add(Snapshot.PendingTools(emptyList()))
                    addAll(settled)
                }
                add(target)
                add(decision.copy(blocked = false).asEvidence())
            }
            val index = writes.commit(
                frontier, commits, replayThrough = writes.storage.currentHead().headIndex,
                expectedPending = frozenPending.takeIf { it.isNotEmpty() },
            )
            return SwitchLlmResult.Applied(index, compacted = false, continuationReused = false)
        }

        override fun reset() = Unit
        override fun close() = Unit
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
