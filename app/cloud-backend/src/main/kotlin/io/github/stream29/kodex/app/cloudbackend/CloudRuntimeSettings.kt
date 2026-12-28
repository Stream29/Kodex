package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentsession.CreationDefaultRunner
import io.github.stream29.kodex.agentsession.CreationDefaultWorkspace
import io.github.stream29.kodex.agentsession.CreationDefaults
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.effective
import io.github.stream29.kodex.rpc.models.effectiveContextDirs
import io.github.stream29.kodex.rpc.models.resolve

internal data class CloudContextSources(
    val settings: AgentContextSourceSettings,
    val customRoots: List<AgentCwd>,
)

internal fun SharedSettingsSnapshot.contextSources(): CloudContextSources {
    val settings = effective
    return CloudContextSources(
        settings = AgentContextSourceSettings(
            agentsHomeEnabled = settings.environmentAgentsHome.selectedValue == true,
            gitRootEnabled = settings.gitRoot.selectedValue == true,
            // Never flatten cross-environment AgentCwd roots into bare paths shared across daemons.
            customSources = emptyList(),
        ),
        customRoots = effectiveContextDirs,
    )
}

internal suspend fun BoundSharedResources.newSessionSettings(
    resolveCatalog: suspend (String) -> ProviderCatalogEntry?,
): CreationDefaults {
    val workspace: CreationDefaultWorkspace = when (val bound = defaultWorkspace) {
        BoundSetting.Unset -> CreationDefaultWorkspace.Unset
        is BoundSetting.MissingOrIncompatible -> CreationDefaultWorkspace.Unavailable
        is BoundSetting.Resolved -> CreationDefaultWorkspace.Available(bound.value)
    }
    val runner: CreationDefaultRunner = when (val bound = defaultRunner) {
        BoundSetting.Unset -> CreationDefaultRunner.Unset
        is BoundSetting.MissingOrIncompatible -> CreationDefaultRunner.Unavailable(bound.ref.unavailableReason())
        is BoundSetting.Resolved -> when (val recorded = bound.value) {
            is Recorded.Current -> CreationDefaultRunner.Available(recorded.value)
            is Recorded.Legacy -> resolveLegacyDefaultRunner(recorded.value, resolveCatalog)
        }
    }
    return CreationDefaults(workspace, runner)
}

private fun RecordedRunnerSetting.unavailableReason(): SessionSpawnRejection = when (this) {
    is Recorded.Current -> when (value) {
        is LlmConfig.Acp -> SessionSpawnRejection.InvalidConfiguration
        is LlmConfig.Structured -> SessionSpawnRejection.ProviderUnavailable
    }
    is Recorded.Legacy ->
        if (value.reasoningEffort == SettingChoice.Unset || value.serviceTier == SettingChoice.Unset) {
            SessionSpawnRejection.InvalidConfiguration
        } else {
            SessionSpawnRejection.ProviderUnavailable
        }
}

private suspend fun resolveLegacyDefaultRunner(
    legacy: LegacyRunnerRef,
    resolveCatalog: suspend (String) -> ProviderCatalogEntry?,
): CreationDefaultRunner {
    if (legacy.reasoningEffort == SettingChoice.Unset || legacy.serviceTier == SettingChoice.Unset) {
        return CreationDefaultRunner.Unavailable(SessionSpawnRejection.InvalidConfiguration)
    }
    val entry = resolveCatalog(legacy.providerId)
        ?.takeIf { it.provider.id == legacy.providerId && it.isLlmCatalogConnected }
        ?: return CreationDefaultRunner.Unavailable(SessionSpawnRejection.ProviderUnavailable)
    return legacy.resolve(entry)
        ?.let(CreationDefaultRunner::Available)
        ?: CreationDefaultRunner.Unavailable(SessionSpawnRejection.InvalidConfiguration)
}
