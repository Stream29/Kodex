package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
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
    ProgressNote,
    Notice,
    Reasoning,
    Tool,
    Patch,
    RequestUserInput,
    PlanUpdate,
    ContextCompaction,
    TurnStatus,
    WorkEvent,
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
        is StableScheduleEvent,
        is IndexEvent.NoSteer.SubagentCreated,
        is StableSubagentCompletedEvent,
        is StableSubagentAskEvent,
            -> HistoryItemKind.Message

        is StableAskUserEvent -> HistoryItemKind.RequestUserInput
        is IndexEvent.NoSteer.ProgressNote -> HistoryItemKind.ProgressNote
        is IndexEvent.NoSteer.CompactionRejected,
        is IndexEvent.NoSteer.FailureNotice -> HistoryItemKind.Notice
        is StableReasoning -> HistoryItemKind.Reasoning
        is CompactionPoint -> HistoryItemKind.ContextCompaction
        is IndexEvent.Steer.TurnAborted -> HistoryItemKind.TurnStatus
        is StablePatch -> HistoryItemKind.Patch
        is IndexEvent.NoSteer.PlanUpdate -> HistoryItemKind.PlanUpdate
        is StableTerminalExitedEvent, is Work.Event, is UnknownWork, is StablePlanUpdate -> HistoryItemKind.WorkEvent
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
            } else Row(before.commitIndex, before.partIndex)
        }
        while (isCurrent()) {
            val query = AgentHistoryQuery.ChildEvent(head, completion.childAgentId, ChildKind.Creation, 0L, cursor)
            val result = agentState.projection.readAt(query) as AgentHistoryResult.ChildEvent
            if (!isCurrent()) return null
            when (val match = result.match) {
                is ChildMatch.Matched -> return match.row
                ChildMatch.NotFound -> return null
                is ChildMatch.ScanBudgetReached -> {
                    check(match.resumeCursor < cursor.commitIndex ||
                        match.resumeCursor == cursor.commitIndex && cursor.partIndex > 0) { "Child cursor did not advance." }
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

private val historyLogger = KotlinLogging.logger("History")
