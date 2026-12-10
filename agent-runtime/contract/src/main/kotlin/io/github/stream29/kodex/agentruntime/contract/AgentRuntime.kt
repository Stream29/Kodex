package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstate.contract.ReconfigureExecutionResult
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** Thrown when resume or explicit compaction attempts to enter an occupied runtime turn. */
public class ConcurrentAgentRuntimeResumeException : IllegalStateException(
    "Concurrent AgentRuntime execution is not allowed.",
)

/** Identity of an armed timeout in the latest persisted unstable snapshot. */
public data class PendingAwaitDeadline(
    public val snapshotIndex: Int,
    public val callId: String,
    public val timeoutAt: Instant,
)

/**
 * Transient stop event emitted by [AgentRuntime.stopEvents] when an accepted outer
 * [AgentRuntime.resume] turn stops at an assistant message or an unhandled non-cancellation failure.
 *
 * Cancellations, standalone [AgentRuntime.compact] calls, pre-admission rejections, and
 * `PendingAwait` parked waits do not emit stop events.
 */
public sealed interface AgentStopEvent {
    /** The assistant message produced at the end of this turn. */
    public data class AssistantMessage(
        public val message: StableAssistantMessage,
        public val commitIndex: Int,
    ) : AgentStopEvent

    /** Non-cancellation failure that terminated an accepted [AgentRuntime.resume] turn. */
    public data class UnhandledError(
        public val message: String?,
    ) : AgentStopEvent
}

/**
 * A fully composed Agent runtime for one Session.
 *
 * It retains the [KodexAgentState] state operations (including [steer] and
 * [consumeSteer] backed by [turnStore]) while coordinating one outer turn at
 * a time. Responding runtime layers observe [subscribePendingSteer] to
 * preempt in-flight model requests when steer is queued and call [consumeSteer]
 * only at legal insertion boundaries. The unified-exec client belongs to the
 * Session and is shared by both shell tools and observers.
 *
 * @property runningTurn The calling Job currently executing [resume] or explicit
 * [compact], or `null` when this runtime has no active turn. Automatic compaction
 * stays inside its existing resume turn. The slot remains occupied through cleanup
 * and is distinct from the owning Session's lifecycle Job. Recording the calling
 * Job does not itself detach execution from the caller's lifetime.
 * @property stopEvents Non-backpressuring stream (`replay = 0`, bounded `DROP_OLDEST` buffer)
 * of [AgentStopEvent]s emitted by this runtime whenever an accepted [resume] turn stops.
 * @property unifiedExecToolClient The session-scoped [UnifiedExecClient] shared
 * by this runtime's terminal tools.
 */
public interface AgentRuntime : KodexAgentState {
    /** Provider selection and residency belong to this runtime, not to the control caller. */
    public val llmProviders: AgentLlmProviderRegistry
        get() = AgentLlmProviderRegistry.Empty

    /** Resolves the target and switches at the safe point already owned by the caller. */
    public suspend fun switchLlm(request: SwitchLlmRequest): SwitchLlmResult {
        val target = llmProviders.resolve(request.cwd, request.providerConfig)
            ?: return SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable)
        return switchLlm(request, target.switchCodec)
    }

    /**
     * Runs one outer turn through the composed runtime layers.
     *
     * `PendingAwait` and any remaining unowned `PendingToolCall` items are
     * resolved within this [runningTurn] slot after inner `KodexToolRuntime` handling:
     * - Any non-`await_event` pending tool call left unmatched by `KodexToolRuntime` (such as an
     *   unknown or retired tool name emitted by the model) is completed as a failed tool output
     *   so the turn can continue instead of stalling in `ToolPending`.
     * - When pending steer is non-empty in [turnStore] at a pending `await_event` boundary, completes
     *   `await_event` with `AwaitEventOutput` and continues the turn to consume the steer.
     * - Otherwise checks watched lifecycle conditions and due timeouts. If none is ready, it
     *   parks the pending call and releases [runningTurn]. The persisted snapshot anchors future
     *   checks so a late observation cannot revive a cleared call.
     *
     * Emits the corresponding [AgentStopEvent] onto [stopEvents] when an accepted turn finishes
     * at an assistant message or an unhandled failure.
     *
     * The call returns `Unit`; callers inspect the inherited observable state
     * for its result. On cancellation, pending-tool cleanup is attempted
     * before the turn slot is released. A cleanup failure is attached to the
     * original cancellation as a suppressed exception, not substituted for it.
     *
     * @throws ConcurrentAgentRuntimeResumeException if another resume or
     * explicit compaction currently owns this runtime's turn slot.
     * @throws kotlinx.coroutines.CancellationException when execution is cancelled;
     * any failed pending-tool cleanup remains available as a suppressed exception.
     */
    public suspend fun resume()

    /** Claims the execution lease and handles queued control work without implying Resume. */
    public suspend fun drainControls(): Unit = resume()

    /** Signals when the worker can hand off wakeup consumption to the admitted turn. */
    public suspend fun drainControls(onLeaseAcquired: () -> Unit) {
        onLeaseAcquired()
        drainControls()
    }

    /** Installs the host's configuration validation and handoff executor. Called before queue execution. */
    public fun configureControlExecutor(executor: suspend (TurnControl.ReconfigureExecution) -> ControlResult) {}

    /** Commits a validated configuration while the control loop already owns the execution lease. */
    public suspend fun applyExecutionConfiguration(
        targetCwd: AgentCwd,
        targetRunner: AgentRunnerSettings,
        advanceWindow: Boolean,
        checkpoint: CompactionCheckpoint?,
    ): ReconfigureExecutionResult = reconfigureExecution(
        storage.currentFrontier().epoch, targetCwd.environmentId, targetCwd.path, targetRunner, advanceWindow, checkpoint,
    )

    /**
     * Same turn execution as [resume], signalling this invocation's admission before sampling.
     * @throws AgentResumeNotAdmittedException when state does not admit a new turn.
     */
    public suspend fun resume(onAccepted: () -> Unit)

    /**
     * Observe an actual failure publication from this invocation. A null admission callback
     * preserves [resume]'s synchronous (including empty history) semantics.
     */
    public suspend fun resumeWithFailureObservation(
        onAccepted: (() -> Unit)?,
        onFailureReported: () -> Unit,
    ) {
        if (onAccepted == null) resume() else resume(onAccepted)
    }

    /** Ephemeral identity of this owner, injected into the shells launched by it. */
    public val invocationId: String

    /** Rechecks a due, still-current deadline. The returned job belongs to this Runtime. */
    public fun requestAwaitDeadlineCheck(expected: PendingAwaitDeadline): Job

    /** Rechecks the watched terminal for the same pending call; never submits stale steer. */
    public fun requestAwaitTerminalCheck(expected: PendingAwait, terminalId: Int): Job

    /**
     * Runs explicit compaction within the same turn slot used by [resume].
     * Unlike a cancelled resume, this does not clear pending tool calls,
     * consume pending steer, emit [stopEvents], or start another resume.
     *
     * @throws ConcurrentAgentRuntimeResumeException if another resume or
     * explicit compaction currently owns this runtime's turn slot.
     */
    public override suspend fun compact(
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int

    /**
     * Synchronously enqueues [events] into [turnStore] via [steer] (no-op when empty) and
     * coordinates turn execution with [runningTurn]:
     * - When [runningTurn] is active, the running turn observes [subscribePendingSteer], preempts any
     *   in-flight model stream, and consumes the steer via [consumeSteer] at the next safe boundary
     *   (and if the active [resume] turn was just exiting before releasing [runningTurn], the
     *   runtime re-checks wakeable pending steer on slot release so no submission is stranded).
     * - When [runningTurn] is idle (`null`) and the Agent is in a wakeable state (not parked on
     *   crash-leftover non-await pending tool calls), launches [resume] asynchronously inside this
     *   [AgentRuntime]'s own [kotlinx.coroutines.CoroutineScope] (`UNDISPATCHED`) so [runningTurn]
     *   is occupied before [submit] returns.
     */
    public suspend fun submit(events: List<AgentCommit.Steerable>)

    /**
     * Synchronously commits first-time [response] for [askId] via [answerAskUser]
     * (updating `AskUserSnapshot` in durable storage and enqueuing `StableAskUserEvent` into
     * [turnStore]) and ensures [resume] is running under the same [runningTurn] handoff guarantee
     * as [submit].
     */
    public suspend fun submitAskUserAnswer(
        askId: AskId,
        response: RequestUserInputResponse,
    )

    public val runningTurn: StateFlow<Job?>

    /** The lease acquired by this exact local [job], if known. Never looks up a replacement. */
    public fun acquiredTurnId(job: Job): String? = null

    public val stopEvents: Flow<AgentStopEvent>

    public val unifiedExecToolClient: UnifiedExecClient

    /** Live visible ACP config options for this session when running an ACP runner. */
    public val acpConfigOptions: StateFlow<List<AcpConfigOption>>
        get() = EmptyAcpConfigOptions

    /** Updates an ACP session config option and persists the override into settings. */
    public suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption> {
        error("ACP provider is not configured for this runtime.")
    }

    /** Releases any resident ACP bridge attached to this runtime. */
    public suspend fun closeAcpBridge() {}

    /** Notifies the runtime that an environment daemon generation disconnected. */
    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {}

    /**
     * `true` when the owning session must remain resident (active turn, in-flight terminal start,
     * alive managed terminal, parked lifecycle observer, or in-flight legacy terminal handoff).
     * Completed historical terminal entries in post-exit retention do NOT hold residency.
     */
    public fun shouldHoldResidency(): Boolean =
        runningTurn.value != null || unifiedExecToolClient.hasActiveResidencyClaim
}

private val EmptyAcpConfigOptions: StateFlow<List<AcpConfigOption>> =
    kotlinx.coroutines.flow.MutableStateFlow(emptyList())

public class AgentResumeNotAdmittedException : IllegalStateException("The Agent cannot resume in its current state.")

/**
 * Convenience wrapper around [AgentRuntime.submit] for a single user message.
 */
public suspend fun AgentRuntime.submitUserMessage(content: List<ContentItem>) {
    if (content.isEmpty()) return
    submit(listOf(StableUserMessage(content)))
}
