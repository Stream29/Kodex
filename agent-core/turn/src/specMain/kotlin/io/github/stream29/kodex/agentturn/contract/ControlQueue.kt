package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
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
    PayloadConflict,

    /** Not yet admitted and arrived after its Relay admission fence (`notAfterMs`) on Redis TIME. */
    WindowExpired;

    /** True for both initial admission ([Accepted]) and idempotent replay ([AlreadyAccepted]). */
    public val isAccepted: Boolean
        get() = this == Accepted || this == AlreadyAccepted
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

/**
 * Exact raw-preserving view of one element in the FIFO, allowing non-destructive peek,
 * conditional ACK by exact raw bytes, and isolation of permanently corrupted elements.
 */
public sealed interface QueuedControlEntry {
    public val rawToken: String
    public val index: Int

    public data class Valid(
        override val rawToken: String,
        override val index: Int,
        public val control: TurnControl,
        /** Proof from the outer sealed_winner envelope, never from the control payload. */
        public val sealedScope: AcpPromptScope? = null,
        /** Store-assigned identity of this admission, not the caller's deduplication key. Null on legacy items. */
        public val deliveryId: String? = null,
    ) : QueuedControlEntry

    public data class Corrupted(
        override val rawToken: String,
        override val index: Int,
        public val errorMessage: String,
        public val commandId: String? = null,
        public val awaitId: AwaitId? = null,
    ) : QueuedControlEntry
}

/** Versioned FIFO snapshot preserving raw element bytes and isolating corrupted entries. */
public data class RawControlsSnapshot(
    public val version: Long,
    public val entries: List<QueuedControlEntry>,
)

/** Result of non-destructively peeking an eligible FIFO entry under lease ownership. */
public data class PeekedControlEntry(
    public val entry: QueuedControlEntry,
    public val version: Long,
    public val selection: ControlSelection,
)

/** Atomic Redis snapshot of live turn, retained expired state, and active Watchdog claim. */
public data class TurnRecoveryStatus(
    public val liveTurn: TurnState.Active?,
    public val retainedState: TurnState.Active?,
    public val hasActiveClaim: Boolean,
)

public enum class ControlSelection {
    Head,

    /** Select Resume or ClearPending immediately after a nonempty Steer/AwaitTimeout/BuiltinAwaitEvent prefix when tools are pending. */
    ResumeBehindSteers,
}

/** Selects the candidate for a versioned claim; this does not consume or reorder any control. */
public fun List<TurnControl>.candidateIndex(selection: ControlSelection): Int = when (selection) {
    ControlSelection.Head -> if (isEmpty()) -1 else 0
    ControlSelection.ResumeBehindSteers -> indexOfFirst {
        it !is TurnControl.Steer && it !is TurnControl.AwaitTimeout && it !is TurnControl.BuiltinAwaitEvent
    }.takeIf { it > 0 && (this[it] is TurnControl.Resume || this[it] is TurnControl.ClearPending) } ?: -1
}

/** A candidate, not permission to execute. [TurnStore.dequeueHead] must still win its atomic CAS. */
public data class ControlClaim(
    public val control: TurnControl,
    public val version: Long,
    public val selection: ControlSelection,
    public val rawToken: String = "",
    public val index: Int = 0,
    public val sealedScope: AcpPromptScope? = null,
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

/** Command IDs are scoped to the agent that accepted the control. */
@Serializable
public data class AgentTurnError(public val agentId: AgentId, public val error: TurnError)

/** ClearPending committed at least one interruption before a later interruption failed. */
public const val PendingClearPartiallyCommittedCode: String = "PENDING_CLEAR_PARTIALLY_COMMITTED"
