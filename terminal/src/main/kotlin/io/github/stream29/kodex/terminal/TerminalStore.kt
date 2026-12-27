@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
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
    ) : TerminalOutputPullOutcome

    public data object NotRetained : TerminalOutputPullOutcome
    public data class OffsetOutOfRange(public val totalByteCount: ULong) : TerminalOutputPullOutcome
    public data object Busy : TerminalOutputPullOutcome
    public data object Unavailable : TerminalOutputPullOutcome
    public data object InvalidCursor : TerminalOutputPullOutcome
}

/** Read-only port injected into [TerminalStore] to pull slices on demand from the owning Daemon. */
public fun interface TerminalOutputPullPort {
    public suspend fun pull(
        environmentId: EnvironmentId,
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
        offset: ULong,
        limit: UInt,
        observedTotal: ULong?,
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

public sealed interface TerminalReadResult {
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
    public data class Accepted(public val acceptedOffset: ULong, public val leaseSeconds: Long) : TerminalHttpReportResult
    public data class Conflict(public val expectedOffset: ULong) : TerminalHttpReportResult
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
        ref: EnvironmentTerminalRef,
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
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): TerminalTicketFreezeOutcome

    public suspend fun createPendingRunning(
        ref: EnvironmentTerminalRef = EnvironmentTerminalRef.random(),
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
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        dispatchTicket: String? = null,
    ): Unit

    public suspend fun acceptMetadataReport(
        callerEnvironmentId: EnvironmentId,
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalHttpReportResult

    /** @throws TerminalRejected.Local if the registration is missing or no longer visible. */
    public suspend fun markKilled(ref: EnvironmentTerminalRef): Boolean

    /** Owner-bound cleanup after reconfiguration, never a user-facing bulk kill. */
    public suspend fun retireAgentTerminals(
        agentId: AgentId,
        environmentId: EnvironmentId,
        dispatchKill: suspend (EnvironmentTerminalRef) -> Unit,
    ): Unit

    /**
     * Refreshes `updatedAt` while the terminal is still in the `running` state so callers
     * inspecting `terminal details.updatedAt` can observe EOF activity.
     *
     * Does not extend storage TTL and does not enforce stdin-closed rejection; subsequent writes
     * are authoritatively rejected with `SHELL_STDIN_CLOSED` by the Daemon.
     */
    public suspend fun markStdinClosed(ref: EnvironmentTerminalRef): Boolean

    public suspend fun isTerminalRunning(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
    ): Boolean

    public suspend fun disableExitNotification(ref: EnvironmentTerminalRef): Unit

    /**
     * Recheck a previously admitted registration after a wait, even if its Redis lease expired.
     * @throws TerminalRejected.Local if the environment or associated Agent is no longer visible.
     */
    public suspend fun requireAccess(summary: EnvironmentTerminalSummary): Unit

    /** User reads (including list and output flows) require both environment and associated Agent access. */
    public suspend fun get(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary?

    public suspend fun getRecord(ref: EnvironmentTerminalRef): TerminalRecord?

    public suspend fun getDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails?

    public suspend fun list(environmentId: EnvironmentId? = null, agentId: AgentId? = null): List<EnvironmentTerminalSummary>

    public fun observeList(environmentId: EnvironmentId? = null, agentId: AgentId? = null): Flow<List<EnvironmentTerminalSummary>>

    public suspend fun readOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): TerminalReadResult

    /**
     * Opens a follow stream, reusing the first slice as preflight when supported by the store.
     * Implementations backed by remote pull avoid issuing a duplicate preflight fetch.
     */
    public suspend fun openFollowOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> {
        readOutput(ref, offset, 0u).requireChunk()
        return followOutput(ref, offset)
    }

    public fun followOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>

    public fun observe(ref: EnvironmentTerminalRef): Flow<EnvironmentTerminalSummary?>
}
