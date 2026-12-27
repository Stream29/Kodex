package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpPromptCommit
import io.github.stream29.kodex.acp.contract.AcpPromptCommitIntent
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalByteAssembler
import io.github.stream29.kodex.env.protocol.AcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.MaxAcpLocalEventBytes
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.decodeAcpLocalCallEvent
import kotlinx.coroutines.flow.Flow

/**
 * Stateless per-call client port for Daemon-hosted ACP execution.
 * Workers hold only the active call; process ownership and stdio stay on the Daemon.
 */
public interface AcpLocalCallClient {
    public suspend fun acquire(target: AcpLocalTarget, mode: AcpLocalAcquireMode): AcpLocalAcquireOutcome
    public suspend fun stagePrompt(binding: AcpCallBinding, stageId: String, payloadBytes: ByteArray): AcpLocalStageOutcome
    public suspend fun abortStage(binding: AcpCallBinding, stageId: String)
    public suspend fun recordCommitIntent(binding: AcpCallBinding, intent: AcpPromptCommitIntent): Boolean
    public suspend fun recordCommitted(binding: AcpCallBinding, commit: AcpPromptCommit): Boolean
    public suspend fun authorizePrompt(
        binding: AcpCallBinding,
        stageId: String,
        commit: AcpPromptCommit,
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
        isCompact: Boolean = false,
    ): Boolean

    public suspend fun cancelPrompt(
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
        allowCancellingPhase: Boolean = false,
    ): AcpLocalCancelStatus

    public suspend fun writeConfig(
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        timeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpLocalConfigOutcome

    /** Streams ordered chunks for one call. Same-replica uses memory; cross-replica uses a bounded Redis stream. */
    public fun observeEventChunks(binding: AcpCallBinding): Flow<EnvironmentControlFrame.AcpLocalEventChunk>

    /** Advances cumulative chunk credit monotonically. Transport ack never implies PG commit. */
    public suspend fun ackEvents(binding: AcpCallBinding, ackedChunks: Long)

    public suspend fun release(call: AcpCallIdentity, attachmentGeneration: Long? = null, retireAfterUse: Boolean = false)
    public suspend fun lookupLiveBinding(
        agentId: AgentId,
        envId: String,
        generation: Long,
        clientId: String,
        cwd: String,
        launchHash: String,
        externalSessionId: String?,
    ): Pair<AcpCallIdentity, AcpCallBinding>? = null
    public suspend fun clearSettledCall(call: AcpCallIdentity): Boolean
    public suspend fun reconcileWatchdogSettled(agentId: AgentId, expiredTurnLeaseId: String?): Boolean = false
    public suspend fun publishConfigProjection(
        binding: AcpCallBinding,
        launchHash: String,
        configRev: Long,
        options: List<AcpConfigOption>,
    ): Boolean = false
    public suspend fun requestTermination(agentId: AgentId) {
        captureRetirement(agentId)?.retire()
    }
    public suspend fun probe(
        environmentId: String,
        command: String,
        args: List<String>,
        cwd: String?,
        timeoutMs: Long,
    ): AcpLocalProbeOutcome = AcpLocalProbeOutcome.Disconnected
    public suspend fun hasLiveProcess(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean
    public suspend fun captureRetirement(agentId: AgentId): AcpRetirement?
}

/**
 * Single-consumer assembler for one call's ordered [EnvironmentControlFrame.AcpLocalEventChunk] stream.
 *
 * Returns chunk credit via [onChunkConsumed] immediately after accepting each contiguous chunk
 * without waiting for whole-event assembly. Deduplicates repeated `chunkSeq`, treats any gap or
 * malformed frame as [AcpLocalCallEvent.Interrupted], and enforces drain through the terminal event.
 */
public class AcpLocalCallEventAssembler(
    private val expectedBinding: AcpCallBinding,
    private val onChunkConsumed: suspend (Long) -> Unit,
) {
    private val bytesAssembler = AcpLocalByteAssembler(MaxAcpLocalEventBytes)
    private var lastChunkSeq: Long = 0L
    private var currentEventSeq: Long = 0L
    private var currentEventTerminal: Boolean = false
    private var terminalSeen: Boolean = false
    private var broken: Boolean = false

    public val isTerminalSeen: Boolean get() = terminalSeen
    public val isBroken: Boolean get() = broken
    public val lastAcceptedChunkSeq: Long get() = lastChunkSeq

    /**
     * Accepts one chunk and returns zero or one decoded event.
     * Credit is acknowledged per contiguous chunk even while a multi-chunk event is still incomplete.
     */
    public suspend fun accept(chunk: EnvironmentControlFrame.AcpLocalEventChunk): AcpLocalCallEvent? {
        if (broken || terminalSeen) return null
        if (chunk.call != expectedBinding.call || chunk.attachmentGeneration != expectedBinding.attachmentGeneration) {
            return fail("ACP event chunk identity mismatch for call '${expectedBinding.call.callId.value}'.")
        }
        if (chunk.chunkSeq <= lastChunkSeq) {
            // Duplicate replay: re-confirm cumulative progress without re-emitting business events.
            onChunkConsumed(lastChunkSeq)
            return null
        }
        if (chunk.chunkSeq != lastChunkSeq + 1L) {
            return fail("ACP event chunk gap: expected ${lastChunkSeq + 1L}, got ${chunk.chunkSeq}.")
        }
        if (!bytesAssembler.inProgress) {
            if (chunk.eventSeq != currentEventSeq + 1L) {
                return fail("ACP event sequence gap: expected ${currentEventSeq + 1L}, got ${chunk.eventSeq}.")
            }
            currentEventSeq = chunk.eventSeq
            currentEventTerminal = chunk.terminal
        } else if (chunk.eventSeq != currentEventSeq || chunk.terminal != currentEventTerminal) {
            return fail("ACP event chunk header changed mid-event at eventSeq=$currentEventSeq.")
        }
        val assembled = try {
            bytesAssembler.accept(chunk.chunkOffset, chunk.totalBytes, chunk.isLastChunk, chunk.payloadBase64)
        } catch (invalid: IllegalArgumentException) {
            return fail("Invalid ACP event chunk at chunkSeq=${chunk.chunkSeq}: ${invalid.message ?: "malformed"}")
        }
        lastChunkSeq = chunk.chunkSeq
        // Returning credit immediately for this chunk decouples flow control from 32 MiB assembly.
        onChunkConsumed(lastChunkSeq)
        if (assembled == null) return null
        val decoded = try {
            decodeAcpLocalCallEvent(assembled)
        } catch (invalid: IllegalArgumentException) {
            return fail("Failed to decode ACP local call event at eventSeq=$currentEventSeq.")
        }
        if (decoded.isTerminal != currentEventTerminal) {
            return fail("ACP event terminal flag mismatch at eventSeq=$currentEventSeq.")
        }
        if (decoded.isTerminal) {
            terminalSeen = true
        }
        return decoded
    }

    /** Verifies stream EOF only after a terminal event has been drained without gaps. */
    public fun finishStream(): AcpLocalCallEvent.Interrupted? = when {
        terminalSeen || broken -> null
        else -> fail("ACP event stream ended before terminal event (lastChunkSeq=$lastChunkSeq).")
    }

    public fun reset() {
        bytesAssembler.reset()
    }

    private fun fail(message: String): AcpLocalCallEvent.Interrupted {
        broken = true
        bytesAssembler.reset()
        return AcpLocalCallEvent.Interrupted(message, wireSendEntered = true)
    }
}
