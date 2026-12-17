package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.jvm.JvmInline

/**
 * Shared JSON codec for [TurnControl], [TurnState], and [TurnWakeupEvent].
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
 * Exclusive runtime lease identifying the active Turn owner, its Watchdog deadline,
 * and the positive relative lease TTL granted by the store for monotonic local scheduling.
 */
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

/**
 * Command on the Agent's single FIFO. At a safe point, cancellation wins before any claim.
 * With ordinary pending tools, only a [Resume] or [ClearPending] immediately after a nonempty
 * prefix of [Steer], [AwaitTimeout] and [BuiltinAwaitEvent] commands may pass that prefix.
 * A sealed [AcpAwaitEvent] remains queued until its durable settlement is acknowledged.
 */
@Serializable
public sealed interface TurnControl {
    public val commandId: String

    /** Expected durable revert clock at execution, or no epoch precondition when null. */
    public val targetEpoch: RevertClock?

    /** Optional W3C trace context for the queued operation; never part of command identity. */
    public val traceparent: String? get() = null
    /** Producer wall clock for cross-process queue wait; absent for older producers. */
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
    ) : TurnControl

    @Serializable
    @SerialName("resume")
    public data class Resume(
        override val commandId: String,
        override val targetEpoch: RevertClock? = null,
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

    /** Historical v9 await timeout control; retained for read-only decoding during cutover. */
    @Serializable
    @SerialName("await_timeout")
    public data class AwaitTimeout(
        override val commandId: String,
        override val targetEpoch: RevertClock,
        @SerialName("call_id") public val callId: String,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    /** Managed built-in await delivery (`wait:<awaitId>` or single derived retry) with frozen outcome. */
    @Serializable
    @SerialName("builtin_await_event")
    public data class BuiltinAwaitEvent(
        override val commandId: String,
        override val targetEpoch: RevertClock,
        @SerialName("await_id") public val awaitId: AwaitId,
        @SerialName("call_id") public val callId: String,
        public val outcome: EventOutcome,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("acp_await_event")
    public data class AcpAwaitEvent(
        public override val commandId: String,
        public override val targetEpoch: RevertClock,
        @SerialName("await_id") public val awaitId: AwaitId,
        @SerialName("lease_id") public val leaseId: TurnLeaseId,
        @SerialName("turn_clock") public val turnClock: TurnClock,
        @SerialName("prompt_seq") public val promptSeq: Long,
        public val outcome: EventOutcome,
        public override val traceparent: String? = null,
        public override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl {
        init {
            require(commandId.isNotBlank()) { "AcpAwaitEvent commandId must not be blank." }
            require(turnClock.value > 0L) { "AcpAwaitEvent turnClock must be positive." }
            require(promptSeq > 0L) { "AcpAwaitEvent promptSeq must be positive." }
        }
    }

    @Serializable
    @SerialName("reconfigure_execution")
    public data class ReconfigureExecution(
        override val commandId: String,
        override val targetEpoch: RevertClock?,
        public val intent: ExecutionConfigurationIntent,
        /** Null only for legacy queue payloads; preserve their original execution semantics. */
        public val resume: Boolean? = null,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("compact")
    public data class Compact(
        override val commandId: String,
        override val targetEpoch: RevertClock?,
        /** Null only for legacy queue payloads. */
        public val resume: Boolean? = null,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    /**
     * At the safe point, storage checks [targetEpoch], truncates all tracks at [untilExclusive],
     * advances the revert clock, and cancels outstanding await registrations in one transaction.
     * On commit, the runner prunes the old generation of controls and parks or resumes as requested.
     */
    @Serializable
    @SerialName("revert")
    public data class Revert(
        override val commandId: String,
        override val targetEpoch: RevertClock,
        /** First commit index excluded from the resulting history. */
        public val untilExclusive: Int,
        /** Null only for legacy queue payloads. */
        public val resume: Boolean? = null,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
    ) : TurnControl

    /**
     * Resolve pending tools with their native cancellation results. When [includeAwaits] is false,
     * leave pending awaits intact. Completed items stay committed if a later item fails, so a
     * subsequent request converges on the remaining items.
     */
    @Serializable
    @SerialName("clear_pending")
    public data class ClearPending(
        override val commandId: String,
        override val targetEpoch: RevertClock?,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
        // Keep the wire payload and admission fingerprint for the default scope.
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("include_awaits") public val includeAwaits: Boolean = true,
        /** Null only for legacy queue payloads. */
        public val resume: Boolean? = null,
    ) : TurnControl

    /** Finishes a cancellation whose worker lost its lease before persisting the result. */
    @Serializable
    @SerialName("fail_turn")
    public data class FailTurn(
        override val commandId: String,
        override val targetEpoch: RevertClock,
        public val message: String,
        override val traceparent: String? = null,
        override val enqueuedAtEpochMs: Long? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val reason: TurnStopReason = TurnStopReason.Cancelled,
    ) : TurnControl
}

public fun TurnControl.withQueueObservation(traceparent: String?, enqueuedAtEpochMs: Long?): TurnControl = when (this) {
    is TurnControl.Steer -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Resume -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.AwaitTimeout -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.BuiltinAwaitEvent -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.AcpAwaitEvent -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.ReconfigureExecution -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Compact -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.Revert -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.ClearPending -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
    is TurnControl.FailTurn -> copy(traceparent = traceparent, enqueuedAtEpochMs = enqueuedAtEpochMs)
}

/**
 * Lightweight wakeup event payload identifying an Agent with queued work.
 */
@Serializable
public data class TurnWakeupEvent(
    public val agentId: AgentId,
)

/**
 * Exclusive Watchdog claim until [expectedDeadlineMs]. The unique [claimId] fences stale workers
 * even if a deadline score is reused. [expiredTurn] is absent for an idle, queued-only Agent.
 */
@Serializable
public data class WatchdogEntry(
    public val agentId: AgentId,
    public val expectedDeadlineMs: Long,
    public val claimId: String,
    public val expiredTurn: TurnState.Active?,
)
