package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.openai.PlanItemArg
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Instant

/** Budgets count distinct commit indexes, never individual ordinals. */
public object HistoryPaging {
    public const val PageSize: Int = 64
    public const val InitialLoadSize: Int = 3 * PageSize
    public const val PrefetchDistance: Int = PageSize
    public const val MaxSize: Int = 4 * PageSize
}

@Serializable
public data class Row(public val commitIndex: Int, public val ordinal: Int) {
    init {
        require(commitIndex >= 0 && ordinal >= 0) { "Invalid history row: $commitIndex:$ordinal." }
    }
}

@Serializable
public data class Span(public val firstInclusive: Int, public val lastInclusive: Int) {
    init {
        require(firstInclusive >= 0 && lastInclusive >= firstInclusive) {
            "Invalid history interval: $firstInclusive..$lastInclusive."
        }
    }

    public fun toIntRange(): IntRange = firstInclusive..lastInclusive
}

@Serializable
public sealed interface AgentHistoryQuery {
    public val atHead: TimelineHead?

    @Serializable @SerialName("window")
    public data class Window(public val query: WindowQuery) : AgentHistoryQuery {
        override val atHead: TimelineHead? get() = query.atHead
    }

    @Serializable @SerialName("group")
    public data class Group(override val atHead: TimelineHead, public val groupRange: Span) : AgentHistoryQuery

    @Serializable @SerialName("message_work")
    public data class MessageWork(override val atHead: TimelineHead, public val range: Span) : AgentHistoryQuery

    @Serializable @SerialName("turn_patches")
    public data class TurnPatches(override val atHead: TimelineHead, public val patchIndex: Int) : AgentHistoryQuery

    @Serializable @SerialName("child_event")
    public data class ChildEvent(
        override val atHead: TimelineHead,
        public val childId: AgentId,
        public val event: ChildKind,
        public val afterExclusive: Int,
        public val beforeRowExclusive: Row?,
    ) : AgentHistoryQuery

    @Serializable @SerialName("index_page")
    public data class IndexPage(
        override val atHead: TimelineHead, public val range: Span, public val limit: Int?,
    ) : AgentHistoryQuery
}

@Serializable
public sealed interface AgentHistoryResult {
    public val head: TimelineHead

    @Serializable @SerialName("window")
    public data class Window(
        override val head: TimelineHead, public val window: WindowView, public val lastStreamInvalidatingIndex: Int?,
    ) : AgentHistoryResult

    @Serializable @SerialName("group")
    public data class Group(
        override val head: TimelineHead,
        public val leadingWork: List<IndexedAgentCommit>,
        public val previousTimestamp: Instant?,
        public val messages: List<UnitRow.MessageGroup>,
    ) : AgentHistoryResult

    @Serializable @SerialName("message_work")
    public data class MessageWork(
        override val head: TimelineHead, public val commits: List<IndexedAgentCommit>,
    ) : AgentHistoryResult

    @Serializable @SerialName("turn_patches")
    public data class TurnPatches(override val head: TimelineHead, public val patches: List<StablePatch>) : AgentHistoryResult

    @Serializable @SerialName("child_event")
    public data class ChildEvent(
        override val head: TimelineHead, public val match: ChildMatch, public val checkedThrough: Int,
    ) : AgentHistoryResult

    @Serializable @SerialName("index_page")
    public data class IndexPage(
        override val head: TimelineHead, public val commits: List<IndexedAgentCommit>,
    ) : AgentHistoryResult
}

@Serializable
public sealed interface WindowQuery {
    public val atHead: TimelineHead?

    @Serializable @SerialName("older")
    public data class Older(
        override val atHead: TimelineHead, public val beforeInclusive: Int, public val size: Int,
    ) : WindowQuery

    @Serializable @SerialName("newer")
    public data class Newer(
        override val atHead: TimelineHead,
        public val afterExclusive: Int,
        public val size: Int,
        public val previousOpenMessage: Int?,
        public val expandCallIds: List<String>,
    ) : WindowQuery

    @Serializable @SerialName("tail")
    public data class Tail(
        override val atHead: TimelineHead,
        public val newestLoaded: Int?,
        public val previousOpenMessage: Int?,
        public val size: Int,
        public val expandCallIds: List<String>,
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
    ) : InitialWindow
}

@Serializable
public sealed interface Target {
    public val exactAnchor: Boolean

    @Serializable @SerialName("by_row")
    public data class ByRow(
        public val index: Int, public val ordinal: Int?, override val exactAnchor: Boolean,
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

/** Feed [MoreVisible.cursor] or [ScanBudgetReached.cursor] directly into Older.beforeInclusive or Newer.afterExclusive. */
@Serializable
public sealed interface Continuation {
    @Serializable @SerialName("exhausted")
    public data object Exhausted : Continuation
    @Serializable @SerialName("more_visible")
    public data class MoreVisible(public val cursor: Int) : Continuation
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val cursor: Int) : Continuation
}

/** Child lookups resume backwards with beforeRowExclusive = Row(resumeCursor, 0). */
@Serializable
public sealed interface TargetResolution {
    @Serializable @SerialName("found")
    public data class Found(public val row: Row) : TargetResolution
    @Serializable @SerialName("not_found")
    public data object NotFound : TargetResolution
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val resumeCursor: Int) : TargetResolution
}

@Serializable
public sealed interface CreationLookup {
    @Serializable @SerialName("found")
    public data class Found(public val creation: IndexedAgentCommit) : CreationLookup
    @Serializable @SerialName("not_found")
    public data object NotFound : CreationLookup
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val resumeCursor: Int) : CreationLookup
}

@Serializable
public sealed interface ChildMatch {
    @Serializable @SerialName("matched")
    public data class Matched(public val row: IndexedAgentCommit) : ChildMatch
    @Serializable @SerialName("not_found")
    public data object NotFound : ChildMatch
    @Serializable @SerialName("scan_budget_reached")
    public data class ScanBudgetReached(public val resumeCursor: Int) : ChildMatch
}

@Serializable
public data class Boundary(
    public val openMessageIndex: Int?, public val sealedThrough: Int, public val openMessageSummary: MessageSummary?,
)

@Serializable
public data class MessageSummary(public val commitIndex: Int, public val workItemCount: Int, public val elapsed: Duration)

@Serializable
public sealed interface UnitRow {
    @Serializable @SerialName("stable")
    public data class Stable(
        public val row: IndexedAgentCommit, public val elapsed: Duration, public val turnDuration: Duration?,
    ) : UnitRow

    @Serializable @SerialName("work_group")
    public data class WorkGroup(
        public val indexRange: Span,
        public val itemCount: Int,
        public val elapsed: Duration,
        public val anchorIndex: Int,
        public val messageCommitCount: Int,
    ) : UnitRow

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable @SerialName("message_group")
    public data class MessageGroup(
        public val key: Row,
        public val message: String,
        public val createdAt: Instant,
        public val workIndexRange: Span?,
        public val workItemCount: Int,
        public val elapsed: Duration,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val todo: List<PlanItemArg>? = null,
    ) : UnitRow
}

@Serializable
public data class CreationLink(public val completion: Row, public val lookup: CreationLookup)

@Serializable
public data class ExpandedGroup(public val anchorIndex: Int, public val group: AgentHistoryResult.Group)

@Serializable
public data class WindowView(
    /** Newest first. All ordinals and the virtual group of one anchor travel together. */
    public val items: List<UnitRow>,
    public val scannedRange: Span?,
    public val older: Continuation,
    public val newer: Continuation,
    public val openBoundary: Boundary,
    public val targetResolution: TargetResolution?,
    public val subagentCreations: List<CreationLink>,
    public val expandedGroups: List<ExpandedGroup>,
)

public class InvalidHistoryBoundaryException(index: Int, head: TimelineHead) :
    IllegalArgumentException("History index $index exceeds head ${head.headIndex}.")

public expect fun TimelineHead.requireHistoryBoundary(atHead: TimelineHead)

public expect suspend fun KodexAgentStorage.readHistory(query: AgentHistoryQuery, currentHead: TimelineHead): AgentHistoryResult

public expect suspend fun KodexAgentStorage.readHistoryWindow(query: WindowQuery, currentHead: TimelineHead): WindowView

public expect suspend fun KodexAgentStorage.lastStreamInvalidatingIndex(head: TimelineHead): Int?

public expect suspend fun KodexAgentStorage.findTurnStartCommit(upperInclusive: Int, clock: RevertClock): IndexedAgentCommit?

public expect fun StableAssistantMessage.isSilentTurnSeal(): Boolean

public expect fun ExpandableToolCommit.acpHistoryCallId(): String?

public expect fun elapsedBetween(previousTimestamp: Instant?, currentTimestamp: Instant?): Duration
