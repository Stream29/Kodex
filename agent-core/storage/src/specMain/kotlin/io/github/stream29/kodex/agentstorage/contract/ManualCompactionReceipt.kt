package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Stable summary of the three-valued `resume` execution intent on `Compact` and `ReconfigureExecution`. */
@Serializable
public enum class ResumeIntent(public val wireName: String) {
    /** Omitted (`null`): preserve current execution intent resolved at the execution head. */
    @SerialName("preserve")
    Preserve("preserve"),

    /** Explicit `true`: continue execution when legally supported. */
    @SerialName("resume")
    Resume("resume"),

    /** Explicit `false`: park after settlement without erasing unfinished work. */
    @SerialName("park")
    Park("park");

    public companion object {
        public fun fromWireName(wireName: String): ResumeIntent =
            entries.firstOrNull { it.wireName == wireName }
                ?: throw IllegalArgumentException("Unknown ResumeIntent wireName: $wireName")
    }
}

/** Terminal outcome recorded in a narrow manual-compaction receipt. */
@Serializable
public sealed interface ManualCompactionOutcome {
    public val wireKind: String

    @Serializable
    @SerialName("compacted")
    public data class Compacted(
        public val checkpointIndex: Long,
    ) : ManualCompactionOutcome {
        init {
            require(checkpointIndex > 0L) { "checkpointIndex must be positive: $checkpointIndex" }
        }

        override val wireKind: String get() = "compacted"
    }

    @Serializable
    @SerialName("unchanged")
    public data class Unchanged(
        public val reason: String,
    ) : ManualCompactionOutcome {
        init {
            require(reason.isNotBlank() && '\u0000' !in reason) {
                "unchanged reason must be non-blank without NUL."
            }
        }

        override val wireKind: String get() = "unchanged"
    }
}

/** Write-side outcome; storage fills the authoritative `checkpointIndex` when writing a checkpoint. */
public sealed interface ManualCompactionWriteOutcome {
    /** Writes a checkpoint commit inside the same transaction; storage records the allocated commit index. */
    public data object Compacted : ManualCompactionWriteOutcome

    /** Writes no checkpoint commit; [reason] must be non-blank and free of NUL bytes. */
    public data class Unchanged(
        public val reason: String,
    ) : ManualCompactionWriteOutcome {
        init {
            require(reason.isNotBlank() && '\u0000' !in reason) {
                "unchanged reason must be non-blank without NUL."
            }
        }
    }
}

/** Execution follow-up recorded for a settled manual compaction command. */
@Serializable
public enum class ManualCompactionFollowup(public val wireName: String) {
    @SerialName("continued")
    Continued("continued"),

    @SerialName("parked")
    Parked("parked"),

    @SerialName("blocked")
    Blocked("blocked");

    public companion object {
        public fun fromWireName(wireName: String): ManualCompactionFollowup =
            entries.firstOrNull { it.wireName == wireName }
                ?: throw IllegalArgumentException("Unknown ManualCompactionFollowup wireName: $wireName")
    }
}

/** Immutable narrow receipt persisted in `agent_compact_receipts` (survives `revertTo`, not copied by fork). */
@Serializable
public data class ManualCompactionReceipt(
    public val agentId: AgentId,
    public val commandId: String,
    public val targetRevertClock: Long? = null,
    public val executedRevertClock: Long,
    public val resumeIntent: ResumeIntent,
    public val outcome: ManualCompactionOutcome,
    public val executionFollowup: ManualCompactionFollowup,
    public val createdAt: Instant,
) {
    init {
        require(agentId.value >= 0) { "agentId must be non-negative: $agentId" }
        require(commandId.isNotBlank() && '\u0000' !in commandId) {
            "commandId must be non-blank without NUL."
        }
        require(targetRevertClock == null || targetRevertClock >= 0L) {
            "targetRevertClock must be null or non-negative: $targetRevertClock"
        }
        require(executedRevertClock >= 0L) {
            "executedRevertClock must be non-negative: $executedRevertClock"
        }
    }
}

/** Raised when a manual compaction command ID is re-submitted with a different [ResumeIntent]. */
public class ManualCompactionReceiptConflictException(
    public val agentId: AgentId,
    public val commandId: String,
    public val existingIntent: ResumeIntent,
    public val requestedIntent: ResumeIntent,
) : IllegalStateException(
    "Manual compaction receipt conflict for agent ${agentId.value} command '$commandId': " +
        "existing resumeIntent=${existingIntent.wireName}, requested resumeIntent=${requestedIntent.wireName}.",
)

/** Result of [MutableKodexAgentStorage.commitManualCompactionIfAt]. */
public data class ManualCompactionCommitResult(
    public val receipt: ManualCompactionReceipt,
    /** Newly appended commit group index, or `null` for receipt-only `Unchanged` writes or idempotent replays. */
    public val commitIndex: Long?,
    /** True when an existing receipt with matching [ResumeIntent] was returned without writing. */
    public val replayed: Boolean,
)

/**
 * Distinguishes a pure compare-only pending snapshot check from a settlement fence whose batch
 * writes a replacement `Snapshot.PendingTools`.
 */
public sealed interface ManualCompactionPendingFence {
    public val expected: List<PendingRecord>

    /** Requires the current pending snapshot to equal [expected]; forbids `Snapshot.PendingTools` in `commits`. */
    public data class CompareOnly(
        override val expected: List<PendingRecord>,
    ) : ManualCompactionPendingFence

    /** Requires the current pending snapshot to equal [expected]; requires `Snapshot.PendingTools` in `commits`. */
    public data class Settle(
        override val expected: List<PendingRecord>,
    ) : ManualCompactionPendingFence
}
