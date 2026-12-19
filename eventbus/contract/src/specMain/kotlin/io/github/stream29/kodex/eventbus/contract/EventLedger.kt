package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

public val DefaultOccurredEventRetention: Duration = 24.hours
public val DefaultAwaitResultRetention: Duration = 1.hours

public enum class EventWaitMode(public val wireName: String) {
    Builtin("builtin"),
    Acp("acp"),
    External("external"),
    AskCreator("ask_creator"),
    ;

    public val isManaged: Boolean get() = this == Builtin || this == Acp
    public val isExternalFamily: Boolean get() = this == External || this == AskCreator

    public companion object {
        public fun fromWireName(value: String): EventWaitMode =
            entries.singleOrNull { it.wireName == value }
                ?: error("Unknown event_awaits.mode: '$value'")
    }
}

public data class DynamicEventRow(
    public val eventId: String,
    public val payloadJson: String?,
    public val occurredAt: Instant?,
    public val deadline: Instant?,
) {
    public val isOccurred: Boolean get() = occurredAt != null
    public val isTerminalPreparing: Boolean get() = occurredAt == null && deadline != null && eventId.startsWith("terminal:")
    public val isTerminalPending: Boolean get() = !isOccurred && eventId.startsWith("terminal:")
    public val isPlainPending: Boolean get() = occurredAt == null && deadline == null && payloadJson == null
}

public data class EventAwaitRecord(
    public val awaitId: AwaitId,
    public val mode: EventWaitMode,
    public val principal: String?,
    public val hostBindingJson: String?,
    public val agentId: AgentId?,
    public val epoch: RevertClock?,
    public val askId: AskId?,
    public val turnClock: TurnClock?,
    public val leaseId: String?,
    public val promptSeq: Long?,
    public val callId: String?,
    public val expiresAt: Instant?,
    public val attachVersion: Long,
    public val attachSeq: Long,
    public val attachHandle: String?,
    public val activeUntil: Instant?,
    public val attachedUntil: Instant?,
    public val resultJson: String?,
    public val consumedAt: Instant?,
    public val retainUntil: Instant?,
) {
    public fun decodedOutcomeOrNull(): EventOutcome? =
        resultJson?.let { DynamicEventJson.decodeFromString(EventOutcome.serializer(), it) }
}

public sealed interface EmitDynamicEventResult {
    public data class Transitioned(public val occurredAt: Instant) : EmitDynamicEventResult
    public data class AlreadyOccurred(public val row: DynamicEventRow) : EmitDynamicEventResult
    public data object RetiredOrMissing : EmitDynamicEventResult
    public data class TicketMismatch(public val expected: String?, public val actual: String) : EmitDynamicEventResult
}

public sealed interface WaitResolutionResult {
    public data class Resolved(public val outcome: EventOutcome) : WaitResolutionResult
    public data class AlreadyResolved(public val outcome: EventOutcome) : WaitResolutionResult
    public data object StillPending : WaitResolutionResult
}

/** Command identity for an Owner event steer in `pg_wakeup_outbox` and `:controls`. */
public fun ownerEventCommandId(eventId: String, ownerAgentId: AgentId): String =
    "event:$eventId:${ownerAgentId.value}"

/** Command identity for an initial managed wait delivery in `pg_wakeup_outbox` and `:controls`. */
public fun waitDeliveryCommandId(awaitId: AwaitId): String =
    "wait:${awaitId.value}"

/** Command identity for the single derived retry of an expired initial managed wait delivery. */
public fun waitRetryCommandId(awaitId: AwaitId, originalRowId: Long): String =
    "wait-retry:${awaitId.value}:$originalRowId"

/** Parses `<awaitId>` from `wait:<awaitId>` (initial managed wait command only). */
public fun parseInitialWaitCommandIdOrNull(commandId: String): AwaitId? {
    if (!commandId.startsWith("wait:")) return null
    val rest = commandId.removePrefix("wait:")
    val value = rest.toLongOrNull() ?: return null
    return if (value > 0L && rest == value.toString()) AwaitId(value) else null
}

/** Parses `(awaitId, originalRowId)` from `wait-retry:<awaitId>:<origRowId>`. */
public fun parseWaitRetryCommandIdOrNull(commandId: String): Pair<AwaitId, Long>? {
    if (!commandId.startsWith("wait-retry:")) return null
    val parts = commandId.removePrefix("wait-retry:").split(':')
    if (parts.size != 2) return null
    val awaitVal = parts[0].toLongOrNull() ?: return null
    val rowId = parts[1].toLongOrNull() ?: return null
    if (awaitVal <= 0L || rowId <= 0L || parts[0] != awaitVal.toString() || parts[1] != rowId.toString()) return null
    return AwaitId(awaitVal) to rowId
}

public fun interface DynamicEventAuthorizer {
    /**
     * Checks whether the caller may observe [parsedId], given optional frozen [retainedScope] (for
     * already-occurred retained events whose source entity may have been deleted) or live entity
     * root/agent ownership. Must return `false` to reject with `FORBIDDEN`.
     */
    public fun isAuthorized(
        parsedId: DynamicEventId,
        retainedScope: DynamicEventAuthScope?,
        liveRootAgentId: AgentId?,
        liveAgentId: AgentId?,
    ): Boolean
}

public fun defaultAcpControlEncoder(wait: EventAwaitRecord, outcome: EventOutcome): TurnControl.AcpAwaitEvent =
    TurnControl.AcpAwaitEvent(
        commandId = waitDeliveryCommandId(wait.awaitId), targetEpoch = checkNotNull(wait.epoch), awaitId = wait.awaitId,
        leaseId = TurnLeaseId(checkNotNull(wait.leaseId)), turnClock = checkNotNull(wait.turnClock),
        promptSeq = checkNotNull(wait.promptSeq), outcome = outcome,
    )

@Serializable
public data class AcpHostBinding(
    @SerialName("invocationId") public val invocationId: String,
    @SerialName("attachmentGeneration") public val attachmentGeneration: Long,
)

@Serializable
public data class AskCreatorHostBinding(
    @SerialName("invocationId") public val invocationId: String,
)

public fun encodeAcpHostBindingJson(binding: AcpHostBinding): String =
    Json.encodeToString(AcpHostBinding.serializer(), binding.also { require(it.invocationId.isNotBlank() && it.attachmentGeneration > 0) })
public fun decodeAcpHostBindingOrNull(json: String?): AcpHostBinding? =
    json?.let { raw ->
        try {
            Json.decodeFromString(AcpHostBinding.serializer(), raw).takeIf { it.invocationId.isNotBlank() && it.attachmentGeneration > 0 }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
public fun encodeAskCreatorHostBindingJson(binding: AskCreatorHostBinding): String =
    Json.encodeToString(AskCreatorHostBinding.serializer(), binding.also { require(it.invocationId.isNotBlank()) })
public fun decodeAskCreatorHostBindingOrNull(json: String?): AskCreatorHostBinding? =
    json?.let { raw ->
        try {
            Json.decodeFromString(AskCreatorHostBinding.serializer(), raw).takeIf { it.invocationId.isNotBlank() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

public data class WaitAttachmentPolicy(
    // A killed instance cannot detach. Let a surviving client reclaim within its 12s retry window.
    public val heartbeatLease: Duration = 6.seconds,
    public val reconnectGrace: Duration = 15.seconds,
    public val awaitRetention: Duration = DefaultAwaitResultRetention,
    public val eventRetention: Duration = DefaultOccurredEventRetention,
)

public sealed interface RegisterExternalWaitResult {
    public data class ImmediateResult(public val record: EventAwaitRecord, public val outcome: EventOutcome) : RegisterExternalWaitResult
    public data class Attached(
        public val record: EventAwaitRecord,
        public val ticket: AcpWaitTicket,
        public val remainingActiveMs: Long,
    ) : RegisterExternalWaitResult
}

public sealed interface RegisterAcpWaitResult {
    public data class Attached(
        public val record: EventAwaitRecord,
        public val ticket: AcpWaitTicket,
        public val remainingActiveMs: Long,
        public val immediateOutcome: EventOutcome?,
    ) : RegisterAcpWaitResult
}

public data class CreatedAskWithCreatorWait(
    public val entry: AskUserEntry,
    public val revertClock: RevertClock,
    public val awaitRecord: EventAwaitRecord,
    public val ticket: AcpWaitTicket,
    public val remainingActiveMs: Long,
)

public sealed interface ResumeEventAwaitResult {
    public data class ReadOnlyResolved(public val outcome: EventOutcome) : ResumeEventAwaitResult

    public data class Claimed(
        public val record: EventAwaitRecord,
        public val ticket: AcpWaitTicket,
        public val remainingActiveMs: Long,
    ) : ResumeEventAwaitResult

    public data object ActiveConflict : ResumeEventAwaitResult
}

public data class WaitHeartbeatResult(
    public val renewed: Boolean,
    public val remainingActiveMs: Long = 0L,
    public val resolvedOutcome: EventOutcome? = null,
)

public data class WakeupOutboxEntry(
    public val id: Long,
    public val agentId: AgentId,
    public val commandId: String,
    public val payloadJson: String,
    public val eventId: String?,
    public val claimToken: String,
    public val attempts: Int,
    public val notAfterMs: Long,
    public val dedupEvidenceValidUntilMs: Long? = null,
)

/** Admission result for a claimed outbox entry. */
public sealed interface WakeupDeliveryOutcome {
    /** Admitted (`Accepted` or `AlreadyAccepted`) in Redis; relay may ACK-delete the outbox row. */
    public data object Admitted : WakeupDeliveryOutcome

    /** Redis `TIME > not_after_ms` and command was unseen in System dedup (Lua `WindowExpired`). */
    public data object WindowExpired : WakeupDeliveryOutcome

    /** Permanent payload conflict in Redis (`ControlAdmission.Conflict`). */
    public data object Conflict : WakeupDeliveryOutcome
    public data object DeferredAttachment : WakeupDeliveryOutcome
}

public typealias AcpControlEncoder = (EventAwaitRecord, EventOutcome) -> TurnControl

public fun interface WakeupControlSink {
    public suspend fun deliver(entry: WakeupOutboxEntry, command: TurnControl): WakeupDeliveryOutcome
}

/** Bound to one write transaction. The caller owns tree/agent locks and commit. */
public interface EventLedger {
    public fun emit(
        eventId: String, payload: DynamicEventRecordPayload, now: Instant, allowInsertOnEmit: Boolean = true,
        expectedDispatchTicket: String? = null, epochlessOwnerSteer: Boolean = false,
        ownerTargetEpochOverride: RevertClock? = null, eventRetention: Duration = DefaultOccurredEventRetention,
    ): EmitDynamicEventResult
    public fun retire(eventIds: Set<String>, reason: String, now: Instant, allowDeleteTerminalPreparing: Boolean = false): Boolean
    public fun registerOwnerInterest(eventId: String, ownerAgentId: AgentId, ownerEpoch: RevertClock? = null)
    public fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, eventId: String? = null, createdAt: Instant? = null)
}

public interface EventLedgerStore {
    public suspend fun readWaitRecord(awaitId: AwaitId): EventAwaitRecord?
    public suspend fun inspectAndResolveExternalOrAskWait(awaitId: AwaitId, ticket: AcpWaitTicket): EventOutcome?
    public suspend fun heartbeatWait(awaitId: AwaitId, ticket: AcpWaitTicket): WaitHeartbeatResult
    public suspend fun resumeOrClaimWait(
        awaitId: AwaitId, cursorAttachVersion: Long, principal: String, newAttachHandle: String,
        verifyAcpHost: ((EventAwaitRecord, AcpHostBinding) -> Boolean)? = null,
    ): ResumeEventAwaitResult
}

public interface EventAwaitService : EventLedgerStore {
    public suspend fun awaitExternal(
        principal: String, rawEventIds: List<String>, timeoutDuration: Duration?,
        authorizer: DynamicEventAuthorizer, attachHandle: String,
    ): RegisterExternalWaitResult
    public suspend fun awaitManaged(
        principal: String, agentId: AgentId, epoch: RevertClock, turnClock: TurnClock, leaseId: String, promptSeq: Long,
        invocationId: String, attachmentGeneration: Long, rawEventIds: List<String>, timeoutDuration: Duration,
        authorizer: DynamicEventAuthorizer, attachHandle: String,
    ): RegisterAcpWaitResult
    /** Cancel this attachment only; a disconnected caller can resume during the grace period. */
    public suspend fun cancelAwait(awaitId: AwaitId, ticket: AcpWaitTicket): Boolean
}
