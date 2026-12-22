package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.ReconcileResult
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.Validation
import io.github.stream29.kodex.agentsession.AcpClientBinding
import io.github.stream29.kodex.agentsession.resolveAcpClientBinding
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val reconfigureLogger = KotlinLogging.logger {}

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
        acpOptions: AgentRunnerSettings.Acp? = null,
    ): Validation {
        var normalizedOptions = responsesOptions
        var normalizedAcpOptions = acpOptions
        val normalizedConfig = when (config) {
            is AgentProviderConfig.Acp -> {
                val client = when (
                    val binding = resolveAcpClientBinding(
                        config.clientConfigId,
                        cwd.environmentId,
                        findAcpClient(config.clientConfigId),
                    )
                ) {
                    is AcpClientBinding.Valid -> binding.config
                    is AcpClientBinding.Unknown ->
                        return Validation.Rejected(SwitchLlmRejection.AcpEnvironmentMismatch, binding.message)
                    is AcpClientBinding.EnvironmentMismatch ->
                        return Validation.Rejected(SwitchLlmRejection.AcpEnvironmentMismatch, binding.message)
                    AcpClientBinding.Unavailable ->
                        return Validation.Rejected(SwitchLlmRejection.AcpEnvironmentMismatch, AcpClientBinding.Unavailable.message)
                }
                val previousAcp = previous.runner as? AgentRunnerSettings.Acp
                val sameClient = previousAcp?.providerConfig?.clientConfigId == client.id
                val frozenDefaultModel = when {
                    "model" in config.configOverrides -> null
                    sameClient -> if (acpOptions != null) acpOptions.frozenDefaultModel else previousAcp.frozenDefaultModel
                    else -> client.defaults["model"]
                }
                normalizedAcpOptions = AgentRunnerSettings.Acp(
                    providerConfig = config,
                    lastKnownConfigOptions = acpOptions?.lastKnownConfigOptions
                        ?: previousAcp?.takeIf { sameClient }?.lastKnownConfigOptions.orEmpty(),
                    frozenDefaultModel = frozenDefaultModel,
                )
                config
            }
            is AgentProviderConfig.Gemini -> config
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
        // Directory validation may suspend across a catalog replacement. Check the exact binding last.
        suspend fun admit(target: AgentCwd, release: (() -> Unit)? = null): Validation {
            if (config is AgentProviderConfig.Gemini && resolveGemini(config) != config) {
                val detail = "Gemini provider '${config.providerId}' is unavailable or does not support " +
                    "model '${config.model.value}' with reasoning effort '${config.reasoningEffort?.wireName ?: "default"}'. " +
                    "Refresh the catalog or choose another configuration."
                return Validation.Rejected(
                    SwitchLlmRejection.Unsupported, detail, ProviderUnavailableException(config.providerId, detail),
                )
            }
            return Validation.Accepted(target, normalizedConfig, normalizedOptions, normalizedAcpOptions, release)
        }
        if (cwd == previous.cwd) return admit(cwd)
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
            return admit(cwd.copy(path = (validation as DirectoryValidationResult.Directory).path)) {
                lock.unlock()
            }.also { handoff = it is Validation.Accepted }
        } finally {
            if (!handoff) lock.unlock()
        }
    }
}

internal class CloudExecutionReconfigureHooks(
    private val validator: CloudExecutionTargetValidator,
    private val database: PostgresDatabase,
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
        continuation: Continuation?,
        explicit: ResponsesExplicitFields,
        responsesOptions: AgentRunnerSettings.Responses?,
        acpOptions: AgentRunnerSettings.Acp?,
    ): Validation = validator.validate(previous, targetCwd, targetConfig, explicit, responsesOptions, acpOptions)

    override suspend fun reconcileBeforeCommit(
        agentId: AgentId,
        previous: KodexAgentSettings,
        target: KodexAgentSettings,
        continuation: Continuation?,
        continuationReused: Boolean,
    ): ReconcileResult {
        if (!continuationReused) return ReconcileResult.Ready()
        val oldRunner = previous.runner as? AgentRunnerSettings.Acp ?: return ReconcileResult.Ready()
        val nextRunner = target.runner as? AgentRunnerSettings.Acp ?: return ReconcileResult.Ready()
        val old = oldRunner.providerConfig
        val next = nextRunner.providerConfig
        val cursor = continuation as? Continuation.Acp ?: return ReconcileResult.Ready()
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
            acpBridges.reconcileLiveConfigOptions(
                key,
                cursor.externalSessionId,
                next.configOverrides,
                nextRunner.frozenDefaultModel,
            )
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
                        previousFrozenDefaultModel = oldRunner.frozenDefaultModel,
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
        previousFrozenDefaultModel: String?,
        nextOverrides: Map<String, String>,
        commitOutcomeUnknown: Boolean,
    ) {
        if (!commitOutcomeUnknown && previousOverrides.keys.containsAll(nextOverrides.keys)) {
            try {
                acpBridges.reconcileLiveConfigOptions(
                    key,
                    externalSessionId,
                    previousOverrides,
                    previousFrozenDefaultModel,
                )
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Fall through to retiring only the affected exact attachment.
            }
        }
        acpBridges.retireLiveAttachmentIfMatches(key, externalSessionId)
    }

    private suspend fun revokeRetiredTerminalCredentialsBestEffort(agentId: AgentId) {
        try {
            val floor = database.suspendTransaction {
                AgentsTable.select(AgentsTable.terminalAuthFloor)
                    .where { AgentsTable.agentId eq agentId.value }
                    .singleOrNull()
                    ?.get(AgentsTable.terminalAuthFloor)
            } ?: return
            bridge.currentHub()?.agentCliRegistry?.revokeAgentTerminalsUpTo(agentId, floor)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reconfigureLogger.warn(failure) {
                "Failed to revoke retired terminal credentials for agent ${agentId.value}."
            }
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
                revokeRetiredTerminalCredentialsBestEffort(agentId)
                bridge.currentHub()?.retireAgentEnvironment(agentId, EnvironmentId(previous.cwd.environmentId))
            }
        } finally {
            if (previous.runner is AgentRunnerSettings.Acp && !continuationReused) acpBridges.closeAgent(agentId)
        }
    }

    override suspend fun onEnvironmentReverted(agentId: AgentId) {
        revokeRetiredTerminalCredentialsBestEffort(agentId)
    }
}
