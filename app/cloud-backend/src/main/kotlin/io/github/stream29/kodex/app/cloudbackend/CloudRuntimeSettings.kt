package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentsession.CreationDefaults
import io.github.stream29.kodex.agentsession.CreationRunner
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.effective
import io.github.stream29.kodex.rpc.models.effectiveContextDirs

internal fun SharedSettingsSnapshot.contextSources(): AgentContextSourceSettings {
    val settings = effective
    return AgentContextSourceSettings(
        agentsHomeEnabled = settings.environmentAgentsHome.selectedValue == true,
        gitRootEnabled = settings.gitRoot.selectedValue == true,
        customSources = effectiveContextDirs.map { AgentContextCustomSource(it) },
    )
}

internal fun BoundSharedResources.newSessionSettings(): CreationDefaults {
    val environmentId = (defaultEnvironment as? BoundSetting.Resolved)?.value
    val selected = when (val runner = (defaultRunner as? BoundSetting.Resolved)?.value) {
        is SharedRunnerDefault.Acp -> CreationRunner.Selected(AgentProviderConfig.Acp(runner.clientConfigId, runner.opts))
        is SharedRunnerDefault.Responses -> CreationRunner.SharedResponses.fromBound(defaultRunner)
        null -> null
    }
    return CreationDefaults(environmentId, selected ?: CreationRunner.Selected(KodexNewSessionSettings().providerConfig))
}
