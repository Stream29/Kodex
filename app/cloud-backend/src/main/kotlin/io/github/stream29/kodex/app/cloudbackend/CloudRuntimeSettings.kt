package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot

internal fun SharedSettingsSnapshot.contextSources(): AgentContextSourceSettings = AgentContextSourceSettings(
    agentsHomeEnabled = effective.environmentAgentsHome.selectedValue == true,
    gitRootEnabled = effective.gitRoot.selectedValue == true,
    customSources = effectiveContextDirs.map { AgentContextCustomSource(it) },
)

internal fun BoundSharedResources.newSessionSettings(): KodexNewSessionSettings {
    val environmentId = (defaultEnvironment as? BoundSetting.Resolved)?.value
    val selected = when (val runner = (defaultRunner as? BoundSetting.Resolved)?.value) {
        is SharedRunnerDefault.Acp -> AgentProviderConfig.Acp(runner.clientConfigId, runner.opts)
        is SharedRunnerDefault.Responses -> if (runner.reasoningEffort == SettingChoice.Unset || runner.serviceTier == SettingChoice.Unset) {
            null
        } else AgentProviderSelection.Responses(
            runner.providerId, runner.model, runner.reasoningEffort.selectedValue ?: ReasoningEffort.Medium,
            runner.serviceTier.selectedValue ?: ServiceTier.Default,
        )
        null -> null
    }
    return if (selected == null) KodexNewSessionSettings(environmentId) else KodexNewSessionSettings(environmentId, selected)
}
