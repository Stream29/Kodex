package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Instant

/** Stable row key. A Work Group uses the first (oldest) commit it contains. */
public sealed interface AcpHistoryItem {
    public val commitIndex: Int
    public val createdAt: Instant

    public data class User(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val text: String,
        public val imageCount: Int,
    ) : AcpHistoryItem

    public data class Assistant(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val text: String,
        public val turnDuration: Duration?,
    ) : AcpHistoryItem

    public data class Plan(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val entries: List<AcpPlanEntry>,
    ) : AcpHistoryItem

    /** A committed answered form, not the interactive/pending sibling. */
    public data class AskUser(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val entry: AcpAskUserEntry,
    ) : AcpHistoryItem

    public data class Error(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val message: String,
    ) : AcpHistoryItem

    public data class Stopped(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val reason: String,
    ) : AcpHistoryItem

    public data class TurnDivider(
        override val commitIndex: Int,
        override val createdAt: Instant,
        public val stopReason: String?,
        public val turnDuration: Duration?,
    ) : AcpHistoryItem
}

public sealed interface AcpWorkItem : AcpHistoryItem

public interface AcpReasoningItem : AcpWorkItem {
    public val text: String
    public val expanded: StateFlow<Boolean>
    /** Blank reasoning text is never expandable. */
    public fun toggleExpanded()
}

public data class AcpToolItem(
    override val commitIndex: Int,
    override val createdAt: Instant,
    public val action: AcpToolAction,
) : AcpWorkItem

public interface AcpWorkGroupItem : AcpHistoryItem {
    public val lastCommitIndex: Int
    public val itemCount: Int
    public val state: StateFlow<AcpWorkGroupState>
    public fun toggleExpanded()
}

public sealed interface AcpWorkGroupState {
    public val elapsed: Duration

    public data class Collapsed(override val elapsed: Duration) : AcpWorkGroupState
    public data class Expanding(override val elapsed: Duration, public val job: Job) : AcpWorkGroupState
    /** Newest-first, like the top-level history. */
    public data class Expanded(override val elapsed: Duration, public val children: List<AcpWorkItem>) : AcpWorkGroupState
    public data class Failed(override val elapsed: Duration, public val message: String) : AcpWorkGroupState
}
