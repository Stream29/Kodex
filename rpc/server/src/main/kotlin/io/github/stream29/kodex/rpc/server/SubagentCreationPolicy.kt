package io.github.stream29.kodex.rpc.server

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
    modelOverride: OpenAiModelId?,
    effortOverride: ReasoningEffort?,
    directoryOverride: String?,
    models: () -> List<ModelInfo>,
    resolveDirectory: suspend (value: String, mustBeAbsolute: Boolean) -> String?,
): SubagentCreationDecision {
    if (parent.subagentCreationMode == SubagentCreationMode.Reject) {
        return SubagentCreationDecision.Rejected.CreationRejected
    }
    val rawTarget = directoryOverride ?: parent.cwd
    val mustBeAbsolute = directoryOverride != null
    val cwd = resolveDirectory(rawTarget, mustBeAbsolute)
        ?: return SubagentCreationDecision.Rejected.InvalidDirectory
    val model = modelOverride ?: parent.model
    val effort = effortOverride ?: parent.reasoning.effort
    if (!supportsSpawnConfiguration(models(), model, modelOverride != null, effort, parent.serviceTier)) {
        return SubagentCreationDecision.Rejected.InvalidConfiguration
    }
    return SubagentCreationDecision.Allowed(KodexAgentSettings(
        model = model,
        reasoning = Reasoning(effort = effort),
        serviceTier = parent.serviceTier,
        requestUserInputMode = parent.requestUserInputMode,
        cwd = cwd,
    ))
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
