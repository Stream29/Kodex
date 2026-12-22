package io.github.stream29.kodex.agentstorage.contract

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
