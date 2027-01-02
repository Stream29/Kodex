package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpCallPin
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpWriteKind
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.isVisibleTo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** Cloud directory and stateless local ACP call/probe surface backed by the WS owner. */
public interface RemoteAcpBridgeTransport : AcpBridgeDirectory {
    public suspend fun probe(
        id: EnvironmentId,
        command: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long = MaxAcpLocalProbeTimeoutMillis,
    ): AcpLocalProbeOutcome

    public fun localCallClient(): AcpLocalCallClient
}

public interface AcpEnvironmentMount {
    public val acp: RemoteAcpBridgeTransport
    public val environments: List<EnvironmentDescriptor>
    public fun backendUrl(): String
}

internal fun EnvironmentDescriptor.acpDescriptor(): AcpEnvironmentDescriptor? {
    val resource = owner ?: return null
    if (resource == ResourceOwner.Platform || status == EnvironmentStatus.Revoked) return null
    return AcpEnvironmentDescriptor(
        environmentId.value, displayName, status == EnvironmentStatus.Online && connectionGeneration != null,
        resource, connectionGeneration?.value,
    )
}

internal fun AcpEnvironmentMount.canDispatch(environmentId: String): Boolean {
    val caller = currentUserOrNull() ?: return false
    val target = environments.firstOrNull { it.environmentId.value == environmentId }?.acpDescriptor() ?: return false
    return target.online && target.owner.isVisibleTo(caller)
}

/**
 * Dynamically delegates environment discovery, config projections, credential-free probes,
 * and stateless local ACP calls to the currently mounted hub without retaining process state.
 */
public class HubAcpEnvironmentBridgeProvider(
    private val currentMount: () -> AcpEnvironmentMount?,
    private val environments: Flow<List<EnvironmentDescriptor>> = emptyFlow(),
) : AcpEnvironmentBridgeProvider, AcpBridgeDirectory, AcpLocalCallClient {
    public override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
        currentMount()?.environments.orEmpty().mapNotNull { it.acpDescriptor() }

    public override fun observeEnvironments(): Flow<List<AcpEnvironmentDescriptor>> =
        environments.map { descriptors -> descriptors.mapNotNull { it.acpDescriptor() } }.distinctUntilChanged()

    public override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
        currentMount()?.environments?.firstOrNull { it.environmentId.value == environmentId }?.acpDescriptor()

    public override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        currentMount()?.acp?.hasLiveBridge(agentId, invocationId, envId, generation) == true

    public override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? = currentMount()?.acp?.currentLiveAttachment(agentId, invocationId, envId, generation)

    public override suspend fun publishAttachment(write: AcpProjectionWrite): Boolean =
        checkNotNull(currentMount()).acp.publishAttachment(write)

    public override fun observeProjection(agentId: AgentId, environmentId: String): Flow<AcpConfigProjection?> = flow {
        val directory = currentMount()?.acp
        if (directory == null) emit(null) else emitAll(directory.observeProjection(agentId, environmentId))
    }

    public override fun observeVersionedProjection(
        agentId: AgentId,
        environmentId: String,
    ): Flow<AcpVersionedConfigProjection?> = flow {
        val directory = currentMount()?.acp
        if (directory == null) emit(null) else emitAll(directory.observeVersionedProjection(agentId, environmentId))
    }

    public override suspend fun captureProcess(agentId: AgentId): AcpProcessRetirement? =
        currentMount()?.acp?.captureProcess(agentId)

    public override suspend fun probe(
        environmentId: String,
        command: String,
        args: List<String>,
        cwd: String?,
        timeoutMs: Long,
    ): AcpLocalProbeOutcome {
        require(command.isNotBlank()) { "ACP probe command must not be blank." }
        val mount = currentMount() ?: return AcpLocalProbeOutcome.Disconnected
        if (!mount.canDispatch(environmentId)) return AcpLocalProbeOutcome.Disconnected
        return mount.acp.probe(
            id = EnvironmentId(environmentId),
            command = command,
            args = args,
            cwd = cwd ?: "/tmp",
            timeoutMs = timeoutMs.coerceIn(1L, MaxAcpLocalProbeTimeoutMillis),
        )
    }

    private fun requireCallClient(): AcpLocalCallClient? = currentMount()?.acp?.localCallClient()

    public override suspend fun acquire(target: AcpLocalTarget, mode: AcpLocalAcquireMode): AcpLocalAcquireOutcome {
        val mount = currentMount() ?: return AcpLocalAcquireOutcome.Disconnected
        if (!mount.canDispatch(target.call.environmentId.value)) return AcpLocalAcquireOutcome.Disconnected
        return mount.acp.localCallClient().acquire(target, mode)
    }

    public override suspend fun stagePrompt(binding: AcpCallBinding, stageId: String, payloadBytes: ByteArray): AcpLocalStageOutcome {
        if (binding.call.pin.compactCommandId != null) {
            return AcpLocalStageOutcome.Rejected(
                stageId = stageId,
                stage = "purpose_mismatch",
                message = "Native /compact call must not stage prompt parts.",
                retryable = false,
            )
        }
        return requireCallClient()?.stagePrompt(binding, stageId, payloadBytes) ?: AcpLocalStageOutcome.Stale(stageId)
    }

    public override suspend fun abortStage(binding: AcpCallBinding, stageId: String) {
        requireCallClient()?.abortStage(binding, stageId)
    }

    public override suspend fun authorizePrompt(
        binding: AcpCallBinding,
        stageId: String,
        step: AcpWriteStep,
        writeTimeoutMs: Long,
    ): Boolean {
        if (stageId.isBlank() || step.kind == AcpWriteKind.Configure || !step.matchesPurpose(binding.call.pin)) {
            return false
        }
        if (writeTimeoutMs <= 0L) return false
        val boundedTimeoutMs = minOf(writeTimeoutMs, MaxAcpLocalOperationTimeoutMillis)
        return requireCallClient()?.authorizePrompt(binding, stageId, step, boundedTimeoutMs) == true
    }

    public override suspend fun cancelPrompt(
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
        allowCancellingPhase: Boolean,
    ): AcpLocalCancelStatus =
        requireCallClient()?.cancelPrompt(binding, cancelSeq, cancelUnfencedConfirmed, allowCancellingPhase)
            ?: AcpLocalCancelStatus.Stale

    public override suspend fun writeConfig(
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        step: AcpWriteStep,
        timeoutMs: Long,
    ): AcpLocalConfigOutcome {
        if (opId.isBlank() || configId.isBlank() || step.kind != AcpWriteKind.Configure || !step.matchesPurpose(binding.call.pin)) {
            return AcpLocalConfigOutcome.Rejected(
                stage = "invalid_step",
                message = "ACP config write step or target is invalid.",
                retryable = false,
            )
        }
        if (timeoutMs <= 0L) {
            return AcpLocalConfigOutcome.Rejected(
                stage = "timeout",
                message = "ACP config write deadline expired before forwarding.",
                retryable = false,
            )
        }
        val boundedTimeoutMs = minOf(timeoutMs, MaxAcpLocalOperationTimeoutMillis)
        return requireCallClient()?.writeConfig(binding, opId, configId, value, step, boundedTimeoutMs)
            ?: AcpLocalConfigOutcome.Disconnected
    }

    public override fun observeEventChunks(binding: AcpCallBinding): Flow<EnvironmentControlFrame.AcpLocalEventChunk> = flow {
        val client = requireCallClient() ?: return@flow
        emitAll(client.observeEventChunks(binding))
    }

    public override suspend fun ackEvents(binding: AcpCallBinding, ackedChunks: Long) {
        requireCallClient()?.ackEvents(binding, ackedChunks)
    }

    public override suspend fun release(call: AcpCallIdentity, attachmentGeneration: Long?, retireAfterUse: Boolean) {
        requireCallClient()?.release(call, attachmentGeneration, retireAfterUse)
    }

    public override suspend fun lookupLiveBinding(
        agentId: AgentId,
        envId: String,
        generation: Long,
        clientId: String,
        cwd: String,
        launchHash: String,
        externalSessionId: String?,
        pin: AcpCallPin,
    ): Pair<AcpCallIdentity, AcpCallBinding>? =
        requireCallClient()?.lookupLiveBinding(agentId, envId, generation, clientId, cwd, launchHash, externalSessionId, pin)

    public override suspend fun clearSettledCall(call: AcpCallIdentity): Boolean =
        requireCallClient()?.clearSettledCall(call) == true

    public override suspend fun hasLiveProcess(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        hasLiveBridge(agentId, invocationId, envId, generation)

    public override suspend fun captureRetirement(agentId: AgentId): AcpRetirement? =
        captureProcess(agentId)?.action

    public override suspend fun publishConfigProjection(
        binding: AcpCallBinding,
        launchHash: String,
        configRev: Long,
        options: List<AcpConfigOption>,
    ): Boolean = requireCallClient()?.publishConfigProjection(binding, launchHash, configRev, options) == true

    public override suspend fun reconcileWatchdogSettled(agentId: AgentId, expiredTurnLeaseId: String?): Boolean =
        requireCallClient()?.reconcileWatchdogSettled(agentId, expiredTurnLeaseId) == true

    public override suspend fun requestTermination(agentId: AgentId) {
        requireCallClient()?.requestTermination(agentId)
    }
}
