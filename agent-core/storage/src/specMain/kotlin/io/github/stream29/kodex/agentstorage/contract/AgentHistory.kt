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

    /**
     * Conditional older-page query carrying up to [MaxCandidates] locally cached sealed work groups
     * for server-side range matching without trusting client counts, durations or range selection.
     */
    @Serializable @SerialName("cached_older")
    public data class CachedOlder(
        override val atHead: TimelineHead,
        public val beforeInclusive: Long,
        public val size: Int,
        public val candidates: List<Candidate>,
    ) : AgentHistoryQuery {
        /**
         * Client hint for one sealed work group: only its unique outer anchor and exact inclusive
         * work bounds, never counts or durations.
         */
        @Serializable
        public data class Candidate(
            public val anchorPosition: HistoryPosition,
            public val firstPosition: HistoryPosition,
            public val lastPosition: HistoryPosition,
        ) {
            init {
                require(firstPosition <= lastPosition) {
                    "Invalid cached work group range: $firstPosition..$lastPosition."
                }
                require(lastPosition < anchorPosition) {
                    "Cached work group range $firstPosition..$lastPosition must strictly precede anchor $anchorPosition."
                }
            }

            public val positionRange: PositionSpan
                get() = PositionSpan(firstPosition, lastPosition)
        }

        init {
            require(beforeInclusive in 1L..atHead.headIndex) {
                "Invalid cached older boundary: beforeInclusive=$beforeInclusive, headIndex=${atHead.headIndex}."
            }
            require(size in 1..HistoryPaging.MaxSize) {
                "Invalid history window size: $size."
            }
            require(candidates.size in 1..MaxCandidates) {
                "CachedOlder requires 1..$MaxCandidates candidates, got ${candidates.size}."
            }
            val seenAnchors = HashSet<HistoryPosition>(candidates.size)
            for (candidate in candidates) {
                require(candidate.anchorPosition.commitIndex <= beforeInclusive) {
                    "Candidate anchor ${candidate.anchorPosition} exceeds beforeInclusive=$beforeInclusive."
                }
                require(seenAnchors.add(candidate.anchorPosition)) {
                    "Duplicate candidate anchorPosition: ${candidate.anchorPosition}."
                }
            }
        }

        public fun toPlainOlder(): WindowQuery.Older = WindowQuery.Older(atHead, beforeInclusive, size)

        public companion object {
            public const val MaxCandidates: Int = 32
        }
    }

    /**
     * Ordered context-axis structure query at fixed [atHead].
     *
     * Supplying a non-null [baseHead] requests an incremental direct suffix for the same revert
     * generation (`1 <= baseHead.headIndex <= atHead.headIndex`); the server verifies authorization,
     * timeline head, and latest compaction cut in the same read snapshot and returns `Full`
     * whenever a newer compaction occurred after `baseHead.headIndex`.
     */
    @Serializable @SerialName("context_axis")
    public data class ContextAxis(
        override val atHead: TimelineHead,
        public val baseHead: TimelineHead?,
    ) : AgentHistoryQuery {
        init {
            require(atHead.headIndex > 0L) {
                "ContextAxis requires a positive headIndex, got ${atHead.headIndex}."
            }
            if (baseHead != null) {
                require(baseHead.revertClock == atHead.revertClock) {
                    "ContextAxis baseHead revertClock ${baseHead.revertClock.value} does not match atHead ${atHead.revertClock.value}."
                }
                require(baseHead.headIndex in 1L..atHead.headIndex) {
                    "ContextAxis baseHead.headIndex=${baseHead.headIndex} must be in 1..${atHead.headIndex}."
                }
            }
        }
    }

    /**
     * On-demand hover body read for one real history key or saved-setting field at [atHead].
     *
     * [block] is required on the wire: a non-negative 0-based progressive block index, or explicit
     * `null` to request the last block. Empty readable text accepts only `0` or `null`.
     */
    @Serializable @SerialName("context_hover")
    public data class ContextHover(
        override val atHead: TimelineHead,
        public val target: ContextHoverTarget,
        public val block: Int?,
    ) : AgentHistoryQuery {
        init {
            require(atHead.headIndex > 0L) {
                "ContextHover requires a positive headIndex, got ${atHead.headIndex}."
            }
            require(block == null || block >= 0) {
                "ContextHover block must be null or non-negative, got $block."
            }
            val targetCommitIndex = when (target) {
                is ContextHoverTarget.History -> target.key.commitIndex
                is ContextHoverTarget.Setting -> target.position.commitIndex
            }
            require(targetCommitIndex <= atHead.headIndex) {
                "ContextHover target commitIndex=$targetCommitIndex exceeds atHead.headIndex=${atHead.headIndex}."
            }
        }
    }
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

    /**
     * Conditional older-page result for [AgentHistoryQuery.CachedOlder].
     *
     * Each entry in [reusedAnchors] identifies a sealed outer anchor in [window] whose preceding
     * `UnitRow.WorkGroup` was omitted on the wire because the server matched the client's candidate
     * range. [reusedAnchors] is required on the wire (empty list when no candidate matched),
     * contains unique positions in strictly descending order matching [WindowView.items], and
     * every reused anchor must appear as a `UnitRow.Stable` row at or before
     * `window.openBoundary.sealedThrough` without an accompanying `UnitRow.WorkGroup` row.
     */
    @Serializable @SerialName("cached_older")
    public data class CachedOlder(
        override val head: TimelineHead,
        public val window: WindowView,
        public val lastStreamInvalidatingIndex: Long?,
        public val reusedAnchors: List<HistoryPosition>,
    ) : AgentHistoryResult {
        init {
            require(lastStreamInvalidatingIndex == null || lastStreamInvalidatingIndex in 1L..head.headIndex) {
                "Invalid lastStreamInvalidatingIndex=$lastStreamInvalidatingIndex for head ${head.headIndex}."
            }
            require(reusedAnchors.size <= AgentHistoryQuery.CachedOlder.MaxCandidates) {
                "Too many reused anchors: ${reusedAnchors.size}."
            }
            if (reusedAnchors.isNotEmpty()) {
                val sealedThrough = window.openBoundary.sealedThrough
                require(sealedThrough != null) {
                    "Reused anchors require a non-null openBoundary.sealedThrough."
                }
                var previous: HistoryPosition? = null
                for (anchor in reusedAnchors) {
                    require(anchor.commitIndex <= head.headIndex) {
                        "Reused anchor $anchor exceeds head ${head.headIndex}."
                    }
                    require(anchor <= sealedThrough) {
                        "Reused anchor $anchor exceeds sealedThrough $sealedThrough."
                    }
                    require(previous == null || anchor < previous) {
                        "Reused anchors must be unique and strictly descending: $previous then $anchor."
                    }
                    previous = anchor
                }
                val reusedSet = reusedAnchors.toSet()
                val matchedInOrder = ArrayList<HistoryPosition>(reusedAnchors.size)
                for (item in window.items) {
                    when (item) {
                        is UnitRow.WorkGroup -> require(item.anchorPosition !in reusedSet) {
                            "Reused anchor ${item.anchorPosition} must not also include a WorkGroup row."
                        }
                        is UnitRow.Stable -> if (item.row.position in reusedSet) {
                            matchedInOrder += item.row.position
                        }
                        is UnitRow.ProgressNote -> Unit
                    }
                }
                require(matchedInOrder == reusedAnchors) {
                    "Reused anchors must match Stable rows in window.items order."
                }
            }
        }
    }

    /**
     * Structure-only context-axis response for [AgentHistoryQuery.ContextAxis].
     *
     * Carries the confirmed [head], [meterId] (canonically [ContextInspectionContract.MeterId]),
     * current [savedPrefix] at or before [head], and discriminated [body] (`Full`, `Append`, or
     * `TooManyItems`). Never carries message bodies, previews, commands, paths, or credentials.
     */
    @Serializable @SerialName("context_axis")
    public data class ContextAxis(
        override val head: TimelineHead,
        public val meterId: String,
        public val savedPrefix: ContextSavedPrefix,
        public val body: ContextAxisBody,
    ) : AgentHistoryResult {
        init {
            require(head.headIndex > 0L) {
                "ContextAxis result requires a positive headIndex, got ${head.headIndex}."
            }
            require(meterId.isNotBlank()) {
                "ContextAxis meterId must not be blank."
            }
            require(savedPrefix.settingsPosition.commitIndex <= head.headIndex) {
                "ContextAxis savedPrefix.settingsPosition ${savedPrefix.settingsPosition} exceeds head ${head.headIndex}."
            }
            when (body) {
                is ContextAxisBody.Full -> {
                    body.cut?.let { cut ->
                        require(cut.position.commitIndex <= head.headIndex) {
                            "ContextAxis cut ${cut.position} exceeds head ${head.headIndex}."
                        }
                    }
                    body.items.lastOrNull()?.let { last ->
                        require(last.commitIndex <= head.headIndex) {
                            "ContextAxis item ${last.key} exceeds head ${head.headIndex}."
                        }
                    }
                }
                is ContextAxisBody.Append -> {
                    require(body.baseHead.revertClock == head.revertClock) {
                        "ContextAxis Append baseHead revertClock ${body.baseHead.revertClock.value} does not match head ${head.revertClock.value}."
                    }
                    require(body.baseHead.headIndex in 1L..head.headIndex) {
                        "ContextAxis Append baseHead.headIndex=${body.baseHead.headIndex} outside 1..${head.headIndex}."
                    }
                    body.items.lastOrNull()?.let { last ->
                        require(last.commitIndex <= head.headIndex) {
                            "ContextAxis Append item ${last.key} exceeds head ${head.headIndex}."
                        }
                    }
                }
                is ContextAxisBody.TooManyItems -> Unit
            }
        }
    }

    /**
     * Single-item hover response for [AgentHistoryQuery.ContextHover] at confirmed [head].
     */
    @Serializable @SerialName("context_hover")
    public data class ContextHover(
        override val head: TimelineHead,
        public val found: ContextHoverFound,
    ) : AgentHistoryResult {
        init {
            require(head.headIndex > 0L) {
                "ContextHover result requires a positive headIndex, got ${head.headIndex}."
            }
            val foundCommitIndex = when (found) {
                is ContextHoverFound.History -> found.key.commitIndex
                is ContextHoverFound.Setting -> found.position.commitIndex
            }
            require(foundCommitIndex <= head.headIndex) {
                "ContextHover result commitIndex=$foundCommitIndex exceeds head ${head.headIndex}."
            }
        }
    }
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
