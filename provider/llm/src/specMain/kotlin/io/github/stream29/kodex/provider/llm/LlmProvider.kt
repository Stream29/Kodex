package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.AcpQuestionObligations
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Application resources. A driver receives no queue, writable storage or lifecycle handle. */
public interface LlmProvider {
    public val admission: ExecutionAdmission
    public fun openTurn(agentId: AgentId, specs: List<ToolSpec>, authority: ProviderAuthority): LlmTurn
    public fun windowPlanner(specs: List<ToolSpec>): LlmWindowPlanner
    /** Cancellable ACP environment wait for Q Steer prechecks. True when already online; false to reselect. */
    public suspend fun awaitAcpEnvironmentOnline(
        agentId: AgentId,
        settings: KodexAgentSettings,
        verifyAuthority: suspend () -> Unit,
        currentControlsVersion: suspend () -> Long,
        observeControlsVersion: () -> Flow<Long>,
        baselineControlsVersion: Long? = null,
        observeDirectoryChanges: () -> Flow<Unit> = { emptyFlow() },
    ): Boolean = true
    public suspend fun retire(agentId: AgentId)
    public fun isIsolatedUnavailable(settings: KodexAgentSettings): Boolean =
        settings.runner is AgentRunnerSettings.Gemini || settings.runner is AgentRunnerSettings.Responses
}

/** The exact projection used for pricing and one call. No retry or handoff state survives this stack. */
public data class ModelInput(
    public val boundary: ExecutionBoundary,
    public val settings: KodexAgentSettings,
    public val window: ModelWindow,
    public val prefix: AgentContextPrefixSource,
    public val workspacePrefix: AgentContextPrefixSource,
    public val acpCursor: AcpSessionCursor?,
) {
    init {
        val head = boundary.head
        val checkpoint = window.checkpoint
        require(checkpoint == null || (checkpoint.commit is CompactionPoint && head != null && checkpoint.position <= head))
        var last: HistoryPosition? = checkpoint?.position
        for (part in window.suffix) {
            val previous = last
            require(head != null && part.position <= head && (previous == null || previous < part.position))
            require(part.commit !is CompactionPoint)
            last = part.position
        }
        if (acpCursor != null) {
            val runner = settings.runner as AgentRunnerSettings.Acp
            require(acpCursor.cwd == settings.cwd && acpCursor.clientConfigId == runner.providerConfig.value.clientConfigId)
            require(head != null && acpCursor.through <= head)
        }
    }
}

/** Revalidate immediately before the actual send. Callers own cancellation and lease renewal. */
public interface ProviderAuthority {
    public suspend fun requireSend(input: ModelInput)
    public suspend fun requireAcpMutation(input: ModelInput, externalSessionId: String, commandId: String?)
    public suspend fun inspectAcpQuestions(expected: ExecutionBoundary?, cursor: AcpSessionCursor): AcpQuestionObligations =
        error("ACP native-ask inspection is unavailable on this authority.")
    public suspend fun createAcpNativeAsk(
        questions: RequestUserInputArgs,
        source: AskUserSource.AcpNative,
        fence: AcpNativeAskDispatchFence,
    ): AskUserCreation = error("ACP native-ask creation is unavailable on this authority.")
    public suspend fun withdrawPendingAcpNativeAsks(fence: AcpNativeAskDispatchFence): Boolean =
        error("ACP native-ask withdrawal is unavailable on this authority.")
    public fun observePreemptingControls(): Flow<Unit> = emptyFlow()
    public suspend fun hasValidPreemptingControl(): Boolean = false
    public suspend fun holdsTurnLease(): Boolean = true
}

public fun interface ProviderStreamSink {
    public suspend fun emit(event: AgentStreamEvent)
}

/** Raw group returned to the sampling layer, not a durable result or permission to run tools. */
public data class SampleGroup(
    public val parts: List<AgentCommit>,
    public val tools: List<PendingToolDraft>,
    public val installCursor: AcpSessionCursor? = null,
) {
    init { require(parts.isNotEmpty() || tools.isNotEmpty()) }
}

/** A classified failure of one send. Only the calling retry layer can authorize another attempt. */
public class SamplingFailure(
    public val kind: Kind,
    public val exposed: Boolean,
    public val retryAfterMs: Long?,
    cause: Throwable,
) : Exception(cause) {
    public enum class Kind { Transient, Rejected, PreviousIdRejected, PrivateDataRejected, ContextLengthExceeded }
    init { require(retryAfterMs == null || retryAfterMs >= 0L) }
    public val retryable: Boolean get() = !exposed && kind == Kind.Transient
}

public data class WindowPrice(
    public val inputTokens: Long,
    public val reservedOutputTokens: Long,
    public val capacity: Long,
    public val autoCompactThreshold: Long? = null,
) {
    init {
        require(inputTokens >= 0 && reservedOutputTokens >= 0 && capacity > 0)
        require(autoCompactThreshold == null || autoCompactThreshold > 0)
    }
    public val fits: Boolean get() = inputTokens < capacity - reservedOutputTokens
    public val exceedsAutoThreshold: Boolean
        get() = autoCompactThreshold != null && inputTokens >= autoCompactThreshold
}

public enum class LocalCompactionCause { SoftAuto, HardOverflow, Manual, Unreadable }

public sealed interface LocalCompactionPlan {
    public data class Selected(
        public val checkpoint: CompactionPoint,
        public val projectedCost: Long,
        public val nextPrivateInvalidThrough: HistoryPosition? = null,
    ) : LocalCompactionPlan

    public data class RevokeOnly(
        public val dropPreviousId: Boolean,
        public val nextPrivateInvalidThrough: HistoryPosition?,
    ) : LocalCompactionPlan

    public data object Unchanged : LocalCompactionPlan

    public data class Refused(
        public val message: String,
        public val minimumCapacityExceeded: Boolean = false,
        public val cause: Throwable? = null,
    ) : LocalCompactionPlan
}

public sealed interface SwitchWindowPlan {
    public data class Apply(
        public val nextSettings: KodexAgentSettings,
        public val checkpoint: CompactionPoint? = null,
        public val continuationReused: Boolean = false,
        public val revalidate: suspend () -> Unit = {},
    ) : SwitchWindowPlan

    public data class Rejected(
        public val code: String,
        public val message: String,
        public val unavailable: Boolean = false,
        public val cause: Throwable? = null,
    ) : SwitchWindowPlan
}

/** Pure read-only window selection and switch planning for CompactionLayer; never writes storage or opens turns. */
public interface LlmWindowPlanner {
    public suspend fun planLocalCompaction(
        agentId: AgentId,
        input: ModelInput,
        cause: LocalCompactionCause,
        settled: List<AgentCommit.CompletedTool> = emptyList(),
        interruptedPending: Boolean = false,
        incomingEvents: List<AgentCommit.Steerable> = emptyList(),
        rejectedCost: Long? = null,
        allowBareHandoff: Boolean = true,
        pendingEmptyAtGroup: (Long) -> Boolean = { true },
    ): LocalCompactionPlan

    public suspend fun planFailureDowngrade(
        agentId: AgentId,
        input: ModelInput,
        failure: SamplingFailure,
        sentCost: Long,
        priorRejectedCost: Long? = null,
        revokedOnce: Boolean = false,
        usedBareHandoff: Boolean = false,
        pendingEmptyAtGroup: (Long) -> Boolean = { true },
    ): LocalCompactionPlan

    public suspend fun planSwitch(
        agentId: AgentId,
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        input: ModelInput,
        settled: List<AgentCommit.CompletedTool> = emptyList(),
        interruptedPending: Boolean = false,
        resolvedPrevious: LlmConfig.Responses? = null,
        pendingEmptyAtGroup: (Long) -> Boolean = { true },
    ): SwitchWindowPlan
}

public sealed interface NativeAcpCompactionResult {
    public data class RetainedCursor(
        public val cursor: AcpSessionCursor,
        public val usageTokens: Long? = null,
    ) : NativeAcpCompactionResult

    public data object Unsupported : NativeAcpCompactionResult
    public data object NotAttempted : NativeAcpCompactionResult
    public data object Unconfirmed : NativeAcpCompactionResult
}

/** No autonomous retries, lifecycle writes, control selection or local tool launches. */
public interface LlmTurn : AutoCloseable {
    public suspend fun price(input: ModelInput): WindowPrice
    public suspend fun sampleOnce(input: ModelInput, preview: ProviderStreamSink): SampleGroup
    public suspend fun compactOnce(input: ModelInput, commandId: String?): CompactionPoint.Artifact?
    public suspend fun compactWindowOnce(input: ModelInput, commandId: String?): CompactionPoint? = null
    public suspend fun compactNativeAcpOnce(input: ModelInput, commandId: String): NativeAcpCompactionResult =
        NativeAcpCompactionResult.Unsupported
    public override fun close()
}

public expect fun visibleToolSpecs(handlers: List<ToolSpec>): List<ToolSpec>

/** Safe summary of a compaction failure for storage and user-visible errors. */
public class CompactionFailure internal constructor(
    public val reason: String?,
    public val message: String,
)

public expect fun Throwable.failureMessage(): String

public expect fun Throwable.responsesExitSummary(): String?

public expect fun Throwable.compactionFailure(): CompactionFailure
