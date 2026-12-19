package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import kotlinx.serialization.Serializable

/** Logical index of the latest group containing a [AgentCommitType.MainTrackTypes] record, or `-1` if none. */
public typealias MainTrackCommitIndex = Int

/** One atomic read of the current generation and greatest index across all tracks (`-1` when empty). */
@Serializable
public data class TimelineHead(
    public val revertClock: RevertClock,
    public val headIndex: Int,
)

/** The durable compare-and-set boundary for a turn, independent of parallel non-main-track writes. */
public data class MainTrackFrontier(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val mainTrackIndex: MainTrackCommitIndex,
)

/** Durable turn and last settled stop, independent of runtime lease ownership. */
@Serializable
public data class TurnStopSnapshot(
    public val turnClock: TurnClock,
    public val lastStopped: TurnClock,
)

/** The requested timeline generation is no longer current. */
public class RevertClockMismatchException(
    public val expected: RevertClock,
    public val actual: RevertClock,
) : IllegalStateException("Revert clock mismatch: expected ${expected.value}, actual ${actual.value}.")

/** The same failure has already been committed on this history branch. */
public class TurnErrorAlreadyCommittedException : IllegalStateException("Turn error already committed.")

/** A turn's fenced write no longer matches the requested turn, main-track position, or replay window. */
public class MainTrackFrontierMismatchException(
    public val expectedTurnClock: TurnClock,
    public val expectedMainTrackIndex: MainTrackCommitIndex?,
    public val actual: MainTrackFrontier,
    public val expectedReplayThrough: Int? = null,
    public val actualHeadIndex: Int? = null,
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
