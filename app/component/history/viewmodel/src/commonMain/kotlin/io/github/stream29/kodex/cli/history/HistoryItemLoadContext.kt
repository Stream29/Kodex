package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.ChildMatch
import io.github.stream29.kodex.agentstorage.contract.CreationLookup
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Stable metadata and already-fetched commit payload needed to construct one history item
 * without a second storage round-trip.
 */
internal data class HistoryItemDescriptor(
    val index: Int,
    val source: HistoryItemSource,
    val kind: HistoryItemKind,
    val elapsed: Duration,
    val event: AgentCommit,
    val createdAt: Instant = Instant.DISTANT_PAST,
    val turnDuration: Duration? = null,
    val ordinal: Int = 0,
) {
    val key: HistoryRowKey get() = HistoryRowKey(index, ordinal)
}

internal enum class HistoryItemSource {
    Index,
    Work,
}

internal enum class HistoryItemKind {
    Message,
    MessageCommit,
    Reasoning,
    Tool,
    Patch,
    RequestUserInput,
    PlanUpdate,
    ContextCompaction,
    TurnStatus,
    AgentLifecycle,
    Observation,
}

internal fun AgentCommit.toHistoryItemDescriptor(
    index: Int,
    source: HistoryItemSource,
    elapsed: Duration,
    createdAt: Instant = Instant.DISTANT_PAST,
    turnDuration: Duration? = null,
    ordinal: Int = 0,
): HistoryItemDescriptor = HistoryItemDescriptor(
    index = index,
    source = source,
    elapsed = elapsed,
    event = this,
    createdAt = createdAt,
    turnDuration = turnDuration,
    ordinal = ordinal,
    kind = when (this) {
        is StableUserMessage,
        is StableAssistantMessage,
        is StableDeveloperMessage,
        is StableAgentMessage,
        is StableScheduleEvent,
        is StableTerminalExitedEvent,
        is StableSubagentCreatedEvent,
        is StableSubagentCompletedEvent,
        is StableSubagentAskEvent,
            -> HistoryItemKind.Message

        is StableAskUserEvent -> HistoryItemKind.RequestUserInput
        is StableMessageCommit -> HistoryItemKind.MessageCommit
        is StableReasoning -> HistoryItemKind.Reasoning
        is CompactionCheckpoint -> HistoryItemKind.ContextCompaction
        is StableTurnAborted -> HistoryItemKind.TurnStatus
        is AgentLifecycleCommit -> HistoryItemKind.AgentLifecycle
        is StableRetry, is StableError -> HistoryItemKind.Observation
        is StablePatch -> HistoryItemKind.Patch
        is PlanCommit -> HistoryItemKind.PlanUpdate
        is ExpandableToolCommit -> HistoryItemKind.Tool

        is KodexAgentSettings, is LlmRequestMeta, is UnstableSnapshot, is AskUserSnapshot,
        is ContinuationCommit, is StableSwitchHandoff, is StableResponsesObservation, is StableGeminiModelSteps ->
            throw IllegalArgumentException("Commit ${commitType.wireName} is not a history row.")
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
    private val creation: CreationLookup? = null,
    private val head: TimelineHead = agentState.projection.currentHead(),
) {
    val agentId get() = agentState.projection.agentId

    fun launch(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        block: suspend () -> Unit,
    ): Job = scope.launch(start = start) { block() }

    fun isCurrent(): Boolean = isGenerationCurrent()

    suspend fun findSubagentCreation(before: HistoryRowKey, completion: StableSubagentCompletedEvent): IndexedAgentCommit? {
        if (!isCurrent()) return null
        var cursor = when (val lookup = checkNotNull(creation) { "Missing creation lookup for $before." }) {
            is CreationLookup.Found -> return lookup.creation
            CreationLookup.NotFound -> return null
            is CreationLookup.ScanBudgetReached -> if (lookup.resumeCursor <= before.commitIndex) {
                Row(lookup.resumeCursor, 0)
            } else Row(before.commitIndex, before.ordinal)
        }
        while (isCurrent()) {
            val query = AgentHistoryQuery.ChildEvent(head, completion.childAgentId, ChildKind.Creation, -1, cursor)
            val result = agentState.projection.readAt(query) as AgentHistoryResult.ChildEvent
            if (!isCurrent()) return null
            when (val match = result.match) {
                is ChildMatch.Matched -> return match.row
                ChildMatch.NotFound -> return null
                is ChildMatch.ScanBudgetReached -> {
                    check(match.resumeCursor < cursor.commitIndex ||
                        match.resumeCursor == cursor.commitIndex && cursor.ordinal > 0) { "Child cursor did not advance." }
                    cursor = Row(match.resumeCursor, 0)
                }
            }
        }
        return null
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

internal fun HistoryItemDescriptor.isFoldable(): Boolean = source == HistoryItemSource.Work

private val historyLogger = KotlinLogging.logger("History")
