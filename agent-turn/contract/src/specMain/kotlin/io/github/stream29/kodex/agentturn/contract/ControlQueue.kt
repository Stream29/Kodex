package io.github.stream29.kodex.agentturn.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Immediate admission only. No outcome is persisted or replayed. */
@Serializable
public enum class ControlAdmission {
    /** First admission of this command ID within the deduplication window; appended and wake requested. */
    Accepted,

    /** Idempotent duplicate of an already-admitted command ID and canonical payload within the window. */
    AlreadyAccepted,

    /** Same command ID was already admitted with a different canonical payload within the window. */
    PayloadConflict;

    /** True for both initial admission ([Accepted]) and idempotent replay ([AlreadyAccepted]). */
    public val isAccepted: Boolean
        get() = this != PayloadConflict
}

/**
 * Explicit deduplication key domain separating caller-supplied command IDs from backend-generated
 * system command IDs without guessing from command ID prefixes.
 */
@Serializable
public enum class ControlDeduplicationScope(public val wireName: String) {
    @SerialName("client")
    Client("client"),

    @SerialName("system")
    System("system");

    public companion object {
        public fun fromWireName(wireName: String): ControlDeduplicationScope =
            entries.firstOrNull { it.wireName == wireName }
                ?: throw IllegalArgumentException("Unknown ControlDeduplicationScope wireName: $wireName")
    }
}

/** Atomic, versioned view of the entire FIFO, not just Steer commands. */
@Serializable
public data class ControlsSnapshot(
    public val version: Long,
    public val commands: List<TurnControl>,
)

public enum class ControlSelection {
    Head,

    /** Select Resume or ClearPending immediately after a nonempty Steer/AwaitTimeout prefix when tools are pending. */
    ResumeBehindSteers,
}

/** Selects the candidate for a versioned claim; this does not consume or reorder any control. */
public fun List<TurnControl>.candidateIndex(selection: ControlSelection): Int = when (selection) {
    ControlSelection.Head -> if (isEmpty()) -1 else 0
    ControlSelection.ResumeBehindSteers -> indexOfFirst { it !is TurnControl.Steer && it !is TurnControl.AwaitTimeout }
        .takeIf { it > 0 && (this[it] is TurnControl.Resume || this[it] is TurnControl.ClearPending) } ?: -1
}

/** A candidate, not permission to execute. [TurnStore.dequeueHead] must still win its atomic CAS. */
public data class ControlClaim(
    public val control: TurnControl,
    public val version: Long,
    public val selection: ControlSelection,
)

@Serializable
public enum class StopResult {
    Requested,
    AlreadyRequested,
    NoActiveLease,
    LeaseChanged,
}

/** A known control failure delivered live only, never a durable queue settlement. */
@Serializable
public data class TurnError(
    public val commandId: String,
    /** Stable serialized kind of the failed [TurnControl]. */
    public val kind: String,
    public val code: String,
    public val message: String,
)

/** ClearPending committed at least one interruption before a later interruption failed. */
public const val PendingClearPartiallyCommittedCode: String = "PENDING_CLEAR_PARTIALLY_COMMITTED"
