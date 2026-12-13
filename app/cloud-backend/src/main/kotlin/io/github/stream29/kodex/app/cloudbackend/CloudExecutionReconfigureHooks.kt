package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.Validation
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException

/** Reads provider/environment bindings and validates a directory without mutating execution. */
internal class CloudExecutionTargetValidator(
    private val bridge: CloudEnvironmentRuntimeBridge,
    private val findAcpClient: suspend (String) -> AcpClientConfig?,
    private val providerAvailable: suspend (String) -> Boolean,
) {
    suspend fun validate(previous: KodexAgentSettings, cwd: AgentCwd, config: AgentProviderConfig): Validation {
        val normalizedConfig = when (config) {
            is AgentProviderConfig.Acp -> {
                // The RPC module's binding helper is internal; enforce the same profile/host invariant here.
                val client = findAcpClient(config.clientConfigId)
                if (client == null || client.environmentId != cwd.environmentId) {
                    return Validation.Rejected(SwitchLlmRejection.AcpEnvironmentMismatch,
                        "ACP client '${config.clientConfigId}' is missing or is not bound to the target environment.")
                }
                val previousClient = (previous.runner.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId
                if (previousClient == client.id) config else config.copy(configOverrides = client.defaults + config.configOverrides)
            }
            is AgentProviderConfig.Responses -> {
                if (!providerAvailable(config.providerId)) {
                    return Validation.Rejected(SwitchLlmRejection.TargetUnavailable,
                        "Responses provider '${config.providerId}' is unavailable.")
                }
                if (config.reasoningEffort !is ReasoningEffort.Known) {
                    return Validation.Rejected(SwitchLlmRejection.Unsupported,
                        "Reasoning effort '${config.reasoningEffort.wireName}' is not supported for Responses execution.")
                }
                config
            }
        }
        if (cwd == previous.cwd) return Validation.Accepted(cwd, normalizedConfig)
        val hub = bridge.currentHub()
            ?: return Validation.Rejected(SwitchLlmRejection.TargetUnavailable, "No execution environment is connected.")
        val id = try {
            EnvironmentId(cwd.environmentId)
        } catch (_: IllegalArgumentException) {
            return Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "Unknown target environment.")
        }
        val lock = hub.admissionLockFor(id)
        lock.lock()
        var handoff = false
        try {
            val generation = hub.activeGeneration(id)
            val crossEnvironment = cwd.environmentId != previous.cwd.environmentId
            val validation = bridge.validateDirectory(
                hub, id.value, DirectoryQuery(cwd.path, if (crossEnvironment) "" else previous.cwd.path),
                requireAbsoluteOrHome = crossEnvironment,
            )
            if (validation is DirectoryValidationResult.Failure) {
                val reason = when (validation.reason) {
                    DirectoryQueryFailure.EnvironmentOffline, DirectoryQueryFailure.EnvironmentRevoked ->
                        SwitchLlmRejection.TargetUnavailable
                    else -> SwitchLlmRejection.InvalidWorkspace
                }
                return Validation.Rejected(reason, "Directory validation failed (${validation.reason}).")
            }
            if (bridge.currentHub() !== hub || generation == null || hub.activeGeneration(id) != generation ||
                hub.listEnvironments().none { it.environmentId == id && it.status == EnvironmentStatus.Online }
            ) {
                return Validation.Rejected(SwitchLlmRejection.TargetUnavailable, "Target environment connection changed.")
            }
            return Validation.Accepted(
                cwd.copy(path = (validation as DirectoryValidationResult.Directory).path),
                normalizedConfig, releaseGuard = { lock.unlock() },
            ).also { handoff = true }
        } finally {
            if (!handoff) lock.unlock()
        }
    }
}

internal class CloudExecutionReconfigureHooks(
    private val validator: CloudExecutionTargetValidator,
    private val bridge: CloudEnvironmentRuntimeBridge,
    private val acpBridges: DefaultAcpBridgeRegistry,
) : ExecutionReconfigureHooks {
    override suspend fun validateAndNormalize(
        agentId: AgentId,
        previous: KodexAgentSettings,
        targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig,
        continuation: ContinuationCursor?,
    ): Validation {
        val accepted = when (val result = validator.validate(previous, targetCwd, targetConfig)) {
            is Validation.Rejected -> return result
            is Validation.Accepted -> result
        }
        var handoff = false
        try {
            val old = previous.runner.providerConfig as? AgentProviderConfig.Acp
            val next = accepted.normalizedConfig as? AgentProviderConfig.Acp
            val cursor = continuation as? ContinuationCursor.Acp
            if (next != null && old?.clientConfigId == next.clientConfigId && previous.cwd == accepted.normalizedCwd &&
                cursor?.clientConfigId == next.clientConfigId && cursor.cwd == accepted.normalizedCwd &&
                old.configOverrides != next.configOverrides
            ) {
                acpBridges.reconcileLiveConfigOptions(
                    AcpBridgeKey(agentId, accepted.normalizedCwd, next.clientConfigId),
                    cursor.externalSessionId, next.configOverrides,
                )
            }
            handoff = true
            return accepted
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return Validation.Rejected(SwitchLlmRejection.TargetUnavailable,
                "Could not reconcile live ACP options: ${failure.businessDiagnostic()}")
        } finally {
            if (!handoff) accepted.releaseGuard?.invoke()
        }
    }

    override suspend fun onReconfigured(
        agentId: AgentId,
        previous: KodexAgentSettings,
        applied: KodexAgentSettings,
        continuationReused: Boolean,
    ) {
        try {
            if (applied.cwd.environmentId != previous.cwd.environmentId) {
                bridge.currentHub()?.retireAgentEnvironment(agentId, EnvironmentId(previous.cwd.environmentId))
            }
        } finally {
            if (previous.runner is AgentRunnerSettings.Acp && !continuationReused) acpBridges.closeAgent(agentId)
        }
    }
}
