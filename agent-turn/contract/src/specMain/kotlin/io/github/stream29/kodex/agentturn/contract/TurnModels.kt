package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.jvm.JvmInline

/**
 * Shared JSON codec for [TurnControl], [TurnLeaseState], and [TurnWakeupEvent].
 *
 * Uses the same wire policy as `OpenAiJsonCodec` so embedded [AgentCommit.Steerable]
 * payloads serialize identically.
 */
public val TurnControlJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Identity of one execution lease. Callers must never reuse an ID for a new lease. */
@Serializable
@JvmInline
public value class TurnLeaseId(public val value: String) {
    init {
        require(value.isNotBlank())
    }
}

/**
 * Exclusive runtime lease identifying the active Turn owner and its Watchdog deadline.
 */
@Serializable
public data class TurnLease(
    public val turnId: String,
    public val deadlineEpochMs: Long,
) {
    public val leaseId: TurnLeaseId get() = TurnLeaseId(turnId)
}

/**
 * Minimal runtime lease state for an active Turn (nullable when idle).
 */
@Serializable
public data class TurnLeaseState(
    public val turnId: String,
    public val cancelling: Boolean = false,
) {
    public val leaseId: TurnLeaseId get() = TurnLeaseId(turnId)
}

/** Why an idle or interrupted turn is being resumed. */
@Serializable
public enum class ResumeReason {
    @SerialName("user_requested")
    UserRequested,

    @SerialName("recovery_after_disconnect")
    RecoveryAfterDisconnect,
}

/**
 * Persistent control command queued on an Agent's Redis control channel.
 */
@Serializable
public sealed interface TurnControl {
    public val commandId: String
    public val targetEpoch: Long?
    public val expectedEpoch: Long? get() = targetEpoch
    /** Optional W3C trace context for the queued operation; never part of command identity. */
    public val traceparent: String? get() = null
    /** Producer wall clock for cross-process queue wait; absent for older producers. */
    public val enqueuedAtEpochMs: Long? get() = null

    @Serializable
    @SerialName("steer")
    public data class Steer(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        public val events: List<AgentCommit.Steerable>,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("resume")
    public data class Resume(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        /** A Watchdog recovery obligation; a later terminal commit supersedes it. */
        public val interruptedAtIndex: Int? = null,
        public val reason: ResumeReason = if (interruptedAtIndex != null) {
            ResumeReason.RecoveryAfterDisconnect
        } else {
            ResumeReason.UserRequested
        },
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("reconfigure_execution")
    public data class ReconfigureExecution(
        override val commandId: String,
        override val targetEpoch: Long?,
        public val intent: ExecutionConfigurationIntent,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("compact")
    public data class Compact(
        override val commandId: String,
        override val targetEpoch: Long?,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("revert")
    public data class Revert(
        override val commandId: String,
        override val targetEpoch: Long,
        /** First commit index excluded from the resulting history. */
        public val untilExclusive: Int,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("clear_pending")
    public data class ClearPending(
        override val commandId: String,
        override val targetEpoch: Long?,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl
}

public fun TurnControl.withQueueObservation(traceparent: String?, enqueuedAtEpochMs: Long?): TurnControl = when (this) {
    is TurnControl.Steer -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Resume -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.ReconfigureExecution -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Compact -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Revert -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.ClearPending -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
}

/**
 * Paired raw serialized control JSON and decoded [TurnControl] so queue acknowledgements and
 * removals can perform exact byte-level CAS matching against the backing queue.
 */
public data class TurnControlEnvelope(
    public val raw: String,
    public val control: TurnControl,
)

/**
 * Lightweight wakeup event payload identifying an Agent with queued work.
 */
@Serializable
public data class TurnWakeupEvent(
    public val agentId: AgentId,
)

/**
 * Watchdog lease entry claimed upon expiration, paired with the exact claim deadline score
 * required for conditional cleanup via [TurnStore.removeWatchdogIfClaimed].
 */
@Serializable
public data class WatchdogEntry(
    public val agentId: AgentId,
    public val expectedDeadlineMs: Long,
    public val wasCancelling: Boolean = false,
    public val claimId: String? = null,
)
