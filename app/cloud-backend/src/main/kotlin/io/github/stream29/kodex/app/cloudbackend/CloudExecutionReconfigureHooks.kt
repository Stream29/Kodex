package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AcpRetirementSource
import io.github.stream29.kodex.agentruntime.contract.RevalidatingDirectoryGuard
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentsession.AcpClientBinding
import io.github.stream29.kodex.agentsession.resolveAcpClientBinding
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.app.settings.contract.GeminiRowResult
import io.github.stream29.kodex.app.settings.contract.ResponsesRowResult
import io.github.stream29.kodex.app.settings.contract.admitGeminiRow
import io.github.stream29.kodex.app.settings.contract.admitResponsesRow
import io.github.stream29.kodex.openai.CatalogModelRow
import io.github.stream29.kodex.openai.EffectiveModelProjection
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.projectCatalogModelRow
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.llm.CatalogPairBasis
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

private val reconfigureLogger = KotlinLogging.logger {}

private fun CatalogModelRow.effectiveProjection(protocol: OpenAiResponsesProtocol?): EffectiveModelProjection =
    projection ?: projectCatalogModelRow(model, source, protocol, emptyList())

private data class ResponsesCatalogBasis(
    val target: ProviderExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
)

private data class GeminiCatalogBasis(
    val target: GeminiExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
)

internal fun cloudExecutionAdmission(
    bridge: CloudEnvironmentRuntimeBridge,
    providers: ProviderManager,
    findAcpClient: suspend (UserContext, String) -> AcpClientConfig?,
): ExecutionAdmission = ExecutionAdmission(
    resolveResponses = { providers.execution(currentUser()).resolveResponses(it) },
    resolveGemini = { providers.execution(currentUser()).resolveGemini(it) },
    acpDefaultModel = { id, environment ->
        fun reject(message: String): Nothing = throw RejectedControl(SwitchLlmRejection.AcpEnvironmentMismatch.name, message)
        when (val binding = resolveAcpClientBinding(id, environment, findAcpClient(currentUser(), id))) {
            is AcpClientBinding.Valid -> binding.config.defaults["model"]
            is AcpClientBinding.Unknown -> reject(binding.message)
            is AcpClientBinding.EnvironmentMismatch -> reject(binding.message)
            AcpClientBinding.Unavailable -> reject(AcpClientBinding.Unavailable.message)
        }
    },
    guardDirectory = bridge::guardDirectory,
    captureCatalogBasis = providers::captureCatalogBasis,
    captureCatalogPair = providers::captureCatalogPair,
)

private data class ResponsesCatalogPair(
    val basis: ResponsesCatalogBasis,
    val resolvedPrevious: LlmConfig.Responses?,
)

private suspend fun ProviderManager.captureCatalogPair(
    previous: KodexAgentSettings,
    target: KodexAgentSettings,
): CatalogPairBasis? = when (val runner = target.runner) {
    is AgentRunnerSettings.Responses -> {
        val config = when (val recorded = runner.providerConfig) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> throw ProviderUnavailableException(
                recorded.value.providerId,
                "Legacy Responses configuration must be resolved before capturing catalog basis.",
            )
        }
        val previousRecorded = (previous.runner as? AgentRunnerSettings.Responses)?.providerConfig
        suspend fun resolvePair(): ResponsesCatalogPair {
            val resolved = execution(currentUser()).resolveLlmExecutionTarget(config.providerId)?.takeIf {
                it.providerId == config.providerId &&
                    it.catalogIdentity != null &&
                    it.protocol != OpenAiResponsesProtocol.Unknown &&
                    config.matchesProtocol(it.protocol)
            } ?: throw ProviderUnavailableException(config.providerId)
            val row = resolved.catalogRow(config.model) ?: throw ProviderUnavailableException(
                config.providerId,
                "Model '${config.model.value}' is unavailable for provider '${config.providerId}'.",
            )
            when (admitResponsesRow(Recorded.Current(config), resolved.protocol, row, requireImage = false)) {
                is ResponsesRowResult.Admitted -> Unit
                is ResponsesRowResult.Rejected -> throw ProviderUnavailableException(
                    config.providerId,
                    "The selected model, reasoning effort, or service tier is unavailable for provider '${config.providerId}'.",
                )
            }
            val proj = row.effectiveProjection(resolved.protocol)
            val resolvedPrevious: LlmConfig.Responses? = when (previousRecorded) {
                is Recorded.Current -> previousRecorded.value.takeIf { it.providerId == config.providerId }
                is Recorded.Legacy -> {
                    val legacy = previousRecorded.value
                    if (legacy.providerId == config.providerId) {
                        resolved.catalogRow(legacy.model)?.let { legacyRow ->
                            (admitResponsesRow(previousRecorded, resolved.protocol, legacyRow, requireImage = false)
                                as? ResponsesRowResult.Admitted)?.config
                        }
                    } else {
                        null
                    }
                }
                null -> null
            }
            return ResponsesCatalogPair(
                basis = ResponsesCatalogBasis(
                    target = resolved,
                    rowSource = row.source,
                    effectiveWindow = proj.effectiveContextWindow,
                    threshold = proj.compactionThreshold,
                ),
                resolvedPrevious = resolvedPrevious,
            )
        }
        val expected = resolvePair()
        CatalogPairBasis(
            resolvedPrevious = expected.resolvedPrevious,
            revalidate = {
                val actual = resolvePair()
                if (actual.basis.target.providerId != expected.basis.target.providerId ||
                    actual.basis.target.catalogIdentity !== expected.basis.target.catalogIdentity ||
                    actual.basis.rowSource != expected.basis.rowSource ||
                    actual.basis.target.protocol != expected.basis.target.protocol ||
                    actual.basis.target.target != expected.basis.target.target ||
                    actual.basis.target.privateBindingGeneration != expected.basis.target.privateBindingGeneration ||
                    actual.basis.target.compactionMode != expected.basis.target.compactionMode ||
                    actual.basis.effectiveWindow != expected.basis.effectiveWindow ||
                    actual.basis.threshold != expected.basis.threshold ||
                    actual.resolvedPrevious != expected.resolvedPrevious
                ) {
                    throw ProviderUnavailableException(
                        config.providerId,
                        "Responses binding changed. Refresh the catalog or select another model.",
                    )
                }
            },
        )
    }
    is AgentRunnerSettings.Gemini -> captureCatalogBasis(target)?.let { revalidator ->
        CatalogPairBasis(resolvedPrevious = null, revalidate = revalidator)
    }
    is AgentRunnerSettings.Acp -> null
}

private suspend fun ProviderManager.captureCatalogBasis(settings: KodexAgentSettings): (suspend () -> Unit)? =
    when (val runner = settings.runner) {
        is AgentRunnerSettings.Responses -> {
            val config = when (val recorded = runner.providerConfig) {
                is Recorded.Current -> recorded.value
                is Recorded.Legacy -> throw ProviderUnavailableException(
                    recorded.value.providerId,
                    "Legacy Responses configuration must be resolved before capturing catalog basis.",
                )
            }
            suspend fun resolve(): ResponsesCatalogBasis {
                val resolved = execution(currentUser()).resolveLlmExecutionTarget(config.providerId)?.takeIf {
                    it.providerId == config.providerId &&
                        it.catalogIdentity != null &&
                        it.protocol != OpenAiResponsesProtocol.Unknown &&
                        config.matchesProtocol(it.protocol)
                } ?: throw ProviderUnavailableException(config.providerId)
                val row = resolved.catalogRow(config.model) ?: throw ProviderUnavailableException(
                    config.providerId,
                    "Model '${config.model.value}' is unavailable for provider '${config.providerId}'.",
                )
                when (admitResponsesRow(Recorded.Current(config), resolved.protocol, row, requireImage = false)) {
                    is ResponsesRowResult.Admitted -> Unit
                    is ResponsesRowResult.Rejected -> throw ProviderUnavailableException(
                        config.providerId,
                        "The selected model, reasoning effort, or service tier is unavailable for provider '${config.providerId}'.",
                    )
                }
                val proj = row.effectiveProjection(resolved.protocol)
                return ResponsesCatalogBasis(
                    target = resolved,
                    rowSource = row.source,
                    effectiveWindow = proj.effectiveContextWindow,
                    threshold = proj.compactionThreshold,
                )
            }
            val expected = resolve()
            suspend {
                val actual = resolve()
                if (actual.target.providerId != expected.target.providerId ||
                    actual.target.catalogIdentity !== expected.target.catalogIdentity ||
                    actual.rowSource != expected.rowSource ||
                    actual.target.protocol != expected.target.protocol ||
                    actual.target.target != expected.target.target ||
                    actual.target.privateBindingGeneration != expected.target.privateBindingGeneration ||
                    actual.target.compactionMode != expected.target.compactionMode ||
                    actual.effectiveWindow != expected.effectiveWindow ||
                    actual.threshold != expected.threshold
                ) {
                    throw ProviderUnavailableException(
                        config.providerId,
                        "Responses binding changed. Refresh the catalog or select another model.",
                    )
                }
            }
        }
        is AgentRunnerSettings.Gemini -> {
            val config = runner.providerConfig.value
            suspend fun resolve(): GeminiCatalogBasis {
                val resolved = execution(currentUser()).resolveGeminiExecutionTarget(config.providerId)?.takeIf {
                    it.providerId == config.providerId &&
                        it.apiKey.isNotBlank() &&
                        it.catalogIdentity != null
                } ?: throw ProviderUnavailableException(config.providerId)
                val row = resolved.catalogRow(config.model) ?: throw ProviderUnavailableException(
                    config.providerId,
                    "Gemini model unavailable. Refresh the catalog or select another model.",
                )
                when (admitGeminiRow(config, row)) {
                    is GeminiRowResult.Admitted -> Unit
                    is GeminiRowResult.Rejected -> throw ProviderUnavailableException(
                        config.providerId,
                        "Unsupported Gemini thinking level for this model.",
                    )
                }
                val proj = row.effectiveProjection(null)
                return GeminiCatalogBasis(
                    target = resolved,
                    rowSource = row.source,
                    effectiveWindow = proj.effectiveContextWindow,
                    threshold = proj.compactionThreshold,
                )
            }
            val expected = resolve()
            suspend {
                val actual = resolve()
                if (actual.target.providerId != expected.target.providerId ||
                    actual.target.catalogIdentity !== expected.target.catalogIdentity ||
                    actual.target.apiKey != expected.target.apiKey ||
                    actual.target.privateBindingGeneration != expected.target.privateBindingGeneration ||
                    actual.target.store != expected.target.store ||
                    actual.rowSource != expected.rowSource ||
                    actual.effectiveWindow != expected.effectiveWindow ||
                    actual.threshold != expected.threshold
                ) {
                    throw ProviderUnavailableException(
                        config.providerId,
                        "Gemini binding changed. Refresh the catalog or select another model.",
                    )
                }
            }
        }
        is AgentRunnerSettings.Acp -> null
    }

private fun LlmConfig.Responses.matchesProtocol(protocol: OpenAiResponsesProtocol): Boolean = when (this) {
    is LlmConfig.Codex -> protocol == OpenAiResponsesProtocol.ChatGptOAuth || protocol == OpenAiResponsesProtocol.CodexApi
    is LlmConfig.DeepSeek -> protocol == OpenAiResponsesProtocol.DeepSeekResponses
}

private suspend fun CloudEnvironmentRuntimeBridge.guardDirectory(
    previous: AgentCwd,
    target: AgentCwd,
): Pair<AgentCwd, () -> Unit> {
    val hub = currentHub()
        ?: throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, "No execution environment is connected.")
    val id = try {
        EnvironmentId(target.environmentId)
    } catch (_: IllegalArgumentException) {
        throw RejectedControl(SwitchLlmRejection.InvalidWorkspace.name, "Unknown target environment.")
    }
    val lock = hub.channel.admissionLockFor(id)
    lock.lock()
    var handoff = false
    try {
        val generation = hub.channel.activeGeneration(id)
            ?: throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, "Target environment is offline.")
        val crossEnvironment = target.environmentId != previous.environmentId
        val validation = EnvironmentFileSystem.validateDirectory(
            hub.channel, id.value, DirectoryQuery(target.path, if (crossEnvironment) "" else previous.path),
            requireAbsoluteOrHome = crossEnvironment,
            expectedGeneration = generation,
        )
        if (validation is DirectoryValidationResult.Failure) {
            val reason = when (validation.reason) {
                DirectoryQueryFailure.EnvironmentOffline, DirectoryQueryFailure.EnvironmentRevoked ->
                    SwitchLlmRejection.TargetUnavailable
                else -> SwitchLlmRejection.InvalidWorkspace
            }
            throw RejectedControl(reason.name, "Directory validation failed (${validation.reason}).")
        }
        val guard = object : RevalidatingDirectoryGuard {
            override fun invoke() = lock.unlock()
            override suspend fun revalidate() {
                if (currentHub() !== hub || !hub.channel.isCurrentDirectoryOwner(id, generation)) {
                    throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, "Target environment connection changed.")
                }
            }
        }
        guard.revalidate()
        val resolved = target.copy(path = (validation as DirectoryValidationResult.Directory).path)
        return (resolved to guard).also { handoff = true }
    } finally {
        if (!handoff) lock.unlock()
    }
}

internal class CloudExecutionReconfigureHooks(
    private val terminalAuthFloor: suspend (AgentId) -> Long?,
    private val bridge: CloudEnvironmentRuntimeBridge,
    acpBridges: AcpBridgeRegistry,
) : ExecutionReconfigureHooks, AcpRetirementSource by acpBridges {
    private suspend fun revokeRetiredTerminalCredentialsBestEffort(agentId: AgentId) {
        try {
            val floor = terminalAuthFloor(agentId) ?: return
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
        if (applied.cwd.environmentId != previous.cwd.environmentId) {
            revokeRetiredTerminalCredentialsBestEffort(agentId)
            val owner = bridge.currentDatabase()?.activeAgentOwner(agentId) ?: return
            withContext(userContextElement(owner)) {
                bridge.currentHub()?.retireAgentEnvironment(agentId, EnvironmentId(previous.cwd.environmentId))
            }
        }
    }

    override suspend fun onEnvironmentReverted(agentId: AgentId) {
        revokeRetiredTerminalCredentialsBestEffort(agentId)
    }
}
