@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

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
    )
}

public sealed interface TerminalReadResult {
    public data object NotFound : TerminalReadResult
    public data object NotRetained : TerminalReadResult
    public data class OffsetOutOfRange(public val totalByteCount: ULong) : TerminalReadResult
    public data class Chunk(public val record: TerminalRecord, public val slice: StdoutSlice) : TerminalReadResult
}

public fun TerminalReadResult.requireChunk(): TerminalReadResult.Chunk = when (this) {
    TerminalReadResult.NotFound -> rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
    TerminalReadResult.NotRetained -> rejectBusiness(BusinessErrorCode.OUTPUT_NOT_RETAINED)
    is TerminalReadResult.OffsetOutOfRange -> rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
    is TerminalReadResult.Chunk -> this
}

public sealed interface TerminalHttpReportResult {
    public data class Accepted(public val acceptedOffset: ULong, public val leaseSeconds: Long) : TerminalHttpReportResult
    public data class Conflict(public val expectedOffset: ULong) : TerminalHttpReportResult
    public data object Forbidden : TerminalHttpReportResult
    public data object Gone : TerminalHttpReportResult
}

@Serializable
public data class TerminalOutboxEvent(
    public val ref: EnvironmentTerminalRef,
    public val dispatchTicket: String,
    public val version: Long,
    public val environmentId: String = "",
    public val ownerAgentId: Int? = null,
    public val rootAgentId: Int? = null,
    public val notifyOnExit: Boolean = false,
    public val name: String = "",
    public val command: String = "",
    public val status: StableTerminalExitedEvent.Status,
    public val exitCode: Int? = null,
)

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

    public suspend fun acceptHttpReport(
        ref: EnvironmentTerminalRef,
        callerEnvironmentId: EnvironmentId,
        offset: ULong,
        deltaBytes: ByteArray,
        exitCode: Int?,
    ): TerminalHttpReportResult

    public suspend fun markKilled(ref: EnvironmentTerminalRef): Boolean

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

    public suspend fun get(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary?

    public suspend fun getRecord(ref: EnvironmentTerminalRef): TerminalRecord?

    public suspend fun getDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails?

    public suspend fun list(environmentId: EnvironmentId? = null, agentId: AgentId? = null): List<EnvironmentTerminalSummary>

    public fun observeList(environmentId: EnvironmentId? = null, agentId: AgentId? = null): Flow<List<EnvironmentTerminalSummary>>

    public suspend fun readOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): TerminalReadResult

    public fun followOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>

    public fun observe(ref: EnvironmentTerminalRef): Flow<EnvironmentTerminalSummary?>
}
