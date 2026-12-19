package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.ReconcileResult
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.Validation
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException

/** Reads provider/environment bindings and validates a directory without mutating execution. */
internal class CloudExecutionTargetValidator(
    private val bridge: CloudEnvironmentRuntimeBridge,
    private val findAcpClient: suspend (String) -> AcpClientConfig?,
    val resolveResponses: suspend (AgentProviderConfig.Responses?, ResponsesPatch) -> AgentProviderConfig.Responses?,
    private val resolveGemini: suspend (AgentProviderConfig.Gemini) -> AgentProviderConfig.Gemini? = { null },
) {
    suspend fun validate(
        previous: KodexAgentSettings,
        cwd: AgentCwd,
        config: AgentProviderConfig,
        explicit: ResponsesExplicitFields = ResponsesExplicitFields(),
        responsesOptions: AgentRunnerSettings.Responses? = null,
    ): Validation {
        var normalizedOptions = responsesOptions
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
            is AgentProviderConfig.Gemini -> resolveGemini(config) ?: return Validation.Rejected(
                SwitchLlmRejection.Unsupported,
                "Gemini provider '${config.providerId}' is unavailable or does not support model '${config.model.value}'.",
            )
            is AgentProviderConfig.Responses -> {
                val old = previous.runner.providerConfig as? AgentProviderConfig.Responses
                val patch = ResponsesPatch(
                    providerId = config.providerId.takeIf { explicit.providerId || old == null },
                    model = config.model.takeIf { explicit.model },
                    reasoningEffort = config.reasoningEffort.takeIf { explicit.reasoningEffort },
                    serviceTier = config.serviceTier.takeIf { explicit.serviceTier },
                )
                val selected = resolveResponses(old, patch) ?: return Validation.Rejected(
                    SwitchLlmRejection.Unsupported,
                    "Provider '${config.providerId}' is unavailable or does not support the requested model, " +
                        "reasoning effort '${patch.reasoningEffort?.wireName ?: "default"}' or service tier.",
                )
                normalizedOptions = if (normalizedOptions != null) normalizedOptions.copy(providerConfig = selected)
                else if (old == null || old.providerId != selected.providerId || old.model != selected.model) {
                    AgentRunnerSettings.Responses(selected)
                } else null
                selected
            }
        }
        if (cwd == previous.cwd) return Validation.Accepted(cwd, normalizedConfig, normalizedOptions)
        val hub = bridge.currentHub()
            ?: return Validation.Rejected(SwitchLlmRejection.TargetUnavailable, "No execution environment is connected.")
        val id = try {
            EnvironmentId(cwd.environmentId)
        } catch (_: IllegalArgumentException) {
            return Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "Unknown target environment.")
        }
        val lock = hub.channel.admissionLockFor(id)
        lock.lock()
        var handoff = false
        try {
            val generation = hub.activeGeneration(id)
            val crossEnvironment = cwd.environmentId != previous.cwd.environmentId
            val validation = EnvironmentFileSystem.validateDirectory(
                hub.channel, id.value, DirectoryQuery(cwd.path, if (crossEnvironment) "" else previous.cwd.path),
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
                hub.channel.inventory.list().none { it.environmentId == id && it.status == EnvironmentStatus.Online }
            ) {
                return Validation.Rejected(SwitchLlmRejection.TargetUnavailable, "Target environment connection changed.")
            }
            return Validation.Accepted(
                cwd.copy(path = (validation as DirectoryValidationResult.Directory).path),
                normalizedConfig, normalizedOptions, releaseGuard = { lock.unlock() },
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
    override suspend fun resolveResponsesEntry(patch: ResponsesPatch): AgentProviderConfig.Responses? =
        validator.resolveResponses(null, patch)

    override suspend fun validateAndNormalize(
        agentId: AgentId,
        previous: KodexAgentSettings,
        targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig,
        continuation: ContinuationCursor?,
        explicit: ResponsesExplicitFields,
        responsesOptions: AgentRunnerSettings.Responses?,
    ): Validation = validator.validate(previous, targetCwd, targetConfig, explicit, responsesOptions)

    override suspend fun reconcileBeforeCommit(
        agentId: AgentId,
        previous: KodexAgentSettings,
        target: KodexAgentSettings,
        continuation: ContinuationCursor?,
        continuationReused: Boolean,
    ): ReconcileResult {
        if (!continuationReused) return ReconcileResult.Ready()
        val old = previous.runner.providerConfig as? AgentProviderConfig.Acp ?: return ReconcileResult.Ready()
        val next = target.runner.providerConfig as? AgentProviderConfig.Acp ?: return ReconcileResult.Ready()
        val cursor = continuation as? ContinuationCursor.Acp ?: return ReconcileResult.Ready()
        if (old.clientConfigId != next.clientConfigId ||
            previous.cwd != target.cwd ||
            cursor.clientConfigId != next.clientConfigId ||
            cursor.cwd != target.cwd ||
            old.configOverrides == next.configOverrides
        ) {
            return ReconcileResult.Ready()
        }
        val key = AcpBridgeKey(agentId, target.cwd, next.clientConfigId)
        val reconciled = try {
            acpBridges.reconcileLiveConfigOptions(key, cursor.externalSessionId, next.configOverrides)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return ReconcileResult.Rejected(
                SwitchLlmRejection.TargetUnavailable,
                "Could not reconcile live ACP options: ${failure.businessDiagnostic()}",
            )
        }
        return ReconcileResult.Ready(
            onCommitFailed = if (reconciled != null) {
                { commitOutcomeUnknown ->
                    compensateLiveAcpOptions(
                        key = key,
                        externalSessionId = cursor.externalSessionId,
                        previousOverrides = old.configOverrides,
                        nextOverrides = next.configOverrides,
                        commitOutcomeUnknown = commitOutcomeUnknown,
                    )
                }
            } else {
                null
            },
        )
    }

    private suspend fun compensateLiveAcpOptions(
        key: AcpBridgeKey,
        externalSessionId: String,
        previousOverrides: Map<String, String>,
        nextOverrides: Map<String, String>,
        commitOutcomeUnknown: Boolean,
    ) {
        if (!commitOutcomeUnknown && previousOverrides.keys.containsAll(nextOverrides.keys)) {
            try {
                acpBridges.reconcileLiveConfigOptions(key, externalSessionId, previousOverrides)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Fall through to retiring only the affected exact attachment.
            }
        }
        acpBridges.retireLiveAttachmentIfMatches(key, externalSessionId)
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
