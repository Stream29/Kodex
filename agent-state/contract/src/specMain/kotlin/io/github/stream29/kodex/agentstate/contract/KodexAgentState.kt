package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstate.impl.KodexAgentStateInvalidTransitionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Observable agent-state value.
 *
 * Stable values describe which next atomic operation is legal. Transient
 * values reserve state ownership while an atomic operation is in flight.
 */
public sealed interface KodexAgentStateValue {
    /** The storage contains no conversation item that can start a request. */
    public data object Empty : KodexAgentStateValue

    /** The latest conversation action is a user message. */
    public data object UserMessage : KodexAgentStateValue

    /** The latest completed conversation action is an assistant message. */
    public data object AssistantMessage : KodexAgentStateValue

    /**
     * The model emitted tool calls whose outputs have not all been persisted.
     *
     * @property events Pending locally executable clean events.
     * @throws IllegalArgumentException when [events] is empty.
     */
    public data class ToolPending(
        public val events: List<PendingToolCall>,
    ) : KodexAgentStateValue {
        init {
            require(events.isNotEmpty()) {
                "ToolPending requires at least one pending local tool event."
            }
        }
    }

    /** All tool outputs for the preceding tool-call batch have been persisted. */
    public data object ToolCompleted : KodexAgentStateValue

    /** A caller-initiated storage update is in flight. */
    public data object ExternalWrite : KodexAgentStateValue

    /** A single streaming turn (Responses or ACP) is in flight. */
    public sealed interface RequestResponse : KodexAgentStateValue {
        /** The request has started but has no active output item. */
        public data object Started : RequestResponse

        /** A currently streaming message output item. */
        public data class Message(
            public val events: SharedFlow<AgentStreamEvent>,
        ) : RequestResponse

        /** A currently streaming inter-Agent message output item. */
        public data class AgentMessage(
            public val events: SharedFlow<AgentStreamEvent>,
        ) : RequestResponse

        /** A currently streaming reasoning output item. */
        public data class Reasoning(
            public val events: SharedFlow<AgentStreamEvent>,
        ) : RequestResponse

        /** A currently streaming tool-call output item of any tool kind. */
        public data class ToolCall(
            public val events: SharedFlow<AgentStreamEvent>,
        ) : RequestResponse

        /** A currently streaming protocol item without a modeled semantic kind. */
        public data class Unknown(
            public val events: SharedFlow<AgentStreamEvent>,
        ) : RequestResponse
    }

    /** A context compaction request is in flight. */
    public data object Compacting : KodexAgentStateValue
}

/** Whether appending a user message is a legal next atomic operation. */
public val KodexAgentStateValue.canAppendUserMessage: Boolean
    get() = this == KodexAgentStateValue.Empty ||
        this == KodexAgentStateValue.UserMessage ||
        this == KodexAgentStateValue.AssistantMessage ||
        this == KodexAgentStateValue.ToolCompleted

/** Whether requesting a streaming turn continuation is legal. */
public val KodexAgentStateValue.canRequestResponseApi: Boolean
    get() = this == KodexAgentStateValue.UserMessage ||
        this == KodexAgentStateValue.AssistantMessage ||
        this == KodexAgentStateValue.ToolCompleted

/** Whether compacting the current model context is legal. */
public val KodexAgentStateValue.canCompact: Boolean
    get() = this == KodexAgentStateValue.UserMessage ||
        this == KodexAgentStateValue.AssistantMessage ||
        this == KodexAgentStateValue.ToolCompleted

/** Whether the state is stable (not mid-stream, mid-compaction, or mid-external-write). */
public val KodexAgentStateValue.isStableState: Boolean
    get() = when (this) {
        KodexAgentStateValue.Empty,
        KodexAgentStateValue.UserMessage,
        KodexAgentStateValue.AssistantMessage,
        is KodexAgentStateValue.ToolPending,
        KodexAgentStateValue.ToolCompleted,
        -> true
        KodexAgentStateValue.ExternalWrite,
        is KodexAgentStateValue.RequestResponse,
        KodexAgentStateValue.Compacting,
        -> false
    }

/**
 * Scope handed to an [AgentLlmProvider] inside [ProviderHost.withStreamingTurn].
 *
 * State ownership is held as [KodexAgentStateValue.RequestResponse] outside the short write lock;
 * every storage commit reacquires the write lock and advances [KodexAgentState.latestIndex].
 */
public interface StreamingTurnScope {
    public val snapshotIndex: Int
    public val settings: KodexAgentSettings

    /** Publishes a new active output stream of [kind] for FHP-07 live streaming. */
    public fun startOutput(kind: AgentStreamKind): MutableSharedFlow<AgentStreamEvent>

    /** Resets the published streaming state back to [KodexAgentStateValue.RequestResponse.Started]. */
    public fun finishOutput()

    /** Atomically persists [commits] at the next storage index while holding streaming ownership. */
    public suspend fun commitInFlight(commits: List<AgentCommit>): Int

    /** Atomically transforms and persists the latest [KodexAgentSettings] while holding streaming ownership. */
    public suspend fun updateSettingsInFlight(transform: (KodexAgentSettings) -> KodexAgentSettings): Int?
}

/**
 * Result of an atomic execution reconfiguration via [KodexAgentState.reconfigureExecution].
 */
public data class ReconfigureExecutionResult(
    public val matched: Boolean,
    public val committedIndex: Int,
    public val settings: KodexAgentSettings,
)

/**
 * Observable atomic agent state.
 */
public interface KodexAgentState : CoroutineScope {
    /** Safe diagnostic for the most recently completed response attempt, if available. */
    public val lastResponseFailure: OpenAiFailureDiagnostic?
        get() = null

    /** Current atomic state value. */
    public val state: StateFlow<KodexAgentStateValue>

    /** Last successfully observed globally visible storage snapshot index. */
    public val latestIndex: StateFlow<Int>

    /** Owning session/agent identifier delegated from [storage], or `null` for standalone storage. */
    public val agentId: AgentId?
        get() = storage.agentId

    /** Read-only persisted agent data. */
    public val storage: KodexAgentStorage

    /** Authoritative Turn runtime and control channel store. */
    public val turnStore: TurnStore

    public suspend fun getPendingSteer(): List<AgentCommit.Steerable> =
        turnStore.listPendingSteers(agentId ?: AgentId(0))

    public fun subscribePendingSteer(): Flow<List<AgentCommit.Steerable>> =
        turnStore.subscribePendingSteers(agentId ?: AgentId(0))

    public suspend fun <T> modify(
        block: suspend (MutableKodexAgentStorage) -> T,
    ): T

    /** Keeps execution settings fixed against local writes while [block] runs in a stable or streaming state. */
    public suspend fun <T> withExecutionSettings(block: suspend (KodexAgentSettings) -> T): T

    /** Appends the delegation's history anchor without changing the current conversation phase. */
    public suspend fun recordSubagentCreation(event: StableSubagentCreatedEvent)

    /** Runs a command effect under the state write boundary and refreshes the local projection. */
    public suspend fun <T> modifyControl(block: suspend (ControlCommandStorage) -> T): T =
        modify { block(storage.requireControlCommandStorage()) }

    /**
     * Generic streaming turn primitive shared by Responses and ACP providers.
     *
     * Claims [KodexAgentStateValue.RequestResponse.Started] under the write lock, runs [block]
     * outside the write lock, and restores [latestIndex] and [state] from durable storage on exit.
     */
    public suspend fun <T> withStreamingTurn(
        allowEmpty: Boolean = false,
        block: suspend StreamingTurnScope.() -> T,
    ): T

    /**
     * Generic compaction primitive shared by `RemoteV2`, `LocalSummary`, and `AcpHandoff`.
     *
     * Claims [KodexAgentStateValue.Compacting] under the write lock, invokes [produceCheckpoint]
     * outside the write lock, then atomically commits the checkpoint + next window settings +
     * `LlmRequestMeta.Compaction(0L)` and restores durable state on exit.
     */
    public suspend fun withCompactingTurn(
        produceCheckpoint: suspend (snapshotIndex: Int, settings: KodexAgentSettings) -> CompactionCheckpoint,
    ): Int

    /** State-side compaction primitive for [ProviderHost.withCompactingTurn]. */
    public suspend fun withProviderCompaction(
        produce: suspend (snapshotIndex: Int, settings: KodexAgentSettings) -> ProviderCompaction,
    ): Int = throw UnsupportedOperationException("Provider compaction is not implemented.")

    /**
     * Legacy Responses API execution entry point (delegates to [withStreamingTurn]).
     */
    public suspend fun requestResponseApi(): RequestFinish

    /** Resolves the transient prefix for a provider that uses host context. */
    public suspend fun resolveLlmRequestPrefix(settings: KodexAgentSettings): List<ResponseItem.HistoryItem> = emptyList()

    /**
     * Requests context compaction using the configured compaction strategy.
     */
    public suspend fun compact(
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int

    /** Whether automatic context compaction is enabled for the current runner/provider. */
    public suspend fun isAutoCompactionEnabled(): Boolean = true

    public suspend fun steer(events: List<AgentCommit.Steerable>): Int

    public suspend fun consumeSteer(): List<AgentCommit.Steerable>

    public suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int

    /**
     * Heals all non-[io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait]
     * records in the latest `UnstableSnapshot` (converting `PendingToolCall` to failed `CompletedTool`,
     * `PendingAcpToolCall` to failed `StableAcpToolCall`, and dropping orphan `PendingServerToolSearch`).
     */
    public suspend fun healOrphanedPendingRecords(
        message: String,
        includeAwaits: Boolean = false,
        onCommitted: (Int) -> Unit = {},
    ): Int

    public suspend fun updateSettings(settings: KodexAgentSettings): Int

    /**
     * Compares and sets non-execution settings (`name`, `requestUserInputMode`, `autoCompactionTokenLimit`,
     * `plan`, `goal`, `instructions`, `subagentCreationMode`).
     *
     * Rejects changes to `cwd` or `runner` — use [switchLlm] instead.
     */
    public suspend fun compareAndSetSettings(
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean

    /**
     * Atomically updates the Agent's cwd and runner (and optional handoff [checkpoint] / window
     * advancement) when the current frontier matches [expectNonce], state is stable non-`ToolPending`,
     * and there are no unanswered `AskUser` entries.
     */
    public suspend fun reconfigureExecution(
        expectNonce: Long?,
        targetEnvironmentId: String,
        targetCwd: String,
        targetRunner: AgentRunnerSettings,
        advanceWindow: Boolean = false,
        checkpoint: CompactionCheckpoint? = null,
    ): ReconfigureExecutionResult

    /**
     * Plans a switch at a safe point using only local history and the [targetCodec].
     * On success, settings, cursor, optional replay checkpoint, usage and any enclosing
     * control receipt are committed at one index against the captured frontier and owner.
     * A rejection leaves history unchanged. Cancellation and unknown storage outcomes are
     * not business rejections and must follow the normal control recovery path.
     */
    public suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult =
        SwitchLlmResult.Rejected(SwitchLlmRejection.Unsupported)

    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): AskUserEntry

    public suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
    ): AskUserEntry
}
