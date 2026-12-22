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

@Serializable
public data class TurnLease(
    public val leaseId: TurnLeaseId,
    public val deadlineEpochMs: Long,
    public val ttlMs: Long,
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

    public val targetEpoch: RevertClock?

    public val traceparent: String? get() = null
    public val enqueuedAtEpochMs: Long? get() = null

    @Serializable
    @SerialName("steer")
    public data class Steer(
        override val commandId: String,
        override val targetEpoch: RevertClock? = null,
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
        override val targetEpoch: RevertClock? = null,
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
        override val targetEpoch: RevertClock,
        public val anchor: AwaitTimeoutAnchor,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl {
        init { require(targetEpoch.value == anchor.revertClock) }
    }

    @Serializable
    @SerialName("reconfigure_execution")
    public data class ReconfigureExecution(
        override val commandId: String,
        override val targetEpoch: RevertClock?,
        public val intent: ExecutionConfigurationIntent,
        public val resume: Boolean,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("compact")
    public data class Compact(
        override val commandId: String,
        override val targetEpoch: RevertClock?,
        public val resume: Boolean,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("revert")
    public data class Revert(
        override val commandId: String,
        override val targetEpoch: RevertClock,
        public val untilExclusive: Long,
        public val resume: Boolean,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("progress_note")
    public data class ProgressNote(
        override val commandId: String,
        override val targetEpoch: RevertClock,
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
