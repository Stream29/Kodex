package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection

internal sealed interface SubagentCreationDecision {
    data class Allowed(val settings: KodexAgentSettings) : SubagentCreationDecision

    enum class Rejected : SubagentCreationDecision {
        CreationRejected,
        InvalidDirectory,
        InvalidConfiguration,
    }
}

/** Decides from one captured parent settings snapshot using an authoritative host directory resolver. */
internal suspend fun decideSubagentCreation(
    parent: KodexAgentSettings,
    environmentId: String,
    modelOverride: OpenAiModelId?,
    effortOverride: ReasoningEffort?,
    directoryOverride: String?,
    providerIdOverride: String? = null,
    acpClientConfigIdOverride: String? = null,
    acpConfigOverrides: Map<String, String> = emptyMap(),
    defaultProviderId: suspend () -> String? = { null },
    hasLlmProvider: suspend (String) -> Boolean = { true },
    resolveAcpClientConfig: suspend (String) -> AcpClientConfig? = { null },
    models: (providerId: String?) -> List<ModelInfo>,
    resolveDirectory: suspend (value: String, mustBeAbsolute: Boolean) -> String?,
): SubagentCreationDecision {
    if (parent.subagentCreationMode == SubagentCreationMode.Reject) {
        return SubagentCreationDecision.Rejected.CreationRejected
    }
    if (providerIdOverride != null && acpClientConfigIdOverride != null) {
        return SubagentCreationDecision.Rejected.InvalidConfiguration
    }
    val rawTarget = directoryOverride ?: parent.cwd
    val mustBeAbsolute = directoryOverride != null
    val cwd = resolveDirectory(rawTarget, mustBeAbsolute)
        ?: return SubagentCreationDecision.Rejected.InvalidDirectory

    val runner: AgentRunnerSettings = when {
        acpClientConfigIdOverride != null -> {
            val config = resolveAcpClientConfig(acpClientConfigIdOverride)
                ?: return SubagentCreationDecision.Rejected.InvalidConfiguration
            if (config.environmentId != environmentId) {
                return SubagentCreationDecision.Rejected.InvalidConfiguration
            }
            AgentRunnerSettings.Acp(
                clientConfigId = config.id,
                configOverrides = config.defaults + acpConfigOverrides,
            )
        }

        providerIdOverride != null || modelOverride != null || effortOverride != null || parent.runner is AgentRunnerSettings.Responses -> {
            val parentResponses = parent.runner as? AgentRunnerSettings.Responses
            val resolvedProviderId = providerIdOverride
                ?: parentResponses?.providerId
                ?: defaultProviderId()
            if (providerIdOverride != null && !hasLlmProvider(providerIdOverride)) {
                return SubagentCreationDecision.Rejected.InvalidConfiguration
            }
            val model = modelOverride ?: parentResponses?.model ?: OpenAiModelId("gpt-5.4")
            val effort = effortOverride ?: parentResponses?.reasoning?.effort ?: ReasoningEffort.Medium
            val tier = parentResponses?.serviceTier ?: ServiceTier.Default
            if (!supportsSpawnConfiguration(models(resolvedProviderId), model, modelOverride != null, effort, tier)) {
                return SubagentCreationDecision.Rejected.InvalidConfiguration
            }
            AgentRunnerSettings.Responses(
                providerId = resolvedProviderId,
                model = model,
                reasoning = Reasoning(effort = effort),
                serviceTier = tier,
            )
        }

        parent.runner is AgentRunnerSettings.Acp -> {
            val parentAcp = parent.runner as AgentRunnerSettings.Acp
            val config = resolveAcpClientConfig(parentAcp.clientConfigId)
                ?: return SubagentCreationDecision.Rejected.InvalidConfiguration
            if (config.environmentId != environmentId) {
                return SubagentCreationDecision.Rejected.InvalidConfiguration
            }
            AgentRunnerSettings.Acp(
                clientConfigId = parentAcp.clientConfigId,
                configOverrides = parentAcp.configOverrides + acpConfigOverrides,
            )
        }

        else -> return SubagentCreationDecision.Rejected.InvalidConfiguration
    }

    return SubagentCreationDecision.Allowed(
        KodexAgentSettings(
            environmentId = environmentId,
            cwd = cwd,
            requestUserInputMode = parent.requestUserInputMode,
            runner = runner,
        ),
    )
}

internal fun supportsSpawnConfiguration(
    catalog: List<ModelInfo>,
    model: OpenAiModelId,
    explicitModel: Boolean,
    effort: ReasoningEffort,
    tier: ServiceTier,
): Boolean {
    val info = catalog.firstOrNull { it.slug == model }
    if (info == null) return !explicitModel || catalog.isEmpty()
    return (info.supportedReasoningLevels.isEmpty() || info.supportedReasoningLevels.any { it.effort == effort }) &&
        tier in info.availableServiceTiers()
}

internal suspend fun requireValidatedDirectory(
    environmentId: String,
    path: String,
    base: String = "",
    invalid: (String) -> IllegalArgumentException = ::IllegalArgumentException,
    validate: suspend (DirectoryQuery) -> DirectoryValidationResult?,
): String = when (val result = validate(DirectoryQuery(path, base, environmentId))) {
    is DirectoryValidationResult.Directory -> result.path
    else -> {
        val reason = (result as? DirectoryValidationResult.Failure)?.reason ?: DirectoryQueryFailure.EnvironmentOffline
        throw invalid("Cannot use working directory '$path' on environment '$environmentId': $reason.")
    }
}

internal fun DirectoryQueryFailure.toSpawnRejection(): SessionSpawnRejection = when (this) {
    DirectoryQueryFailure.EnvironmentRequired -> SessionSpawnRejection.EnvironmentRequired
    DirectoryQueryFailure.UnknownEnvironment -> SessionSpawnRejection.UnknownEnvironment
    DirectoryQueryFailure.EnvironmentOffline -> SessionSpawnRejection.EnvironmentOffline
    DirectoryQueryFailure.EnvironmentRevoked -> SessionSpawnRejection.EnvironmentRevoked
    else -> SessionSpawnRejection.InvalidDirectory
}
