package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlin.time.Instant

/** Publishes snapshot zero into empty storage and returns the generation that accepted it. */
public expect suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings): RevertClock

/**
 * Reconstructs the model-visible message window at [index].
 *
 * The latest checkpoint replaces its logical prefix. A late switch recovery covers only
 * the original switch group; input committed between selection and recovery stays visible.
 * Only semantic history is included. If [expectedRevertClock] is supplied, all reads
 * must observe that generation; otherwise the generation is captured at entry.
 */
public expect suspend fun KodexAgentStorage.activeMessageWindowAt(
    index: Int,
    expectedRevertClock: RevertClock? = null,
): List<AgentCommit>

/** Logical window with durable positions, before applying the current target's clipping. */
public expect suspend fun KodexAgentStorage.unclippedWindowAt(
    index: Int,
    expectedRevertClock: RevertClock,
): List<IndexedAgentCommit>

/** Resolves the original switch position, even after later settings snapshots and recovery. */
public expect suspend fun KodexAgentStorage.switchHandoffAt(
    index: Int,
    expectedRevertClock: RevertClock,
): StableSwitchHandoff?

public expect fun KodexAgentStorage.historyReadInstruction(
    through: HistoryPosition,
    expectedRevertClock: RevertClock,
): String

/** Active continuation cursor together with the commit [index] and [revertClock] at which it was recorded. */
public data class IndexedContinuation<out C : ContinuationCursor>(
    public val index: Int,
    public val cursor: C,
    public val revertClock: Long,
) {
    init {
        require(index >= 0) { "IndexedContinuation index must be >= 0: $index" }
        require(revertClock >= 1L) { "IndexedContinuation revertClock must be >= 1: $revertClock" }
    }

    public val continuation: StableContinuation
        get() = StableContinuation(cursor, revertClock)
}

/**
 * Returns the latest active [StableContinuation] visible at [throughIndex] for [revertClock],
 * together with its persisted commit index, or `null` if none is active.
 */
public expect suspend fun KodexAgentStorage.latestActiveContinuationWithIndex(
    revertClock: Long,
    throughIndex: Int,
): IndexedContinuation<ContinuationCursor>?

/**
 * Resolves the active ACP continuation cursor matching [settings]'s runner binding and working
 * directory at [frontier], together with its persisted commit index, or `null` when absent,
 * invalidated, or bound to a different ACP target.
 */
public expect suspend fun KodexAgentStorage.activeAcpContinuationWithIndex(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): IndexedContinuation<ContinuationCursor.Acp>?

/**
 * Cold-start delivery plan computed at one frozen [MainTrackFrontier] for a new ACP session.
 *
 * [directRange] covers inbound steer commits proven unsent to the new session (empty when none).
 * [historyUpperBound] is the disjoint inclusive commit-index upper bound for SQL history
 * inspection (`-1` when no history precedes [directRange]).
 */
public data class AcpColdStartPlan(
    public val directRange: IntRange,
    public val historyUpperBound: Int,
    public val warnings: List<String> = emptyList(),
)

/**
 * Computes the unique persisted cold-start delivery range and disjoint SQL history upper bound for
 * a new ACP session at [frontier].
 *
 * All reads are pinned to [frontier]'s revert clock and main-track index; a generation change
 * fails the entire projection with [io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException].
 * [beforeInputsIndex] is the current unattempted lease's pre-input main-track index (`-1..h`),
 * or `null` when absent.
 */
public expect suspend fun KodexAgentStorage.computeAcpColdStartPlan(
    frontier: MainTrackFrontier,
    beforeInputsIndex: Int? = null,
): AcpColdStartPlan

/**
 * Returns the latest active [StableContinuation] visible at [throughIndex] for [revertClock],
 * or `null` if no continuation exists in the active compaction window, if a
 * [StableContinuationInvalid] sentinel supersedes it, if its `revertClock` does not match
 * [revertClock], or if subsequent model-output commits supersede it.
 */
public expect suspend fun KodexAgentStorage.latestActiveContinuation(
    revertClock: Long,
    throughIndex: Int,
): StableContinuation?

/**
 * Appends one self-contained compaction output, updated settings, compaction metadata, and
 * continuation record ([continuation] when preserved, otherwise [StableContinuationInvalid]) at
 * a single commit index. The append is fenced by [expected].
 */
public expect suspend fun MutableKodexAgentStorage.appendCompaction(
    expected: MainTrackFrontier,
    output: CompactionCheckpoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: StableContinuation? = null,
): Int

/**
 * Computes the bounded retained prefix (up to the 64,000-token retention budget) for a new
 * compaction checkpoint covering commits through [upToIndex].
 */
public expect suspend fun KodexAgentStorage.buildCompactionRetainedItems(
    upToIndex: Int,
    expectedRevertClock: RevertClock? = null,
    requiredInbound: List<CompactionRetainedItem> = emptyList(),
): List<CompactionRetainedItem>

/** Only new notes: the active checkpoint already owns its retained prefix. */
public expect suspend fun KodexAgentStorage.handoffProgressAt(
    index: Int,
    expectedRevertClock: RevertClock,
    nativeOnly: Boolean,
): List<StableMessageCommit>

/** Clean rows plus the single selected handoff at its original delivery boundary. */
public expect suspend fun KodexAgentStorage.modelWindowAt(
    index: Int,
    expectedRevertClock: RevertClock,
): List<IndexedAgentCommit>

/** Strip superseded snapshots without moving or duplicating the remaining history. */
public expect fun List<IndexedAgentCommit>.withHandoffProgress(
    handoff: StableSwitchHandoff,
): List<IndexedAgentCommit>

/** Only initial view selection is fenced; subsequent acceptance records describe an already sent request. */
public val List<AgentCommit>.selectsRetention: Boolean get() = any {
    it is CompactionCheckpoint || it is StableSwitchHandoff && !it.selecting &&
        (it.through == null || !it.accepted && it.rejectedTokens != null) &&
        (it.clipped.isNotEmpty() || it.progress.isNotEmpty())
}

/** Retry only a proven, uncommitted progress conflict, never the upstream operation. */
public expect suspend fun KodexAgentStorage.commitRetainedView(
    commits: List<AgentCommit>,
    through: Int,
    epoch: RevertClock,
    validate: suspend (List<AgentCommit>) -> Unit = {},
    write: suspend (List<AgentCommit>, Int) -> Int,
): Int
