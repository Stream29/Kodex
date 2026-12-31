package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCut
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryDisplayEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Duration
import kotlin.time.Instant

public object HistoryPaging {
    public const val PageSize: Int = 32
    public const val InitialLoadSize: Int = 48
    public const val PrefetchDistance: Int = PageSize / 2
    public const val MaxSize: Int = 4 * PageSize
}

@Serializable
public data class Row(public val commitIndex: Long, public val partIndex: Int) {
    init {
        require(commitIndex > 0 && partIndex >= 0) { "Invalid history row: $commitIndex:$partIndex." }
    }

    public val position: HistoryPosition
        get() = HistoryPosition(commitIndex, partIndex)
}

@Serializable
public data class Span(public val firstInclusive: Long, public val lastInclusive: Long) {
    init {
        require(firstInclusive > 0 && lastInclusive >= firstInclusive) {
            "Invalid history interval: $firstInclusive..$lastInclusive."
        }
    }

    public fun toLongRange(): LongRange = firstInclusive..lastInclusive
}

/** Overflow-safe successor of this [HistoryPosition]. */
public fun HistoryPosition.nextPosition(): HistoryPosition =
    if (partIndex < Int.MAX_VALUE) {
        HistoryPosition(commitIndex, partIndex + 1)
    } else {
        check(commitIndex < Long.MAX_VALUE) { "History position overflow at $this." }
        HistoryPosition(commitIndex + 1L, 0)
    }

/** Overflow-safe predecessor of this [HistoryPosition], or null at history start `(1, 0)`. */
public fun HistoryPosition.previousPositionOrNull(): HistoryPosition? = when {
    partIndex > 0 -> HistoryPosition(commitIndex, partIndex - 1)
    commitIndex > 1L -> HistoryPosition(commitIndex - 1L, Int.MAX_VALUE)
    else -> null
}

/** Inclusive total-order span over [HistoryPosition] within one revert generation. */
@Serializable
public data class PositionSpan(
    public val firstInclusive: HistoryPosition,
    public val lastInclusive: HistoryPosition,
) {
    init {
        require(firstInclusive <= lastInclusive) {
            "Invalid history position interval: $firstInclusive..$lastInclusive."
        }
    }

    public val commitSpan: Span
        get() = Span(firstInclusive.commitIndex, lastInclusive.commitIndex)

    public operator fun contains(position: HistoryPosition): Boolean =
        position >= firstInclusive && position <= lastInclusive

    public companion object {
        public fun ofCommit(commitIndex: Long): PositionSpan =
            PositionSpan(HistoryPosition(commitIndex, 0), HistoryPosition(commitIndex, Int.MAX_VALUE))

        public fun ofCommits(firstInclusive: Long, lastInclusive: Long): PositionSpan =
            PositionSpan(HistoryPosition(firstInclusive, 0), HistoryPosition(lastInclusive, Int.MAX_VALUE))
    }
}

@Serializable
public sealed interface AgentHistoryQuery {
    public val atHead: TimelineHead?

    @Serializable @SerialName("window")
    public data class Window(public val query: WindowQuery) : AgentHistoryQuery {
        override val atHead: TimelineHead? get() = query.atHead
    }

    @Serializable @SerialName("group")
    public data class Group(override val atHead: TimelineHead, public val groupRange: PositionSpan) : AgentHistoryQuery

    @Serializable @SerialName("turn_patches")
    public data class TurnPatches(override val atHead: TimelineHead, public val patchIndex: Long) : AgentHistoryQuery

    @Serializable @SerialName("child_event")
    public data class ChildEvent(
        override val atHead: TimelineHead,
        public val childId: AgentId,
        public val event: ChildKind,
        public val afterExclusive: Long,
        public val beforeRowExclusive: Row?,
    ) : AgentHistoryQuery

    @Serializable @SerialName("index_page")
    public data class IndexPage(
        override val atHead: TimelineHead, public val range: Span, public val limit: Int?,
    ) : AgentHistoryQuery
}

/**
 * Preserves the original position, time and ordinary event. A checkpoint is only a [CompactionCut]:
 * Native, Pruned and Repaired carry only their kind, Summary keeps the exact text and Handoff
 * keeps both original through coordinates. No recovery data or command association survives.
 * Empty fields in the legacy wire shape are placeholders, not evidence about stored values.
 * Never use these cuts for replay, prefix recomputation, persistence or command acknowledgement.
 *
 * @throws IllegalArgumentException if [commitIndex] is not positive or [partIndex] is negative.
 */
@Serializable(with = HistoryDisplayRowSerializer::class)
public data class HistoryDisplayRow(
    public val commitIndex: Long,
    public val commit: HistoryDisplayEvent,
    public val createdAt: Instant = Instant.DISTANT_PAST,
    public val partIndex: Int = 0,
) {
    public val position: HistoryPosition = HistoryPosition(commitIndex, partIndex)
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal expect object HistoryDisplayRowSerializer : KSerializer<HistoryDisplayRow> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: HistoryDisplayRow)
    override fun deserialize(decoder: Decoder): HistoryDisplayRow
}

@Serializable
public sealed interface AgentHistoryResult {
    public val head: TimelineHead

    @Serializable @SerialName("window")
    public data class Window(
        override val head: TimelineHead, public val window: WindowView, public val lastStreamInvalidatingIndex: Long?,
    ) : AgentHistoryResult

    @Serializable @SerialName("group")
    public data class Group(
        override val head: TimelineHead,
        public val items: List<WorkItem>,
        public val previousTimestamp: Instant?,
        public val progressNotes: List<UnitRow.ProgressNote> = emptyList(),
    ) : AgentHistoryResult

    /**
     * Successful patches in commit and part order through the requested [head].
     * [turnStartIndex] is one past the last turn terminal strictly before the clicked
     * commit, or 1 if there is none. A terminal in the clicked commit ends this turn.
     * Encoded as `turn` with required fields `rev`, `cut`, `first` and `patches`;
     * `rev` and `cut` reconstruct [head] without a nested head on the wire.
     *
     * @throws IllegalArgumentException if [headIndex] is negative or [turnStartIndex] is outside `1..headIndex`.
     */
    @Serializable @SerialName("turn")
    public data class TurnPatches(
        @SerialName("rev") private val revertClock: RevertClock,
        @SerialName("cut") private val headIndex: Long,
        @SerialName("first") public val turnStartIndex: Long,
        public val patches: List<StablePatch>,
    ) : AgentHistoryResult {
        @kotlinx.serialization.Transient
        override val head: TimelineHead = TimelineHead(revertClock, headIndex)

        init { require(turnStartIndex in 1L..headIndex) }
    }

    @Serializable @SerialName("child_event")
    public data class ChildEvent(
        override val head: TimelineHead, public val match: ChildMatch, public val checkedThrough: Long,
    ) : AgentHistoryResult

    /**
     * All matching index parts in selected groups, with display-only cuts as in [HistoryDisplayRow].
     * [hasMore] is true only when another older matching group exists inside the requested interval
     * (always `false` for unlimited requests). Encodes as type `"idx"` with `"rows"` and required `"m"`.
     */
    @Serializable @SerialName("idx")
    public data class IndexPage(
        override val head: TimelineHead,
        @SerialName("rows") public val commits: List<HistoryDisplayRow>,
        @SerialName("m") public val hasMore: Boolean,
    ) : AgentHistoryResult

    /**
     * Navigation-only result when an [InitialWindow.Around] request does not replace the window.
     * [resumeCursor] is required on the wire (explicit `null` means an exact miss without further pages).
     */
    @Serializable @SerialName("no_window")
    public data class NoWindow(
        override val head: TimelineHead,
        public val resumeCursor: Long?,
    ) : AgentHistoryResult
}

@Serializable
public sealed interface WindowQuery {
    public val atHead: TimelineHead?

    @Serializable @SerialName("older")
    public data class Older(
        override val atHead: TimelineHead, public val beforeInclusive: Long, public val size: Int,
    ) : WindowQuery

    @Serializable @SerialName("newer")
    public data class Newer(
        override val atHead: TimelineHead,
        public val afterExclusive: Long,
        public val size: Int,
        public val expandCallIds: List<String> = emptyList(),
    ) : WindowQuery

    @Serializable @SerialName("tail")
    public data class Tail(
        override val atHead: TimelineHead,
        public val newestLoaded: Long?,
        public val size: Int,
        public val expandCallIds: List<String> = emptyList(),
    ) : WindowQuery
}

@Serializable
public sealed interface InitialWindow : WindowQuery {
    override val atHead: TimelineHead? get() = null

    @Serializable @SerialName("latest")
    public data class Latest(public val size: Int) : InitialWindow

    @Serializable @SerialName("around")
    public data class Around(
        public val expectedClock: RevertClock?,
        public val target: Target,
        public val olderSize: Int,
        public val newerSize: Int,
    ) : InitialWindow, AgentHistoryQuery {
        override val atHead: TimelineHead? get() = null
    }
}

@Serializable
public sealed interface Target {
    public val exactAnchor: Boolean

    @Serializable @SerialName("by_row")
    public data class ByRow(
        public val commitIndex: Long, public val partIndex: Int?, override val exactAnchor: Boolean,
    ) : Target

    @Serializable @SerialName("by_child")
    public data class ByChild(
        public val childId: AgentId,
        public val event: ChildKind,
        public val beforeRowExclusive: Row?,
        override val exactAnchor: Boolean,
    ) : Target
}

@Serializable
public enum class ChildKind { Creation, Completion }

@Serializable
public sealed interface PageContinuation {
    @Serializable @SerialName("exhausted")
    public data object Exhausted : PageContinuation
    @Serializable @SerialName("more_visible")
    public data class MoreVisible(public val cursor: Long) : PageContinuation
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val cursor: Long) : PageContinuation
}

@Serializable
public sealed interface TargetResolution {
    @Serializable @SerialName("found")
    public data class Found(public val row: Row) : TargetResolution
    @Serializable @SerialName("not_found")
    public data object NotFound : TargetResolution
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val resumeCursor: Long) : TargetResolution
}

@Serializable
public sealed interface ChildMatch {
    @Serializable @SerialName("matched")
    public data class Matched(public val row: HistoryDisplayRow) : ChildMatch
    @Serializable @SerialName("not_found")
    public data object NotFound : ChildMatch
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val resumeCursor: Long) : ChildMatch
}

@Serializable
public data class OpenWorkGroupSummary(
    public val positionRange: PositionSpan,
    public val itemCount: Int,
    public val progressNoteCount: Int,
    public val elapsed: Duration,
) {
    init {
        require(itemCount >= 0 && progressNoteCount >= 0 && (itemCount > 0 || progressNoteCount > 0)) {
            "Invalid open work group summary counts: itemCount=$itemCount, progressNoteCount=$progressNoteCount."
        }
        require(!elapsed.isNegative() && elapsed.isFinite()) {
            "Invalid open work group summary elapsed duration: $elapsed."
        }
    }
}

@Serializable
public data class Boundary(
    public val sealedThrough: HistoryPosition?,
    public val openWorkGroupSummary: OpenWorkGroupSummary? = null,
    public val openPendingCount: Int = 0,
) {
    init {
        require(openPendingCount >= 0) { "Invalid open pending count: $openPendingCount." }
    }
}

@Serializable
public data class WorkItem(public val row: IndexedAgentCommit, public val elapsed: Duration)

@Serializable
public sealed interface UnitRow {
    /** Checkpoint anchors carry only the cut defined by [HistoryDisplayRow]. */
    @Serializable @SerialName("stable")
    public data class Stable(
        public val row: HistoryDisplayRow, public val elapsed: Duration, public val turnDuration: Duration?,
    ) : UnitRow

    @Serializable @SerialName("work_group")
    public data class WorkGroup(
        public val positionRange: PositionSpan,
        public val itemCount: Int,
        public val elapsed: Duration,
        public val anchorPosition: HistoryPosition,
        public val progressNoteCount: Int = 0,
    ) : UnitRow {
        init {
            require(itemCount >= 0 && progressNoteCount >= 0) {
                "Invalid work group counts: itemCount=$itemCount, progressNoteCount=$progressNoteCount."
            }
        }
    }

    @Serializable @SerialName("progress_note")
    public data class ProgressNote(
        public val row: IndexedAgentCommit,
        public val workPositionRange: PositionSpan?,
        public val itemCount: Int,
        public val elapsed: Duration,
    ) : UnitRow {
        init {
            val commit = row.commit
            require(commit is IndexEvent.NoSteer.ProgressNote && !commit.systemNotice) {
                "UnitRow.ProgressNote requires a non-system IndexEvent.NoSteer.ProgressNote commit."
            }
            require(itemCount >= 0) { "Invalid progress note item count: $itemCount." }
        }
    }
}

@Serializable
public data class ExpandedProgressNote(
    public val row: Row,
    public val items: List<WorkItem>,
)

@Serializable
public data class ExpandedGroup(
    public val anchorPosition: HistoryPosition,
    public val group: AgentHistoryResult.Group,
    public val expandedProgressNotes: List<ExpandedProgressNote> = emptyList(),
)

@Serializable
public data class WindowView(
    public val items: List<UnitRow>,
    public val scannedRange: Span?,
    public val older: PageContinuation,
    public val newer: PageContinuation,
    public val openBoundary: Boundary,
    public val targetResolution: TargetResolution?,
    public val expandedGroups: List<ExpandedGroup>,
    public val expandedProgressNotes: List<ExpandedProgressNote> = emptyList(),
)

public class InvalidHistoryBoundaryException(index: Long, head: TimelineHead) :
    IllegalArgumentException("History index $index exceeds head ${head.headIndex}.")

public expect fun TimelineHead.requireHistoryBoundary(atHead: TimelineHead)

/**
 * Reads the selected history projection. Checkpoints follow [HistoryDisplayRow], not self-contained
 * recovery semantics.
 *
 * For window results, [AgentHistoryResult.Window.lastStreamInvalidatingIndex] is obtained via
 * [KodexAgentStorage.readLastCommitIndexAt] and does not guarantee payload validation on storage
 * backends that read keys and types only (such as PostgreSQL).
 */
public expect suspend fun KodexAgentStorage.readHistory(query: AgentHistoryQuery, currentHead: TimelineHead): AgentHistoryResult

/**
 * Projects one bounded history window at [WindowQuery.atHead] (or [currentHead] when omitted).
 * Checkpoints are display-only cuts as specified by [HistoryDisplayRow], never recovery windows.
 * When [knownPendingCount] is non-null, it supplies the caller's already-read effective
 * `Snapshot.PendingTools` item count at that same head without re-querying pending tools.
 */
public expect suspend fun KodexAgentStorage.readHistoryWindow(
    query: WindowQuery,
    currentHead: TimelineHead,
    knownPendingCount: Int? = null,
): WindowView

/**
 * Returns the commit index of the latest display-stream-invalidating group in `1..head.headIndex`,
 * still reading all matching parts of that last group via [KodexAgentStorage.getLastCommitsIn]
 * (so matching payloads remain decoded and validated).
 *
 * @return The latest matching commit index, or `null` only when no matching commit exists.
 * @throws RevertClockMismatchException When [head.revertClock] does not match the current timeline,
 *   even for an empty read.
 */
public expect suspend fun KodexAgentStorage.lastStreamInvalidatingIndex(head: TimelineHead): Long?

public expect suspend fun KodexAgentStorage.findTurnStartCommit(upperInclusive: Long, clock: RevertClock): IndexedAgentCommit?

public expect fun ExpandableToolCommit.acpHistoryCallId(): String?

public expect fun elapsedBetween(previousTimestamp: Instant?, currentTimestamp: Instant?): Duration
