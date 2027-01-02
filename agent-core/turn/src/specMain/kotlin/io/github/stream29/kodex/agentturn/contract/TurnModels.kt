package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.jvm.JvmInline

public val TurnControlJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

@Serializable
@JvmInline
public value class TurnLeaseId(public val value: String) {
    init {
        require(value.isNotBlank())
    }
}

/** Dedicated [TurnLeaseId] prefix reserving a short mutual-exclusion lease for parked Stop settlement. */
public const val ParkedStopLeasePrefix: String = "parked-stop:"

/** Returns whether this lease belongs to the parked Stop mutual-exclusion namespace. */
public fun TurnLeaseId.isParkedStopLease(): Boolean = value.startsWith(ParkedStopLeasePrefix)

/** Evidence returned by acquisition itself. A later observation cannot identify a fresh handoff. */
public enum class TurnLeaseOrigin { Fresh, InheritedCancellation, ParkedStop }

@Serializable
public data class TurnLease(
    public val leaseId: TurnLeaseId,
    public val deadlineEpochMs: Long,
    public val ttlMs: Long,
    /** Renewal and transport copies do not establish acquisition history. */
    @kotlinx.serialization.Transient public val origin: TurnLeaseOrigin? = null,
) {
    init {
        require(ttlMs > 0L) { "TurnLease.ttlMs must be positive, got $ttlMs." }
    }
}

@Serializable
public sealed interface TurnStopReason {
    @Serializable
    @SerialName("cancelled")
    public data object Cancelled : TurnStopReason

    @Serializable
    @SerialName("failed")
    public data class Failed(public val message: String) : TurnStopReason {
        init {
            require(message.isNotBlank() && '\u0000' !in message) { "Failure message must not be blank or contain NUL." }
        }
    }
}

@Serializable
public sealed interface TurnControl {
    public val commandId: String

    public val targetRevertClock: RevertClock?

    public val traceparent: String? get() = null
    public val enqueuedAtEpochMs: Long? get() = null

    @Serializable
    @SerialName("steer")
    public data class Steer(
        override val commandId: String,
        override val targetRevertClock: RevertClock? = null,
        public val events: List<AgentCommit.Steerable>,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("source_event_id") public val sourceEventId: String? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("owner_agent_id") public val ownerAgentId: AgentId? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("occurred_event") public val occurredEvent: EventOutcome.Occurred? = null,
    ) : TurnControl

    @Serializable
    @SerialName("resume")
    public data class Resume(
        override val commandId: String,
        override val targetRevertClock: RevertClock? = null,
        public val interruptedAtIndex: Long? = null,
        public val reason: ResumeReason = if (interruptedAtIndex != null) {
            ResumeReason.Recovery
        } else {
            ResumeReason.UserRequest
        },
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("await_timeout")
    public data class AwaitTimeout(
        override val commandId: String,
        override val targetRevertClock: RevertClock,
        public val anchor: AwaitTimeoutAnchor,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl {
        init { require(targetRevertClock.value == anchor.revertClock) }
    }

    /**
     * Three-valued execution intent: `null` (omitted) preserves current execution intent at the
     * execution head, `true` explicitly resumes when legally supported, `false` explicitly parks
     * after settlement without discarding unfinished work.
     */
    @Serializable
    @SerialName("reconfigure_execution")
    public data class ReconfigureExecution(
        override val commandId: String,
        override val targetRevertClock: RevertClock?,
        public val intent: ExecutionConfigurationIntent,
        public val resume: Boolean? = null,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    /**
     * Three-valued execution intent: `null` (omitted) preserves current execution intent at the
     * execution head, `true` explicitly resumes when legally supported, `false` explicitly parks
     * after settlement without discarding unfinished work.
     */
    @Serializable
    @SerialName("compact")
    public data class Compact(
        override val commandId: String,
        override val targetRevertClock: RevertClock?,
        public val resume: Boolean? = null,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("revert")
    public data class Revert(
        override val commandId: String,
        override val targetRevertClock: RevertClock,
        public val untilExclusive: Long,
        public val resume: Boolean,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("progress_note")
    public data class ProgressNote(
        override val commandId: String,
        override val targetRevertClock: RevertClock,
        public val message: String,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

}

public fun TurnControl.withQueueObservation(traceparent: String?, enqueuedAtEpochMs: Long?): TurnControl = when (this) {
    is TurnControl.Steer -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Resume -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.AwaitTimeout -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.ReconfigureExecution -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Compact -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Revert -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.ProgressNote -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
}

@Serializable
public data class TurnWakeupEvent(
    public val agentId: AgentId,
)

@Serializable
public data class WatchdogEntry(
    public val agentId: AgentId,
    public val expectedDeadlineMs: Long,
    public val claimId: String,
    public val expiredTurn: TurnState.Active?,
)

/** Outcome of attempting to renew an active preview stream's retention. */
public sealed interface TurnStreamRenewalResult {
    /** Authoritative check confirmed ownership and active stream, and refreshed retention. */
    public data object Renewed : TurnStreamRenewalResult

    /** Authoritative check confirmed ownership and active stream, but the stream key is missing. */
    public data object StreamMissing : TurnStreamRenewalResult

    /** Authoritative check found the same lease in cancelling phase. */
    public data object Cancelling : TurnStreamRenewalResult

    /** Authoritative check rejected ownership or active stream identity (expired, replaced, wrong phase or flow). */
    public data object FencedRejected : TurnStreamRenewalResult

    /** Outcome could not be confirmed (transient transport error, timeout, local miss, or ambiguous false). */
    public data class Unconfirmed(public val cause: Throwable? = null) : TurnStreamRenewalResult
}

/** Outcome of atomically sealing an active preview stream as a read-only tail segment. */
public sealed interface TurnStreamSealResult {
    /** Atomically cleared A51 current stream, registered the sealed segment, and woke readers. */
    public data object Sealed : TurnStreamSealResult

    /** Idempotently matched an already-registered sealed segment and woke readers without extending TTL. */
    public data object AlreadySealed : TurnStreamSealResult

    /** Lease expired/lost or turn is cancelling; caller must propagate ownership loss or stop. */
    public data object FencedRejected : TurnStreamSealResult

    /** Stream log key is missing or expired. */
    public data object StreamMissing : TurnStreamSealResult

    /** Unsettled frozen batch/unsent tail, state mismatch, abandoned projection, or unexpected log extension. */
    public data class Rejected(public val reason: String) : TurnStreamSealResult

    /** Transport outcome unknown; caller may retry idempotently or conditionally clear an unsealed writer. */
    public data class Unconfirmed(public val cause: Throwable? = null) : TurnStreamSealResult
}
