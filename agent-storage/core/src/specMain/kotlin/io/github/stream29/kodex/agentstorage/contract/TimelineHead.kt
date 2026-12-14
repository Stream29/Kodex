package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** Durable timeline generation, stored in `agents.cache_nonce`. Advances only on revert. */
@Serializable
@JvmInline
public value class RevertClock(public val value: Long)

/** Durable fencing token advanced atomically by each [MutableKodexAgentStorage.beginTurn]. */
@Serializable
@JvmInline
public value class TurnClock(public val value: Long)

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

/** The requested timeline generation is no longer current. */
public class RevertClockMismatchException(
    public val expected: RevertClock,
    public val actual: RevertClock,
) : IllegalStateException("Revert clock mismatch: expected ${expected.value}, actual ${actual.value}.")

/** A turn's fenced write no longer matches the requested turn, main-track position, or replay window. */
public class MainTrackFrontierMismatchException(
    public val expectedTurnClock: TurnClock,
    public val expectedMainTrackIndex: MainTrackCommitIndex?,
    public val actual: MainTrackFrontier,
    public val expectedReplayThrough: Int? = null,
    public val actualHeadIndex: Int? = null,
) : IllegalStateException(
    if (expectedReplayThrough != null) {
        "Replay frontier drifted after index $expectedReplayThrough (actual head $actualHeadIndex) at $actual."
    } else {
        "Main-track frontier mismatch: expected turn ${expectedTurnClock.value}, " +
            "index $expectedMainTrackIndex; actual $actual."
    },
)
