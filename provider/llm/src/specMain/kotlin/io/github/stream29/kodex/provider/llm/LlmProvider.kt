package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.openai.ToolSpec

/** Shared application resources. Only an acquired turn receives write capabilities. */
public interface LlmProvider {
    public val admission: ExecutionAdmission

    public fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        writes: RequestWrites,
        control: RequestControl,
        remote: RemoteToolWrites,
    ): LlmTurn

    public suspend fun retire(agentId: AgentId)

    public fun isIsolatedUnavailable(settings: KodexAgentSettings): Boolean =
        settings.runner is AgentRunnerSettings.Gemini || settings.runner is AgentRunnerSettings.Responses
}

public class ModelResponse(public val finish: RequestFinish, public val batch: LocalToolBatch?)

/** Created only after the request confirms its own ordinary calls at the original frontier. */
public abstract class LocalToolBatch internal constructor() {
    public abstract val originalBatch: List<PendingRecord>
    public abstract fun confirmTerminalBinding(original: PendingSpawnTerminal, updatedPending: PendingSpawnTerminal)
    public abstract suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Long
}

public expect fun visibleToolSpecs(handlers: List<ToolSpec>): List<ToolSpec>

public interface LlmTurn : AutoCloseable {
    public suspend fun beforeConsumeSteer(settings: KodexAgentSettings, controlsVersion: Long): SteerPreflightResult
    public suspend fun requestLlm(
        settings: KodexAgentSettings,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        workspacePrefix: AgentContextPrefixSource,
    ): ModelResponse

    public suspend fun compact(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource,
        commandId: String,
        checkpoint: CheckpointCommit,
    ): Long

    public suspend fun reconfigure(
        frontier: MainTrackFrontier,
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        prefixSource: AgentContextPrefixSource,
        frozenPending: List<PendingRecord>,
        settled: List<AgentCommit.CompletedTool>,
        resume: Boolean,
        commandId: String,
        revalidateTarget: (suspend () -> Unit)? = null,
        decision: SwitchDecision,
    ): SwitchLlmResult

    public fun reset()
}
