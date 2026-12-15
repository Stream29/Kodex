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

/**
 * Authoritative durable turn barrier snapshot (`agents.turn_clock`, `agents.stopped_through`,
 * `agents.active_lease_id`). Satisfies `0 <= stoppedThrough <= turnClock`,
 * `turnClock - stoppedThrough <= 1`, and `(activeLeaseId == null) == (stoppedThrough == turnClock)`.
 */
@Serializable
public data class TurnBarrierSnapshot(
    public val turnClock: TurnClock,
    public val stoppedThrough: TurnClock,
    public val activeLeaseId: String?,
) {
    init {
        require(stoppedThrough.value >= 0L && stoppedThrough.value <= turnClock.value) {
            "Invalid turn barrier: stoppedThrough=${stoppedThrough.value}, turnClock=${turnClock.value}."
        }
        require(turnClock.value - stoppedThrough.value <= 1L) {
            "Invalid turn barrier gap: stoppedThrough=${stoppedThrough.value}, turnClock=${turnClock.value}."
        }
        require((activeLeaseId == null) == (stoppedThrough.value == turnClock.value)) {
            "Invalid turn barrier lease state: activeLeaseId=$activeLeaseId, stoppedThrough=${stoppedThrough.value}, turnClock=${turnClock.value}."
        }
    }

    public val isActive: Boolean get() = stoppedThrough.value < turnClock.value

    private val acceptsStandalone: Boolean
        get() = turnClock.value == 0L || activeLeaseId == "unmanaged:${turnClock.value}"

    public fun checkStartLease(leaseId: String?, expectedTurnClock: TurnClock?) {
        if (leaseId == null && !acceptsStandalone ||
            leaseId != null && (leaseId.isBlank() || leaseId.startsWith("unmanaged:"))
        ) throw TurnBarrierMismatchException(expectedTurnClock, leaseId, this)
    }

    public fun checkWriteLease(leaseId: String?, expectedTurnClock: TurnClock) {
        val allowed = if (leaseId == null) acceptsStandalone
        else leaseId.isNotBlank() && isActive && activeLeaseId == leaseId
        if (!allowed) throw TurnBarrierMismatchException(expectedTurnClock, leaseId, this)
    }
}

/** Result of attempting to close a turn barrier (`stopThrough` / `stopIfLeaseMatches`). */
public data class TurnStopResult(
    public val turnClock: TurnClock,
    public val stoppedThrough: TurnClock,
    public val transitioned: Boolean,
    public val matchedLease: Boolean,
)

/** The requested timeline generation is no longer current. */
public class RevertClockMismatchException(
    public val expected: RevertClock,
    public val actual: RevertClock,
) : IllegalStateException("Revert clock mismatch: expected ${expected.value}, actual ${actual.value}.")

/** The durable turn barrier rejected a turn start or fenced write due to a stale turn clock, closed barrier, or foreign lease. */
public class TurnBarrierMismatchException(
    public val expectedTurnClock: TurnClock?,
    public val expectedLeaseId: String?,
    public val actual: TurnBarrierSnapshot,
    message: String = "Turn barrier mismatch: expected turn=${expectedTurnClock?.value}, lease=$expectedLeaseId; actual=$actual.",
) : IllegalStateException(message)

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
