@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlinx.coroutines.flow.Flow

/**
 * Optional per-request credential verifier attached by streaming callers (such as `/api/cli`)
 * so pull-on-demand reads re-verify the live credential before each request and before delivery.
 */
public class TerminalCallerVerifier(
    public val verify: suspend () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<TerminalCallerVerifier>
}

/** Result returned by a single bounded pull from the Daemon's in-memory output registry. */
public sealed interface TerminalOutputPullOutcome {
    public data class Chunk(
        public val slice: StdoutSlice,
        public val sealed: Boolean,
        public val sealIncomplete: Boolean,
        public val generation: ConnectionGeneration,
    ) : TerminalOutputPullOutcome

    public data object NotRetained : TerminalOutputPullOutcome
    public data class OffsetOutOfRange(public val totalByteCount: ULong) : TerminalOutputPullOutcome
    public data object Busy : TerminalOutputPullOutcome
    /** Non-retryable unavailability for this pull slice (missing owner/relay, lost owner, invalid reply, or expired budget). */
    public data object Unavailable : TerminalOutputPullOutcome
    /** Retryable unavailability (transport failure or generation switch with live owner) eligible for one retry within the slice budget. */
    public data object RetryableUnavailable : TerminalOutputPullOutcome
    public data object InvalidCursor : TerminalOutputPullOutcome
}

/** Read-only port injected into [TerminalStore] to pull slices on demand from the owning Daemon. */
public fun interface TerminalOutputPullPort {
    /** Executes a single read-only pull attempt bounded by the caller's monotonic slice [deadline]. */
    public suspend fun pull(
        environmentId: EnvironmentId,
        ref: ScriptRunRef,
        dispatchTicket: String,
        offset: ULong,
        limit: UInt,
        observedTotal: ULong?,
        deadline: TimeMark,
    ): TerminalOutputPullOutcome
}

public data class TerminalRecord(
    public val summary: EnvironmentTerminalSummary,
    public val totalByteCount: ULong,
    public val retainedStartOffset: ULong,
    public val updatedAt: Instant,
    public val storageExpireAt: Instant,
) {
    public fun toDetails(): EnvironmentTerminalDetails = EnvironmentTerminalDetails(
        ref = summary.ref,
        environmentId = summary.environmentId,
        environmentName = summary.environmentName,
        agentId = summary.agentId,
        name = summary.name,
        command = summary.command,
        cwd = summary.cwd,
        shell = summary.shell,
        lifecycle = summary.lifecycle,
        createdAt = summary.createdAt,
        updatedAt = updatedAt,
        totalByteCount = totalByteCount,
        retainedStartOffset = retainedStartOffset,
        hardDeadlineAt = summary.hardDeadlineAt,
        exitedEventId = summary.exitedEventId,
        countsSampled = true,
    )
}

/** Failure reason reported alongside a verified [TerminalRecord] when no slice could be delivered. */
public enum class TerminalOutputReadFailure {
    NotFound,
    NotRetained,
    Busy,
    Unavailable,
    InvalidCursor,
    Closed,
}

/** Result of an immediate command snapshot read for spawn wait settlement. */
public sealed interface TerminalOutputSnapshot

/** No-slice snapshot failure carrying the verified registration authorized at read time. */
public data class TerminalOutputReadFailed(
    public val record: TerminalRecord,
    public val reason: TerminalOutputReadFailure,
) : TerminalOutputSnapshot

public sealed interface TerminalReadResult : TerminalOutputSnapshot {
    public data object NotFound : TerminalReadResult
    public data object NotRetained : TerminalReadResult
    public data class OffsetOutOfRange(public val totalByteCount: ULong) : TerminalReadResult
    public data class Chunk(
        public val record: TerminalRecord,
        public val slice: StdoutSlice,
        public val incomplete: Boolean = false,
    ) : TerminalReadResult
}

public fun TerminalReadResult.requireChunk(): TerminalReadResult.Chunk = when (this) {
    TerminalReadResult.NotFound -> throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
    TerminalReadResult.NotRetained -> throw TerminalRejected.Local(TerminalReason.OUTPUT_NOT_RETAINED)
    is TerminalReadResult.OffsetOutOfRange -> throw TerminalRejected.Local(TerminalReason.OFFSET_OUT_OF_RANGE)
    is TerminalReadResult.Chunk -> if (incomplete) {
        throw TerminalRejected.Local(TerminalReason.OUTPUT_INCOMPLETE, "Terminal output ended incompletely.")
    } else {
        this
    }
}

public sealed interface TerminalHttpReportResult {
    public data object Accepted : TerminalHttpReportResult
    public data object Conflict : TerminalHttpReportResult
    public data object Forbidden : TerminalHttpReportResult
    public data object Gone : TerminalHttpReportResult
}

public enum class TerminalTicketFreezeOutcome {
    /** Absent, legacy reserved, or already frozen with the same ticket; 24h freeze tombstone is active. */
    Frozen,
    /** Same ticket already won dispatch claim (`dispatching`); Redis left untouched. */
    Dispatching,
    /** Same ticket already reached `terminated` pending outbox ACK; Redis payload/outbox preserved. */
    TerminatedPendingAck,
    /** Different ticket owns the provenance or freeze tombstone; Redis left untouched. */
    ForeignTicket,
}

public interface TerminalStore {
    public fun environmentName(id: String): String

    /** Returns the current time from the same clock authority used for terminal lease and deadline checks. */
    public suspend fun currentTime(): Instant = Clock.System.now()

    /**
     * Atomically claims an absent dispatch ticket directly into `dispatching` (version 2)
     * and initializes running metadata, rolling lease, optional hard deadline, and directory indexes.
     * A winning claim must bind the exit event to the original environment before returning;
     * if that fails, roll back the undispatched ticket and propagate the failure.
     *
     * Returns non-null only when this call wins the first claim; returns `null` if frozen, expired,
     * already claimed/terminated, or owned by another ticket.
     */
    public suspend fun claimDispatchTicket(
        ref: ScriptRunRef,
        dispatchTicket: String,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        rootAgentId: AgentId? = null,
        notifyOnExit: Boolean = true,
        name: String = "",
        command: String,
        cwd: String,
        shell: String? = null,
        ttlSeconds: Long? = null,
        prepareDeadlineEpochMs: Long? = null,
    ): EnvironmentTerminalSummary?

    public suspend fun freezePreparingTicket(
        ref: ScriptRunRef,
        dispatchTicket: String,
    ): TerminalTicketFreezeOutcome

    public suspend fun createPendingRunning(
        ref: ScriptRunRef = ScriptRunRef.random(),
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        name: String = "",
        command: String,
        cwd: String,
        shell: String? = null,
        ttlSeconds: Long? = null,
        notifyOnExit: Boolean = true,
    ): EnvironmentTerminalSummary

    public suspend fun rollbackSpawn(
        ref: ScriptRunRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        dispatchTicket: String? = null,
    ): Unit

    public suspend fun acceptMetadataReport(
        callerEnvironmentId: EnvironmentId,
        ref: ScriptRunRef,
        dispatchTicket: String,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalHttpReportResult

    /** @throws TerminalRejected.Local if the registration is missing or no longer visible. */
    public suspend fun markKilled(ref: ScriptRunRef): Boolean

    /** Owner-bound cleanup after reconfiguration, never a user-facing bulk kill. */
    public suspend fun retireAgentTerminals(
        agentId: AgentId,
        environmentId: EnvironmentId,
        dispatchKill: suspend (ScriptRunRef) -> Unit,
    ): Unit

    /**
     * Refreshes `updatedAt` while the terminal is still in the `running` state so callers
     * inspecting `terminal details.updatedAt` can observe EOF activity.
     *
     * Does not extend storage TTL and does not enforce stdin-closed rejection; subsequent writes
     * are authoritatively rejected with `SHELL_STDIN_CLOSED` by the Daemon.
     */
    public suspend fun markStdinClosed(ref: ScriptRunRef): Boolean

    public suspend fun isTerminalRunning(
        ref: ScriptRunRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
    ): Boolean

    public suspend fun disableExitNotification(ref: ScriptRunRef): Unit

    /**
     * Recheck a previously admitted registration after a wait, even if its Redis lease expired.
     * @throws TerminalRejected.Local if the environment or associated Agent is no longer visible.
     */
    public suspend fun requireAccess(summary: EnvironmentTerminalSummary): Unit

    /** User reads (including list and output flows) require both environment and associated Agent access. */
    public suspend fun get(ref: ScriptRunRef): EnvironmentTerminalSummary?

    public suspend fun getRecord(ref: ScriptRunRef): TerminalRecord?

    public suspend fun getDetails(ref: ScriptRunRef): EnvironmentTerminalDetails?

    public suspend fun list(environmentId: EnvironmentId? = null, agentId: AgentId? = null): List<EnvironmentTerminalSummary>

    public fun observeList(environmentId: EnvironmentId? = null, agentId: AgentId? = null): Flow<List<EnvironmentTerminalSummary>>

    public suspend fun readOutput(ref: ScriptRunRef, offset: ULong, limit: UInt): TerminalReadResult

    /**
     * Reads an immediate command snapshot at offset 0 for spawn wait settlement.
     *
     * Defaults to a single [readOutput] call, translating only that legacy path's
     * `SHELL_NOT_REGISTERED` rejection into [TerminalReadResult.NotFound]. Overriding
     * implementations must propagate `SHELL_NOT_REGISTERED` authorization denials unchanged.
     */
    public suspend fun readOutputSnapshot(ref: ScriptRunRef): TerminalOutputSnapshot = try {
        readOutput(ref, 0uL, UInt.MAX_VALUE)
    } catch (rejected: TerminalRejected.Local) {
        if (rejected.reason == TerminalReason.SHELL_NOT_REGISTERED) {
            TerminalReadResult.NotFound
        } else {
            throw rejected
        }
    }

    /**
     * Opens a follow stream, reusing the first slice as preflight when supported by the store.
     * Implementations backed by remote pull avoid issuing a duplicate preflight fetch.
     */
    public suspend fun openFollowOutput(ref: ScriptRunRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> {
        readOutput(ref, offset, 0u).requireChunk()
        return followOutput(ref, offset)
    }

    public fun followOutput(ref: ScriptRunRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>

    public fun observe(ref: ScriptRunRef): Flow<EnvironmentTerminalSummary?>
}
