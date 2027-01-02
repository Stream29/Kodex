package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentHistoryCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.ext.latestWindowPartAt
import io.github.stream29.kodex.tool.requestuserinput.InvalidAskUserException
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
public data class WorkIntervalSummary(
    @SerialName("first_position")
    public val firstPosition: HistoryPosition? = null,
    @SerialName("last_position")
    public val lastPosition: HistoryPosition? = null,
    @SerialName("item_count")
    public val itemCount: Int = 0,
    @SerialName("last_created_at")
    public val lastCreatedAt: Instant? = null,
    @SerialName("progress_note_count")
    public val progressNoteCount: Int = 0,
) {
    init {
        require(itemCount >= 0 && progressNoteCount >= 0) {
            "Invalid WorkIntervalSummary counts: itemCount=$itemCount, progressNoteCount=$progressNoteCount."
        }
        require((firstPosition == null) == (lastPosition == null)) {
            "WorkIntervalSummary endpoints must both be null or both be non-null."
        }
        if (firstPosition != null && lastPosition != null) {
            require(firstPosition <= lastPosition) {
                "Invalid WorkIntervalSummary position bounds: $firstPosition..$lastPosition."
            }
        }
    }
}

/**
 * One work-interval summary request within a stable timeline view.
 *
 * [range] is the authoritative server-computed interval. When [expectedBounds] is non-null, a
 * backend with endpoint probing (PostgreSQL) may skip `COUNT`/`MAX` aggregation only if the real
 * first and last `WorkSpan` positions in [range] exactly match [expectedBounds].
 */
public data class ConditionalWorkIntervalRequest(
    public val range: PositionSpan,
    public val expectedBounds: PositionSpan? = null,
)

/** Outcome of one [KodexAgentStorage.summarizeWorkIntervalsConditional] slot. */
public sealed interface ConditionalWorkIntervalResult {
    public data class Computed(public val summary: WorkIntervalSummary) : ConditionalWorkIntervalResult
    public data object Reused : ConditionalWorkIntervalResult
}

/** Main history projection. The separate History Index still includes all [CommitType.IndexCommitTypes]. */
public enum class HistoryProjectionScope {
    /** Sealing anchors `A = I - (N ∪ D)`, including system notices. */
    OuterAnchors,

    /** User progress notes `N` ([IndexEvent.NoSteer.ProgressNote] with `systemNotice == false` only). */
    ProgressNotes,

    /** Work-group contents `G = W ∪ N`. */
    WorkSpan,

    /** Work items `W`: [CommitType.WorkCommitTypes] and [SubagentHistoryCommit] events `D`. */
    WorkItems,

    /** Work timing and containment boundaries `B = A ∪ N = I - D`. */
    HistoryBoundaries;

    public val coarseCommitTypes: Set<CommitType>
        get() = when (this) {
            OuterAnchors, HistoryBoundaries -> CommitType.IndexCommitTypes
            ProgressNotes -> setOf(CommitType.IndexEventNoSteer)
            WorkSpan, WorkItems -> WorkSpanCoarseCommitTypes
        }

    public fun matches(commit: AgentCommit): Boolean = when (this) {
        OuterAnchors -> HistoryBoundaries.matches(commit) && !ProgressNotes.matches(commit)
        ProgressNotes -> commit is IndexEvent.NoSteer.ProgressNote && !commit.systemNotice
        WorkSpan -> WorkItems.matches(commit) || ProgressNotes.matches(commit)
        WorkItems -> commit.commitType in CommitType.WorkCommitTypes || commit is SubagentHistoryCommit
        HistoryBoundaries -> commit.commitType in CommitType.IndexCommitTypes && commit !is SubagentHistoryCommit
    }
}

private val WorkSpanCoarseCommitTypes: Set<CommitType> =
    CommitType.WorkCommitTypes + CommitType.IndexEventNoSteer + CommitType.IndexEventSteer

public enum class CommitGroupPageDirection {
    First,
    Last,
}

public data class CommitGroupPage(
    public val groups: List<List<IndexedAgentCommit>>,
    public val hasMore: Boolean,
)

/**
 * Result of scanning one bounded commit-group page for a child event.
 * [row] is the newest matching commit inside the requested span, if any;
 * [resume] is the oldest visible commit group index when another matching coarse group
 * exists beyond the page budget, independent of whether [row] is non-null.
 */
public data class ChildEventPage(
    public val row: IndexedAgentCommit?,
    public val resume: Long?,
)

/**
 * Result of reading one bounded history-index display page over a closed commit interval.
 * [commits] contains every matching part of the selected groups in ascending position order;
 * [hasMore] is true only when another matching group exists in the requested interval beyond
 * the selected limit ([CommitGroupPageDirection.First] probes the newer side;
 * [CommitGroupPageDirection.Last] probes the older side).
 */
public data class HistoryIndexDisplayPage(
    public val commits: List<HistoryDisplayRow>,
    public val hasMore: Boolean,
)

/** Key and classification of one History Index part without loading its body. */
public data class HistoryIndexLocation(
    public val row: Row,
    public val level: Level,
) {
    public enum class Level {
        Anchor,
        ProgressNote,
        Subagent,
    }
}

/** Reads completed tools within a single stable history snapshot. */
public interface CompletedToolSnapshot : KodexAgentStorage {
    /**
     * Returns all [CommitType.WorkCompletedTool] parts in the closed [range] through the snapshot
     * head, excluding every part at [excludedIndex], in ascending commit and part index order.
     * Checks [expectedRevertClock] even for empty reads. An empty range returns an empty list
     * after that check. Read and decoding failures and cancellation propagate unchanged.
     *
     * @throws RevertClockMismatchException if [expectedRevertClock] differs from the snapshot clock.
     * @throws IllegalArgumentException after the clock check if [range] is nonempty with a negative lower bound.
     */
    public suspend fun readOtherCompletedTools(
        range: LongRange,
        excludedIndex: Long,
        expectedRevertClock: RevertClock,
    ): List<IndexedAgentCommit>
}

public interface KodexAgentStorage {
    public val agentId: AgentId?
        get() = null

    public suspend fun currentHead(): TimelineHead

    public suspend fun currentMainTrackFrontier(): MainTrackFrontier

    /** The exact source-bearing part, not another part in the same commit group. */
    public suspend fun findSourceRow(sourceEventId: String, through: TimelineHead): IndexedAgentCommit? =
        error("Source receipts are unavailable on this storage.")

    public suspend fun currentTurnStop(): TurnStopSnapshot {
        val turn = currentMainTrackFrontier().turnClock
        return TurnStopSnapshot(turn, turn)
    }

    public suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock? = null,
    ): Set<String> = emptySet()

    /**
     * Reads the narrow manual-compaction receipt for `(agentId, commandId)`. Receipts are not
     * truncated by `revertTo`, are not inherited by fork, and cascade-delete with the agent.
     */
    public suspend fun getManualCompactionReceipt(
        agentId: AgentId,
        commandId: String,
    ): ManualCompactionReceipt? = error("Manual compaction receipts are unavailable on this storage.")

    public suspend fun latestIndex(): Long = currentHead().headIndex

    public suspend fun revertClock(): Long = currentHead().revertClock.value

    public suspend fun countCommitsIn(
        range: LongRange,
        types: Set<CommitType> = CommitType.entries.toSet(),
        expectedRevertClock: RevertClock? = null,
    ): Int

    public suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType> = CommitType.entries.toSet(),
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit>

    public suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType> = CommitType.entries.toSet(),
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit>

    /**
     * Returns the greatest commit index in `1..head.headIndex` matching any type in [types] on
     * the current timeline. Implementations may satisfy this from commit keys and types without
     * validating commit payloads.
     *
     * The default implementation reuses [getLastCommitsIn] and may still fail while decoding a
     * matching payload.
     *
     * @return The greatest matching commit index, or `null` only when no commit matches.
     * @throws RevertClockMismatchException When [head.revertClock] does not match the current
     *   timeline, even for an empty read.
     */
    public suspend fun readLastCommitIndexAt(
        head: TimelineHead,
        types: Set<CommitType>,
    ): Long? = getLastCommitsIn(1L..head.headIndex, types, 1, head.revertClock).lastOrNull()?.commitIndex

    /**
     * Matching parts in (afterExclusive, (through.headIndex, throughPartIndex)], in timeline order.
     * [limit] counts parts from the requested end, not whole groups. Check [TimelineHead.revertClock]
     * even for empty reads. Apply both bounds and types before fetching payloads; a group read
     * followed by filtering is not a valid fallback.
     */
    public suspend fun readCommitParts(
        through: TimelineHead,
        types: Set<CommitType>,
        afterExclusive: HistoryPosition? = null,
        throughPartIndex: Int = Int.MAX_VALUE,
        limit: Int = Int.MAX_VALUE,
        direction: CommitGroupPageDirection = CommitGroupPageDirection.First,
    ): List<IndexedAgentCommit> = error("Part-bounded reads are unavailable on this storage.")

    public suspend fun readCommitGroupPage(
        range: LongRange,
        types: Set<CommitType> = CommitType.entries.toSet(),
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock? = null,
    ): CommitGroupPage {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (range.isEmpty() || types.isEmpty()) {
            if (expectedRevertClock != null) {
                getFirstCommitsIn(LongRange.EMPTY, emptySet(), 0, expectedRevertClock)
            }
            return CommitGroupPage(emptyList(), hasMore = false)
        }
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val probeLimit = if (limit == Int.MAX_VALUE) Int.MAX_VALUE else limit + 1
        val commits = when (direction) {
            CommitGroupPageDirection.First -> getFirstCommitsIn(range, types, probeLimit, expectedRevertClock)
            CommitGroupPageDirection.Last -> getLastCommitsIn(range, types, probeLimit, expectedRevertClock)
        }
        val groups = commits.groupBy { it.commitIndex }.values.toList()
        val hasMore = groups.size > limit
        val visible = when {
            limit == 0 -> emptyList()
            direction == CommitGroupPageDirection.First -> groups.take(limit)
            else -> groups.takeLast(limit)
        }
        return CommitGroupPage(visible, hasMore)
    }

    /**
     * Scans the newest coarse commit groups for [event] within [span.commitSpan] (at most
     * [HistoryPaging.MaxSize] distinct commit indices) and returns the newest commit inside the
     * closed interval [span] matching [childId] and [event], plus the oldest visible commit index
     * when another coarse group exists beyond the budget.
     *
     * Group budgeting counts distinct commit indices matching the coarse type in [span.commitSpan]
     * even when parts in those groups lie outside [span]; [ChildEventPage.resume] is independent
     * of [ChildEventPage.row].
     *
     * The default implementation delegates to this module's [readCommitGroupPage] fallback.
     * Read failures, scalar/payload decode failures, and coroutine cancellations propagate without
     * turning into an empty page or continuation watermark.
     *
     * @throws RevertClockMismatchException if the storage's current revert clock differs from [expectedRevertClock].
     */
    public suspend fun readChildEventPage(
        span: PositionSpan,
        childId: AgentId,
        event: ChildKind,
        expectedRevertClock: RevertClock,
    ): ChildEventPage = readChildEventPageDefault(span, childId, event, expectedRevertClock)

    /**
     * Filters the closed position interval [span] by [scope] before selecting the first (oldest)
     * or last (newest) [limit] distinct commit indices according to [direction]. Returns all
     * matching parts of those groups in ascending position order. [limit] must be non-negative;
     * zero still checks [expectedRevertClock] and [Int.MAX_VALUE] means unlimited.
     *
     * [HistoryDisplayRow] keeps only the kind for Native, Pruned and Repaired, the exact Summary
     * text or both Handoff coordinates. Cuts cannot serve replay, recomputation, writes or receipts.
     * PostgreSQL checks only display facts for checkpoints; the fallback may decode full records.
     *
     * @throws IllegalArgumentException if [limit] is negative.
     * @throws RevertClockMismatchException if the generation differs from [expectedRevertClock].
     * @throws Exception propagates the original read or decode failure, or cancellation when cancelled.
     */
    public suspend fun readHistoryDisplay(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock,
    ): List<HistoryDisplayRow> = readHistoryDisplayDefault(span, scope, limit, direction, expectedRevertClock)

    /**
     * Filters the closed commit interval [range] by all [CommitType.IndexCommitTypes], including
     * progress notes and child events, before selecting the first (oldest) or last (newest)
     * [limit] distinct commit indices according to [direction]. Returns every matching part of
     * those groups in ascending position order together with [HistoryIndexDisplayPage.hasMore],
     * which is true only when another matching group exists in [range] beyond [limit]
     * ([CommitGroupPageDirection.First] checks the newer side; [CommitGroupPageDirection.Last]
     * checks the older side). [limit] must be non-negative; zero still checks
     * [expectedRevertClock], returns empty commits, and reports whether a matching group exists.
     * [Int.MAX_VALUE] means unlimited and always returns `hasMore = false`.
     *
     * As in [readHistoryDisplay], only kind, exact Summary text or both Handoff coordinates
     * survive for checkpoints, never for replay, recomputation, writes or receipts. PostgreSQL
     * fetches and validates display facts only for visible rows; the default fallback delegates
     * to [readCommitGroupPage] and may decode an extra raw probe group.
     *
     * @throws IllegalArgumentException if [limit] is negative.
     * @throws RevertClockMismatchException if the generation differs from [expectedRevertClock].
     * @throws Exception propagates the original read or decode failure, or cancellation when cancelled.
     */
    public suspend fun readHistoryIndexDisplay(
        range: Span,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock,
    ): HistoryIndexDisplayPage = readHistoryIndexDisplayDefault(range, limit, direction, expectedRevertClock)

    /**
     * Returns the first part in ascending `(commitIndex, partIndex)` order within the closed
     * position interval [span] whose classification is allowed by [deepest] (not the first
     * commit group):
     * - [HistoryIndexLocation.Level.Subagent] searches all [CommitType.IndexCommitTypes];
     * - [HistoryIndexLocation.Level.ProgressNote] searches [HistoryProjectionScope.HistoryBoundaries];
     * - [HistoryIndexLocation.Level.Anchor] searches [HistoryProjectionScope.OuterAnchors].
     *
     * Within [CommitType.IndexCommitTypes], parts outside [HistoryProjectionScope.HistoryBoundaries]
     * are classified as [HistoryIndexLocation.Level.Subagent] (subagent creation, completion, or ask),
     * parts matching [HistoryProjectionScope.ProgressNotes] (non-system progress notes) as
     * [HistoryIndexLocation.Level.ProgressNote], and the rest (including system notices and
     * compaction cuts) as [HistoryIndexLocation.Level.Anchor].
     *
     * Checks [expectedRevertClock] even when the read produces no match (empty read).
     *
     * PostgreSQL filters and classifies inside the read transaction without fetching or validating
     * unselected part payloads; malformed bodies in skipped parts (such as a folded progress note
     * missing required fields when locating a valid outer anchor) no longer fail the probe. The
     * default fallback delegates to [firstIndexLocationDefault] and may decode full commit groups,
     * so skipped malformed payloads may still fail there.
     *
     * @return The first matching [HistoryIndexLocation], or `null` only when no part matches.
     * @throws RevertClockMismatchException if the storage's current revert clock differs from
     *   [expectedRevertClock], including for empty reads.
     * @throws Exception propagates read failures, classification-result parse failures, decode
     *   failures, and coroutine cancellations without turning them into `null`.
     */
    public suspend fun firstIndexLocation(
        span: PositionSpan,
        deepest: HistoryIndexLocation.Level,
        expectedRevertClock: RevertClock,
    ): HistoryIndexLocation? = firstIndexLocationDefault(span, deepest, expectedRevertClock)

    public suspend fun getFirstHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit> =
        readHistoryCommitsByRange(range, scope, limit, expectedRevertClock, newest = false)

    public suspend fun getLastHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit> =
        readHistoryCommitsByRange(range, scope, limit, expectedRevertClock, newest = true)

    public suspend fun getFirstHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit> =
        readHistoryCommitsByScope(span, scope, limit, expectedRevertClock, newest = false)

    public suspend fun getLastHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int = Int.MAX_VALUE,
        expectedRevertClock: RevertClock? = null,
    ): List<IndexedAgentCommit> =
        readHistoryCommitsByScope(span, scope, limit, expectedRevertClock, newest = true)

    public suspend fun summarizeWorkIntervals(
        ranges: List<PositionSpan>,
        expectedRevertClock: RevertClock? = null,
    ): List<WorkIntervalSummary> {
        if (ranges.isEmpty()) {
            if (expectedRevertClock != null) {
                getFirstCommitsIn(LongRange.EMPTY, emptySet(), 0, expectedRevertClock)
            }
            return emptyList()
        }
        return ranges.map { range ->
            val span = getFirstHistoryCommitsIn(
                range,
                HistoryProjectionScope.WorkSpan,
                expectedRevertClock = expectedRevertClock,
            )
            val progressNoteCount = span.count { HistoryProjectionScope.ProgressNotes.matches(it.commit) }
            val itemCount = span.size - progressNoteCount
            if (itemCount == 0 && progressNoteCount == 0) {
                WorkIntervalSummary()
            } else {
                WorkIntervalSummary(
                    firstPosition = span.first().position,
                    lastPosition = span.last().position,
                    itemCount = itemCount,
                    lastCreatedAt = span.maxOfOrNull { it.createdAt },
                    progressNoteCount = progressNoteCount,
                )
            }
        }
    }

    /**
     * Evaluates [requests] in a single stable view at [expectedRevertClock].
     *
     * PostgreSQL retains both `WorkSpan` endpoint probes per interval and skips `COUNT`/`MAX`
     * aggregation only when [ConditionalWorkIntervalRequest.expectedBounds] is non-null and
     * matches both probed endpoints exactly. Non-PostgreSQL implementations fall back to
     * [summarizeWorkIntervals] and return [ConditionalWorkIntervalResult.Computed] for every entry.
     */
    public suspend fun summarizeWorkIntervalsConditional(
        requests: List<ConditionalWorkIntervalRequest>,
        expectedRevertClock: RevertClock? = null,
    ): List<ConditionalWorkIntervalResult> =
        summarizeWorkIntervals(requests.map(ConditionalWorkIntervalRequest::range), expectedRevertClock)
            .map(ConditionalWorkIntervalResult::Computed)

    /**
     * Reads the first [AskUserEntry] matching [askId] from the latest `Snapshot.AskUser`
     * visible at or before [head], fenced to [head.revertClock].
     *
     * Returns `null` when no `Snapshot.AskUser` exists within `1..head.headIndex` or when
     * [askId] is absent from that latest snapshot (including withdrawn entries).
     *
     * @throws RevertClockMismatchException if the storage's current revert clock differs from [head.revertClock].
     */
    public suspend fun readAskUserAt(
        askId: AskId,
        head: TimelineHead,
    ): AskUserEntry? {
        val snapshot = getLastCommitsIn(
            1L..head.headIndex,
            setOf(CommitType.SnapshotAskUser),
            limit = 1,
            expectedRevertClock = head.revertClock,
        ).lastOrNull()?.commit as? AskUserSnapshot
        return snapshot?.entries?.firstOrNull { it.askId == askId }
    }

    /**
     * Reads the pending [AskUserEntry] with the smallest [AskUserEntry.askId] (preserving snapshot
     * order on ties) from the latest `Snapshot.AskUser` visible at or before [head], fenced to
     * [head.revertClock].
     *
     * Returns `null` when no `Snapshot.AskUser` exists within `1..head.headIndex` or when that
     * latest snapshot contains no pending entry.
     *
     * @throws RevertClockMismatchException if the storage's current revert clock differs from [head.revertClock].
     */
    public suspend fun readEarliestPendingAskUserAt(
        head: TimelineHead,
    ): AskUserEntry? {
        val snapshot = getLastCommitsIn(
            1L..head.headIndex,
            setOf(CommitType.SnapshotAskUser),
            limit = 1,
            expectedRevertClock = head.revertClock,
        ).lastOrNull()?.commit as? AskUserSnapshot
        return snapshot?.entries?.asSequence()?.filter(AskUserEntry::isPending)?.minByOrNull(AskUserEntry::askId)
    }

    /**
     * Returns whether the latest `Snapshot.AskUser` visible at or before [head] contains any
     * pending [AskUserEntry], fenced to [head.revertClock].
     *
     * @throws RevertClockMismatchException if the storage's current revert clock differs from [head.revertClock].
     */
    public suspend fun hasPendingAskUserAt(
        head: TimelineHead,
    ): Boolean = readEarliestPendingAskUserAt(head) != null

    /**
     * Reads the timestamp of the latest commit visible at or before [head], fenced to
     * [head.revertClock].
     *
     * Returns `null` when no commit exists within `1..head.headIndex`.
     *
     * @throws RevertClockMismatchException if the storage's current revert clock differs from [head.revertClock].
     */
    public suspend fun readLatestCommitTimestampAt(
        head: TimelineHead,
    ): Instant? = getLastCommitsIn(
        1L..head.headIndex,
        CommitType.entries.toSet(),
        limit = 1,
        expectedRevertClock = head.revertClock,
    ).lastOrNull()?.createdAt

    /**
     * Resolves which terminal references in [candidateRefs] are already durably absorbed in
     * retained history `1L..upperBound` of [revertClock].
     *
     * A `TerminalExited(ref)` notice is absorbed iff retained history proves either:
     * 1. A real terminal exit/kill/disconnect for `ref` was already recorded (via a typed
     *    [StableSpawnTerminalResult.Output] with non-Running status or a prior
     *    [StableScriptRunExitedEvent]), OR
     * 2. The `spawn_terminal` call for `ref` is already durably closed with `notify_on_exit = false`
     *    (matched via typed [StableSpawnTerminalResult.Output.value.terminalId], or for
     *    [StableSpawnTerminalResult.Failure] matched by exact `(callId, itemId)` identity to an
     *    earlier [PendingSpawnTerminalAwait] in `(index, partIndex)` order).
     *
     * @throws RevertClockMismatchException if the storage's current revert clock differs from [revertClock].
     */
    public suspend fun findAbsorbedTerminalRefs(
        revertClock: RevertClock,
        upperBound: Long,
        candidateRefs: Set<ScriptRunRef>,
    ): Set<ScriptRunRef> = findAbsorbedTerminalRefsDefault(revertClock, upperBound, candidateRefs)
}

private suspend fun KodexAgentStorage.readHistoryCommitsByRange(
    range: LongRange,
    scope: HistoryProjectionScope,
    limit: Int,
    expectedRevertClock: RevertClock?,
    newest: Boolean,
): List<IndexedAgentCommit> {
    require(limit >= 0) { "Limit $limit must be non-negative." }
    if (limit == 0 || range.isEmpty()) {
        return getFirstCommitsIn(range, emptySet(), 0, expectedRevertClock)
    }
    require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
    if (range.last == 0L) {
        return getFirstCommitsIn(LongRange.EMPTY, emptySet(), 0, expectedRevertClock)
    }
    val span = PositionSpan.ofCommits(range.first.coerceAtLeast(1L), range.last)
    return if (newest) {
        getLastHistoryCommitsIn(span, scope, limit, expectedRevertClock)
    } else {
        getFirstHistoryCommitsIn(span, scope, limit, expectedRevertClock)
    }
}

private suspend fun KodexAgentStorage.readHistoryCommitsByScope(
    span: PositionSpan,
    scope: HistoryProjectionScope,
    limit: Int,
    expectedRevertClock: RevertClock?,
    newest: Boolean,
): List<IndexedAgentCommit> {
    require(limit >= 0) { "Limit $limit must be non-negative." }
    if (limit == 0) {
        return getFirstCommitsIn(LongRange.EMPTY, emptySet(), 0, expectedRevertClock)
    }
    val coarse = scope.coarseCommitTypes
    val commitRange = span.firstInclusive.commitIndex..span.lastInclusive.commitIndex
    if (limit == Int.MAX_VALUE) {
        return getFirstCommitsIn(commitRange, coarse, Int.MAX_VALUE, expectedRevertClock)
            .filter { it.position in span && scope.matches(it.commit) }
    }
    val batchSize = limit.coerceAtLeast(HistoryPaging.PageSize)
    val collected = mutableListOf<List<IndexedAgentCommit>>()
    var remaining = commitRange
    while (!remaining.isEmpty() && collected.size < limit) {
        val page = if (newest) {
            getLastCommitsIn(remaining, coarse, batchSize, expectedRevertClock)
        } else {
            getFirstCommitsIn(remaining, coarse, batchSize, expectedRevertClock)
        }
        if (page.isEmpty()) break
        val groupsByIndex = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
        for (row in page) {
            groupsByIndex.getOrPut(row.commitIndex) { mutableListOf() }.add(row)
        }
        val groupList = groupsByIndex.values.toList()
        val orderedGroups = if (newest) groupList.asReversed() else groupList
        for (group in orderedGroups) {
            val matching = group.filter { it.position in span && scope.matches(it.commit) }
            if (matching.isNotEmpty()) {
                collected += matching
                if (collected.size == limit) break
            }
        }
        if (collected.size == limit || groupList.size < batchSize) break
        if (newest) {
            val oldestIndex = groupList.first().first().commitIndex
            if (oldestIndex <= remaining.first) break
            remaining = remaining.first..(oldestIndex - 1)
        } else {
            val newestIndex = groupList.last().first().commitIndex
            if (newestIndex >= remaining.last) break
            remaining = (newestIndex + 1)..remaining.last
        }
    }
    return (if (newest) collected.asReversed() else collected).flatten()
}

public data class DeferredProgressNote(
    public val message: String,
    public val sourceEventId: String,
) {
    init {
        require(sourceEventId.isNotBlank()) { "DeferredProgressNote.sourceEventId must not be blank." }
    }
}

/** Private current-session lookup for an authorized observer. No write or dispatch capability. */
public interface AcpSessionReader : KodexAgentStorage {
    /** Obtain the exact clocks, status, physical head part and pending snapshot in one store read. */
    public suspend fun executionBoundary(): ExecutionBoundary

    /** Read only the current agent's private cursor, conditional on the same durable cut. */
    public suspend fun readAcpCursor(expected: ExecutionBoundary): AcpSessionCursor?
}

public interface MutableKodexAgentStorage : AcpSessionReader {
    /** Lock, check the exact cut and holder, then write the group and its associated effects once. */
    public suspend fun commitExecutionIfAt(write: ExecutionWrite): Long

    /** Wait for the writer under the same lock order and prove the exact result, never re-dispatch. */
    public suspend fun reconcileExecution(write: ExecutionWrite): ExecutionWriteResult

    /** Resolve the answer delivery sources for this exact external session through the physical head. */
    public suspend fun readAcpQuestions(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
    ): AcpQuestionObligations

    /**
     * Under the agent lock, compare the entire K, e/k, open turn and question obligations.
     * For native compaction, persist only the corresponding pre-reclaim source in this transaction.
     * A lost response is reconciled before granting permission to touch the remote session.
     */
    public suspend fun takeAcpCursorIfAt(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
        expectedLeaseId: String,
        preReclaim: ManualCompactionPreReclaimSource?,
    ): Unit

    /** Compare the exact old clock and state under lock. A stale close cannot seal a successor. */
    public suspend fun sealTurnIfAt(
        expected: ExecutionBoundary,
        target: TurnStatus,
    ): Boolean

    public suspend fun beginTurn(
        expectedTurnClock: TurnClock? = null,
        verifyLease: (() -> Unit)? = null,
    ): Pair<TimelineHead, MainTrackFrontier>

    public suspend fun stopTurn(turnClock: TurnClock): Boolean = false

    public suspend fun commitInitial(
        expectedRevertClock: RevertClock,
        commits: List<AgentCommit>,
        timestamp: Instant,
    )

    /** Store validateCommitBatch's returned group atomically. Source IDs are keyed by part index. */
    public suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant = Clock.System.now(),
        replayThrough: Long? = null,
        expectedLeaseId: String? = null,
        pendingDrafts: List<PendingToolDraft>? = null,
        sourceEventIds: Map<Int, String> = emptyMap(),
        expectedPending: List<PendingRecord>? = null,
    ): Long

    /**
     * Atomically commits an optional history batch (settlement Δ + settings/`pausedThrough` +
     * transparent checkpoint + continuation invalidation + actual `Resume`) together with the
     * narrow `agent_compact_receipts` row in the same write transaction.
     *
     * Idempotency runs first under the write lock: an existing receipt for `(agentId, commandId)`
     * with the same [resumeIntent] returns `replayed = true, commitIndex = null`; a different
     * [resumeIntent] throws [ManualCompactionReceiptConflictException].
     *
     * For a receipt-only `Unchanged` write, pass an empty [commits] list. When [outcome] is
     * [ManualCompactionWriteOutcome.Compacted], [commits] must contain a [CompactionPoint], and
     * storage records the allocated commit group index as `checkpointIndex`.
     */
    public suspend fun commitManualCompactionIfAt(
        commandId: String,
        targetRevertClock: Long?,
        resumeIntent: ResumeIntent,
        outcome: ManualCompactionWriteOutcome,
        executionFollowup: ManualCompactionFollowup,
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit> = emptyList(),
        timestamp: Instant = Clock.System.now(),
        replayThrough: Long? = null,
        expectedLeaseId: String? = null,
        sourceEventIds: Map<Int, String> = emptyMap(),
        pendingFence: ManualCompactionPendingFence? = null,
        acp: AcpCursorChange? = null,
    ): ManualCompactionCommitResult = error("Manual compaction receipts are unavailable on this storage.")

    /**
     * Atomically commits a failure batch anchored by [FailureBatchInput.primarySourceEventId], or
     * recognizes the already-committed `Completed.Failure` row carrying that primary source.
     *
     * Validation order under the storage write lock:
     * 1. Check [revertClock] (else [RevertClockMismatchException]).
     * 2. Check [turnClock], and if [expectedLeaseId] is non-null require the turn to still be open
     *    (else [MainTrackFrontierMismatchException]). When [expectedLeaseId] is `null` (inherited
     *    cancelling settlement after PG pre-seal set `turn_status = 'parked'`), [verifyLease] re-checks
     *    the inheritor's active lease under the same write lock before any write or flag clearance.
     * 3. If [verifyLease] is non-null, invoke it under the write lock before mutating history or
     *    clearing `cancelling_handoff_pending`; any thrown failure aborts the transaction.
     * 4. Look up committed source IDs for [batch.sourceEventIds] values and run [prepareFailureBatch]:
     *    - On [FailureBatchPlan.AlreadyCommitted]: require `mainTrackIndex <= actualMainTrackIndex`
     *      (else [MainTrackFrontierMismatchException]), locate the exact row carrying
     *      [FailureBatchInput.primarySourceEventId], require it to be `Completed.Failure`
     *      (else [DuplicateSourceEventException]), and when `turnClock.value > 0L` and
     *      `batch.primarySourceEventId == turnFailureReceiptSourceEventId(revertClock, turnClock)`
     *      conditionally clear `cancelling_handoff_pending = false` for the locked [turnClock] in
     *      the same transaction without appending history, advancing `durableVersion`, or emitting
     *      duplicate completion events; return [FailureBatchReceipt.AlreadyCommitted] with that
     *      row's `commit_index`, [FailureBatchPlan.ackableSourceEventIds], and the exact
     *      [FailureBatchReceipt.cancellingHandoffCleared] proof (never inferred from `turn_status`).
     *    - On [FailureBatchPlan.Write]: require `mainTrackIndex == actualMainTrackIndex`
     *      (else [MainTrackFrontierMismatchException]), validate and transform the batch
     *      ([validateCommitBatch], ACP native ask effects), resolve sources with
     *      [resolveBatchSourceEventIds] (`RejectBatch` for explicit sources, `AbsorbInferredEvent`
     *      for derived dynamic events), persist atomically (publishing completion where supported),
     *      and when `turnClock.value > 0L` and
     *      `batch.primarySourceEventId == turnFailureReceiptSourceEventId(revertClock, turnClock)`
     *      clear `cancelling_handoff_pending = false` for the locked [turnClock] in the same
     *      transaction; return [FailureBatchReceipt.Written] with the allocated `commit_index`,
     *      actual stored commits, [FailureBatchPlan.ackableSourceEventIds], and
     *      [FailureBatchReceipt.cancellingHandoffCleared].
     *
     * Unknown write outcomes must propagate as exceptions without fabricating a receipt or
     * asserting `cancelling_handoff_pending = false`.
     */
    public suspend fun commitFailureBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex,
        batch: FailureBatchInput,
        timestamp: Instant = Clock.System.now(),
        expectedLeaseId: String? = null,
        verifyLease: (() -> Unit)? = null,
    ): FailureBatchReceipt

    /**
     * Dedicated conditional non-write settlement transaction for all `failActiveTurn` early-return
     * paths under an inherited cancelling handoff (`handoff == true`, §3.4).
     *
     * Validation and classification under the storage write lock (`FOR NO KEY UPDATE` on PG):
     * 1. Require `turnClock.value > 0L`.
     * 2. Lock the agent record and sample the authoritative same-lock `(lockedRevertClock,
     *    lockedTurnClock, lockedTurnOpen, lockedCancellingHandoffPending)`. If
     *    `lockedTurnClock != turnClock`, do not mutate and return
     *    [CancellingHandoffSettlementReceipt.Unconfirmed].
     * 3. Invoke [verifyLease] under the write lock to re-verify the inheritor's active lease on
     *    [turnClock]; any thrown failure aborts the transaction without clearing the flag.
     * 4. Inspect the current valid history of `lockedRevertClock`:
     *    - If a `Completed.Failure` row carries
     *      `source_event_id == turnFailureReceiptSourceEventId(lockedRevertClock, turnClock)`,
     *      conditionally set `cancelling_handoff_pending = false` for the locked [turnClock] in
     *      the same transaction and return [CancellingHandoffSettlementReceipt.AlreadySettled].
     *    - Otherwise evaluate `val lowerBound = successLowerBoundFor(lockedRevertClock)`. Only when
     *      `lowerBound != null` (requiring `lowerBound >= 0L`) and the latest effective main-track
     *      execution position in `lockedRevertClock` is `Completed.Success` at
     *      `commitIndex > lowerBound`, conditionally set `cancelling_handoff_pending = false` for
     *      the locked [turnClock] in the same transaction and return
     *      [CancellingHandoffSettlementReceipt.SuccessWon]. Missing `lowerBound` must never claim
     *      `SuccessWon` from an arbitrary historical `Completed.Success`.
     *    - Otherwise leave `cancelling_handoff_pending` untouched and return
     *      [CancellingHandoffSettlementReceipt.Unconfirmed].
     *
     * Pure clearance never appends history, never advances `durableVersion`, never emits business
     * completion events, and never treats `turn_status == 'parked'` as clearing the handoff flag.
     * Implementations must execute real locked persistence (no no-op defaults).
     */
    public suspend fun settleCancellingHandoffByEvidence(
        turnClock: TurnClock,
        verifyLease: () -> Unit,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): CancellingHandoffSettlementReceipt.NonWrite

    /**
     * Reads the authoritative durable `(revertClock, turnClock, turnOpen, cancellingHandoffPending)`
     * state of the agent record (§3.4), used to re-verify whether `cancelling_handoff_pending` for
     * turn `k` is durably `false` (for example after an unknown commit outcome) before authorizing
     * Redis `releaseAndWake(..., stopSettled = true)`.
     *
     * Implementations must read the real persistent `cancelling_handoff_pending` flag and must
     * never infer clearance from `turnOpen == false` or supply a default `false`.
     */
    public suspend fun currentTurnHandoffStatus(): TurnHandoffStatus

    public suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String? = null,
    ): Long

    public suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant = Clock.System.now(),
        trailingCommits: List<AgentCommit> = emptyList(),
        expectedLeaseId: String? = null,
        sourceEventIds: Map<Int, String> = emptyMap(),
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
    ): Long

    public suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String? = null,
    ): Long

    /**
     * Atomically settles a parked `AwaitPending` Stop at the exact `(expectedRevertClock, pendingSnapshotIndex, expectedTurnClock)`
     * without advancing `turnClock`, excluding open turns, pending `AskUser` entries and completed positions.
     * On a match, [verifyLease] runs under the write lock immediately before appending; failure aborts the write.
     * Any non-duplicate [deferredProgressNotes] are persisted in the same transaction between
     * `Snapshot.PendingTools(emptyList())` and `TurnAborted` + `Completed.Failure`.
     * Returns the newly appended commit group index on match, or `null` if the target no longer matches.
     */
    public suspend fun settleParkedAwaitStopIfAt(
        expectedRevertClock: RevertClock,
        pendingSnapshotIndex: Long,
        expectedTurnClock: TurnClock,
        deferredProgressNotes: List<DeferredProgressNote> = emptyList(),
        verifyLease: (() -> Unit)? = null,
    ): Long?

    public suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        trailingCommits: List<AgentCommit> = emptyList(),
        timestamp: Instant,
        expectedLeaseId: String? = null,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Long?

    /**
     * Reverts history to retain commit groups at or before [commitIndex], which must lie in
     * `1L..headIndex` and preserve initialization `Snapshot.LlmSettings` at `commitIndex = 1L`
     * (empty-history watermark `0L` and read-only boundary semantics remain unchanged).
     * When supplied, [verifyLease] runs under the write lock before the destructive update and
     * receives the actual retained tail index at or below [commitIndex].
     */
    public suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Long,
        expectedLeaseId: String? = null,
        resume: Boolean,
        commandId: String? = null,
        verifyLease: ((Long) -> Unit)? = null,
    ): TimelineHead

    /**
     * Atomically appends one user [IndexEvent.NoSteer.ProgressNote] fenced to
     * `(expectedRevertClock, expectedTurnClock)` (without checking `stopped`, so both idle and
     * active states share the same fence), deduplicated transactionally by [sourceEventId] without
     * advancing [MainTrackCommitIndex]. Returns the existing `commit_index` on replay or the new
     * `commit_index` on insert.
     */
    public suspend fun appendProgressNoteIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        message: String,
        sourceEventId: String,
        timestamp: Instant = Clock.System.now(),
        verifyLease: (() -> Unit)? = null,
    ): Long

    /**
     * @throws InvalidAskUserException if the new form is invalid, after checking [expectedRevertClock]
     * and before allocating an ID or writing a snapshot.
     */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant = Clock.System.now(),
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry = createAskUser(questions, timestamp, deliveryMode, expectedRevertClock, source = null).entry

    /**
     * Checks [expectedRevertClock] first, rejects [AskUserSource.AcpNative] (which requires the
     * fenced overload below), then returns the existing entry for a matching non-null [source]
     * without validating the replayed form.
     *
     * @throws InvalidAskUserException if a new form is invalid. No ID or snapshot is allocated.
     */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation

    /**
     * Creates an [AskUserSource.AcpNative] entry fenced to [acpDispatchFence]. Requires
     * `source.externalSessionId == acpDispatchFence.externalSessionId`, an open turn with matching
     * clocks, the authorized call/attachment, empty K and a current NoQuestion decision.
     * Recheck before source deduplication, form validation or ID allocation.
     */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource.AcpNative,
        acpDispatchFence: AcpNativeAskDispatchFence,
    ): AskUserCreation

    /** Close the current call's unanswered native questions only while it still owns the open turn and K is absent. */
    public suspend fun withdrawPendingAcpNativeAsksIfOwned(
        fence: AcpNativeAskDispatchFence,
        timestamp: Instant = Clock.System.now(),
    ): Boolean

    /**
     * Checks [expectedRevertClock], existence and pending status in that order under the write lock.
     *
     * @throws InvalidAskUserException if [response] is invalid for the locked entry. The question
     * remains pending and no answer, unarchive or notification is committed.
     */
    public suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant = Clock.System.now(),
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry

    /** Remove a still-pending synchronous ask when its caller disconnects. */
    public suspend fun removePendingAskUser(
        askId: AskId,
        expectedRevertClock: RevertClock,
        timestamp: Instant = Clock.System.now(),
    ): Boolean

}

/**
 * Result of `createAskUser`: [revertClock] is the authoritative revert clock held under the write lock
 * when this creation or idempotent source lookup executed (not necessarily the original creation
 * revert clock if an existing entry survived a revert and was matched by [AskUserSource]).
 */
public data class AskUserCreation(
    public val entry: AskUserEntry,
    public val created: Boolean,
    public val revertClock: RevertClock,
    /** Local cleanup capability bound to this newly created synchronous ask and revert clock, never a wire field. */
    public val withdrawPending: (suspend (Instant) -> Boolean)? = null,
)

public class AskUserUnavailable(askId: AskId) : IllegalArgumentException("ASK_UNAVAILABLE: $askId")

public class AskUserAlreadyAnswered(askId: AskId) : IllegalStateException("ask_user #$askId has already been answered.")

public class PendingRecordMismatchException : IllegalStateException("The pending record is no longer current.")

public fun validateStoredCommitBatch(commits: List<AgentCommit>) {
    require(commits.isNotEmpty()) { "Commit batch must not be empty." }
    var decision = false
    val singletons = HashSet<CommitType>()
    for (commit in commits) {
        val type = commit.commitType
        if (type.isLifecycleDecision) {
            require(!decision) { "Only one lifecycle decision per commit group." }
            decision = true
        }
        if (commit is Snapshot || type == CommitType.CompactionPoint || type == CommitType.Continuation) {
            require(singletons.add(type)) { "Duplicate ${type.wireName} in the same group." }
        }
    }
}

public fun <T> List<T>.executionPositionInGroup(typeOf: (T) -> CommitType): T? =
    lastOrNull { typeOf(it).isLifecycleDecision }
        ?: lastOrNull { typeOf(it) in CommitType.StateHistoryCommitTypes }

/**
 * Evaluates the final-answer boundary within a single commit group and returns the actual boundary
 * record (`null` = no boundary, keep the previous candidate; [AssistantMessage.Final] = replace
 * with that record; any other non-null record = clear the previous candidate).
 *
 * This return value is not nullable message text, an execution position, a completion source, or
 * an authorization token. A non-empty [Snapshot.PendingTools] snapshot wins and is returned as-is.
 * Otherwise [executionPositionInGroup] skips all transparent checkpoints; any
 * position other than [Completed.Success] (including `null`) is returned directly. When the
 * position is [Completed.Success], the last non-lifecycle, non-[CommitType.WorkReasoning] commit
 * in [CommitType.StateHistoryCommitTypes] is returned if it is [AssistantMessage.Final], otherwise
 * the [Completed.Success] record is returned. Recognizes existing [AssistantMessage.Final] records
 * only; never inspects encrypted reasoning or queries across groups.
 */
public fun List<AgentCommit>.finalAnswerBoundaryInGroup(): AgentCommit? {
    firstOrNull { it is Snapshot.PendingTools && it.items.isNotEmpty() }?.let { return it }
    val position = executionPositionInGroup { it.commitType }
    if (position !is Completed.Success) return position
    val trailing = lastOrNull {
        val type = it.commitType
        !type.isLifecycleDecision &&
            type != CommitType.WorkReasoning &&
            type in CommitType.StateHistoryCommitTypes
    }
    return if (trailing is AssistantMessage.Final) trailing else position
}

/** Use the returned group for persistence, including an explicit pending reset on completion. */
public fun validateCommitBatch(commits: List<AgentCommit>, currentPending: () -> List<PendingRecord>): List<AgentCommit> {
    validateStoredCommitBatch(commits)
    val type = commits.executionPositionInGroup { it.commitType }?.commitType ?: return commits
    val pending = commits.filterIsInstance<Snapshot.PendingTools>().singleOrNull()
    when (type) {
        CommitType.CompletedSuccess, CommitType.CompletedFailure -> {
            require(pending?.items.isNullOrEmpty()) { "Cannot complete with a non-empty pending snapshot." }
            if (pending == null && currentPending().isNotEmpty()) return commits + Snapshot.PendingTools(emptyList())
        }
        CommitType.Resume, CommitType.AssistantMessageFinal ->
            require((pending?.items ?: currentPending()).isEmpty()) { "Cannot advance with pending tools." }
        else -> Unit
    }
    return commits
}

public suspend fun KodexAgentStorage.getEffectivePendingCommitAt(
    index: Long,
    expectedRevertClock: RevertClock? = null,
): IndexedAgentCommit? =
    getLastCommitsIn(1L..index, setOf(CommitType.SnapshotPendingTools), 1, expectedRevertClock).lastOrNull()

public suspend fun KodexAgentStorage.getCommitsIn(
    range: LongRange,
    types: Set<CommitType> = CommitType.entries.toSet(),
    expectedRevertClock: RevertClock? = null,
): List<IndexedAgentCommit> =
    getFirstCommitsIn(range, types, expectedRevertClock = expectedRevertClock)

public suspend fun KodexAgentStorage.getCommitExact(
    index: Long,
    types: Set<CommitType> = CommitType.entries.toSet(),
    expectedRevertClock: RevertClock? = null,
): List<IndexedAgentCommit> {
    require(index > 0L) { "Index $index must be positive." }
    return getFirstCommitsIn(index..index, types, limit = 1, expectedRevertClock = expectedRevertClock)
}

public suspend fun KodexAgentStorage.getCommitAtOrBefore(
    index: Long,
    types: Set<CommitType> = CommitType.entries.toSet(),
): IndexedAgentCommit? {
    if (index < 0 || types.isEmpty()) return null
    return getLastCommitsIn(1L..index, types, limit = 1).lastOrNull()
}

public suspend fun KodexAgentStorage.getCommitAtOrAfter(
    index: Long,
    types: Set<CommitType> = CommitType.entries.toSet(),
): IndexedAgentCommit? {
    if (types.isEmpty()) return null
    val start = index.coerceAtLeast(1L)
    return getFirstCommitsIn(start..Long.MAX_VALUE, types, limit = 1).firstOrNull()
}

public suspend fun KodexAgentStorage.getSettingsAtOrNull(index: Long): KodexAgentSettings? {
    require(index >= 0) { "Index $index must be non-negative." }
    return getCommitAtOrBefore(index, setOf(CommitType.SnapshotLlmSettings))?.commit as? KodexAgentSettings
}

public suspend fun KodexAgentStorage.getSettingsAt(index: Long): KodexAgentSettings =
    requireNotNull(getSettingsAtOrNull(index)) { "No settings are visible at index $index." }

public suspend fun KodexAgentStorage.getLlmRequestMetaAtOrNull(index: Long): LlmRequestMeta? {
    require(index >= 0) { "Index $index must be non-negative." }
    return latestWindowPartAt(TimelineHead(currentHead().revertClock, index), CommitType.LogProviderRequest)?.commit as LlmRequestMeta?
}

public suspend fun KodexAgentStorage.getPendingToolsAtOrNull(index: Long): List<PendingRecord>? {
    require(index >= 0) { "Index $index must be non-negative." }
    return (getEffectivePendingCommitAt(index)?.commit as? Snapshot.PendingTools)?.items
}

public suspend fun KodexAgentStorage.getAskUsersAt(index: Long): List<AskUserEntry> {
    require(index >= 0) { "Index $index must be non-negative." }
    return (getCommitAtOrBefore(index, setOf(CommitType.SnapshotAskUser))?.commit as? AskUserSnapshot)?.entries ?: emptyList()
}

internal expect suspend fun KodexAgentStorage.readChildEventPageDefault(
    span: PositionSpan,
    childId: AgentId,
    event: ChildKind,
    expectedRevertClock: RevertClock,
): ChildEventPage

internal expect suspend fun KodexAgentStorage.readHistoryDisplayDefault(
    span: PositionSpan,
    scope: HistoryProjectionScope,
    limit: Int,
    direction: CommitGroupPageDirection,
    expectedRevertClock: RevertClock,
): List<HistoryDisplayRow>

internal expect suspend fun KodexAgentStorage.readHistoryIndexDisplayDefault(
    range: Span,
    limit: Int,
    direction: CommitGroupPageDirection,
    expectedRevertClock: RevertClock,
): HistoryIndexDisplayPage

internal expect suspend fun KodexAgentStorage.firstIndexLocationDefault(
    span: PositionSpan,
    deepest: HistoryIndexLocation.Level,
    expectedRevertClock: RevertClock,
): HistoryIndexLocation?

internal expect suspend fun KodexAgentStorage.findAbsorbedTerminalRefsDefault(
    revertClock: RevertClock,
    upperBound: Long,
    candidateRefs: Set<ScriptRunRef>,
): Set<ScriptRunRef>
