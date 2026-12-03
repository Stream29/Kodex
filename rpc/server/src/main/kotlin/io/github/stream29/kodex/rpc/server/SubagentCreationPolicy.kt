package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path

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

internal suspend fun resolveSpawnDirectory(value: String, mustBeAbsolute: Boolean = true): String? {
    if (value.isBlank() || '\u0000' in value) return null
    return try {
        val path = when {
            value == "~" -> userHomeDirectory() ?: return null
            value.startsWith("~/") || value.startsWith("~\\") -> {
                val home = userHomeDirectory() ?: return null
                Path(home, value.substring(2))
            }
            else -> {
                val raw = Path(value)
                if (mustBeAbsolute && !raw.isAbsolute) return null
                raw
            }
        }
        val resolved = SystemCoroutineFileSystem.resolve(path)
        resolved.takeIf { SystemCoroutineFileSystem.metadataOrNull(it)?.isDirectory == true }?.toString()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
