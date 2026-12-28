package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentHistoryCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Stable metadata and already-fetched commit payload needed to construct one history item
 * without a second storage round-trip.
 */
internal data class HistoryItemDescriptor(
    val index: Long,
    val source: HistoryItemSource,
    val kind: HistoryItemKind,
    val elapsed: Duration,
    val event: AgentCommit,
    val createdAt: Instant = Instant.DISTANT_PAST,
    val turnDuration: Duration? = null,
    val partIndex: Int = 0,
) {
    val key: HistoryRowKey get() = HistoryRowKey(index, partIndex)
}

internal enum class HistoryItemSource {
    Index,
    Work,
}

internal enum class HistoryItemKind {
    Message,
    Notice,
    Reasoning,
    Tool,
    Patch,
    RequestUserInput,
    TurnStatus,
    WorkEvent,
    SubagentEvent,
}

internal fun AgentCommit.toHistoryItemDescriptor(
    index: Long,
    source: HistoryItemSource,
    elapsed: Duration,
    createdAt: Instant = Instant.DISTANT_PAST,
    turnDuration: Duration? = null,
    partIndex: Int = 0,
): HistoryItemDescriptor = HistoryItemDescriptor(
    index = index,
    source = source,
    elapsed = elapsed,
    event = this,
    createdAt = createdAt,
    turnDuration = turnDuration,
    partIndex = partIndex,
    kind = when (this) {
        is StableUserMessage,
        is AssistantMessage,
        is IndexEvent.NoSteer.LegacyDeveloperMessage,
        is StableAgentMessage,
        is StableScheduleEvent -> HistoryItemKind.Message

        is SubagentHistoryCommit -> HistoryItemKind.SubagentEvent
        is StableAskUserEvent -> HistoryItemKind.RequestUserInput
        is IndexEvent.NoSteer.ProgressNote,
        is IndexEvent.NoSteer.CompactionRejected,
        is IndexEvent.NoSteer.FailureNotice -> HistoryItemKind.Notice
        is StableReasoning -> HistoryItemKind.Reasoning
        is IndexEvent.Steer.TurnAborted -> HistoryItemKind.TurnStatus
        is StablePatch -> HistoryItemKind.Patch
        is StableScriptRunExitedEvent, is Work.Event, is UnknownWork -> HistoryItemKind.WorkEvent
        is ExpandableToolCommit -> HistoryItemKind.Tool
        else -> throw IllegalArgumentException("Commit ${commitType.wireName} is not a history row.")
    },
)

/**
 * Projection and lifecycle boundary shared by every item VM owned by one history VM.
 */
internal class HistoryItemLoadContext(
    private val agentState: AgentHistorySource,
    private val scope: CoroutineScope,
    private val isGenerationCurrent: () -> Boolean,
    val isAcpExpanded: (String) -> Boolean = { false },
    val clearAcpExpansion: (String) -> Unit = {},
) {
    fun launch(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        block: suspend () -> Unit,
    ): Job = scope.launch(start = start) { block() }

    fun isCurrent(): Boolean = isGenerationCurrent()

    fun <S : Any> observeFailures(
        state: StateFlow<S>,
        failure: (S) -> HistoryReadFailure?,
        retry: (S) -> Unit,
    ): Job = scope.launch {
        observeReadRecovery(
            state.map { current -> current.takeIf { failure(it) != null } },
            agentState.recoverySignal,
            agentState.coreReady,
            { agentState.isRetryableFailure(checkNotNull(failure(it)).cause) },
        ) { retry(it) }
    }

    fun reportFailure(descriptor: HistoryItemDescriptor, failure: Throwable): HistoryReadFailure {
        if (failure is CancellationException) throw failure
        historyLogger.error(failure) {
            "Failed to load History ${descriptor.source} entry ${descriptor.index} from agent ${agentState.projection.agentId}."
        }
        return HistoryReadFailure(failure)
    }
}

/** Cancels work and releases detail held by a group-local child that is about to be dropped. */
internal interface ReleasableHistoryItem {
    fun release()
}

internal fun HistoryItemViewModel.release() {
    (this as? ReleasableHistoryItem)?.release()
}

private val historyLogger = KotlinLogging.logger("History")
