package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import kotlinx.serialization.Serializable

public typealias MainTrackCommitIndex = Long

@Serializable
public data class TimelineHead(
    public val revertClock: RevertClock,
    public val headIndex: Long,
) {
    init { require(headIndex >= 0L) }
}

@Serializable
public data class MainTrackFrontier(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val mainTrackIndex: MainTrackCommitIndex,
) {
    init { require(mainTrackIndex >= 0L) }
}

@Serializable
public data class TurnStopSnapshot(
    public val turnClock: TurnClock,
    public val lastStopped: TurnClock,
)

/** Execution status, independent of completion and of the presence of a Redis lease. */
public enum class TurnStatus(public val wireName: String) {
    Parked("parked"),
    Open("open"),
    Interrupted("interrupted"),
}

/** The absence of a snapshot and an explicitly empty snapshot are distinct write fences. */
public data class PendingBoundary(
    public val position: HistoryPosition?,
    public val items: List<PendingRecord>,
) {
    init { require(position != null || items.isEmpty()) }
}

/** One durable cut. A queue observation or an unissued Redis clock cannot create this value. */
public data class ExecutionBoundary(
    public val frontier: MainTrackFrontier,
    public val head: HistoryPosition?,
    public val status: TurnStatus,
    public val pending: PendingBoundary,
) {
    init {
        require(frontier.mainTrackIndex <= (head?.commitIndex ?: 0L))
        require(status == TurnStatus.Parked || frontier.turnClock.value > 0L)
        val snapshot = pending.position
        require(snapshot == null || (head != null && snapshot <= head && snapshot.commitIndex <= frontier.mainTrackIndex))
    }

    public val through: TimelineHead
        get() = TimelineHead(frontier.revertClock, head?.commitIndex ?: 0L)
}

/** Private per-agent K. Never serialized in history or forwarded to clients or forks. */
public data class AcpSessionCursor(
    public val clientConfigId: String,
    public val cwd: AgentCwd,
    public val externalSessionId: String,
    public val through: HistoryPosition,
) {
    init {
        require(clientConfigId.isNotBlank() && externalSessionId.isNotBlank())
    }
}

/** Compare the previous whole row, including absence. No cursor is recovered from a log entry. */
public data class AcpCursorChange(
    public val expected: AcpSessionCursor?,
    public val replacement: AcpSessionCursor?,
    public val questions: AcpNativeAskBatchEffect,
)

/** One indivisible group: the exact parts and source slots used for lost-response reconciliation. */
public data class ExecutionWrite(
    public val expected: ExecutionBoundary,
    public val leaseId: String,
    public val commits: List<AgentCommit>,
    public val sourceEventIds: Map<Int, String>,
    public val pendingDrafts: List<PendingToolDraft>? = null,
    public val acp: AcpCursorChange? = null,
) {
    init {
        require(expected.status == TurnStatus.Open && leaseId.isNotBlank())
        require(commits.isNotEmpty())
        require(sourceEventIds.all { (part, source) -> part in commits.indices && source.isNotBlank() })
        require(sourceEventIds.values.toSet().size == sourceEventIds.size)
        require(pendingDrafts == null || pendingDrafts.isNotEmpty())
    }
}

public sealed interface ExecutionWriteResult {
    public data class Written(public val commitIndex: Long) : ExecutionWriteResult {
        init { require(commitIndex > 0L) }
    }
    public data object NotWritten : ExecutionWriteResult
    public data object Unknown : ExecutionWriteResult
}

public class RevertClockMismatchException(
    public val expected: RevertClock,
    public val actual: RevertClock,
) : IllegalStateException("Revert clock mismatch: expected ${expected.value}, actual ${actual.value}.")

public class TurnErrorAlreadyCommittedException : IllegalStateException("Turn error already committed.")

public class MainTrackFrontierMismatchException(
    public val expectedTurnClock: TurnClock,
    public val expectedMainTrackIndex: MainTrackCommitIndex?,
    public val actual: MainTrackFrontier,
    public val expectedReplayThrough: Long? = null,
    public val actualHeadIndex: Long? = null,
    public val stopped: Boolean = false,
    public val progressDrift: Boolean = false,
) : IllegalStateException(
    if (stopped) {
        "Turn ${expectedTurnClock.value} has already stopped."
    } else if (expectedReplayThrough != null) {
        "Replay frontier drifted after index $expectedReplayThrough (actual head $actualHeadIndex) at $actual."
    } else {
        "Main-track frontier mismatch: expected turn ${expectedTurnClock.value}, " +
            "index $expectedMainTrackIndex; actual $actual."
    },
)
