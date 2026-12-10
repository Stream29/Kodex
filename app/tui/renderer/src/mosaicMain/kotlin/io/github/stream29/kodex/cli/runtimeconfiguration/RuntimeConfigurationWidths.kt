package io.github.stream29.kodex.cli.runtimeconfiguration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.cli.components.buttonWidth

internal fun runtimeConfigurationButtonWidths(
    configuration: RuntimeConfiguration,
): List<Int> = listOf(
    buttonWidth(
        runtimeConfigurationLabel(
            model = configuration.model,
            reasoning = configuration.reasoning,
            tier = configuration.tier,
        ),
    ),
    buttonWidth(runtimeRequestUserInputModeLabel(configuration.requestUserInputMode)),
)

internal fun runtimeConfigurationButtonWidths(
    state: RuntimeConfigurationState,
): List<Int> = projectRuntimeMenuControls(state).map { control ->
    buttonWidth(control.triggerLabel)
}

internal fun runtimeConfigurationButtonWidths(
    settings: KodexAgentSettings,
): List<Int> = when (val runner = settings.runner) {
    is AgentRunnerSettings.Responses -> runtimeConfigurationButtonWidths(
        RuntimeConfiguration(
            model = runner.providerConfig.model,
            reasoning = runner.reasoning.effort,
            tier = runner.providerConfig.serviceTier,
            requestUserInputMode = settings.requestUserInputMode,
            providerId = runner.providerConfig.providerId,
        ),
    )
    is AgentRunnerSettings.Acp -> emptyList()
}

internal fun runtimeConfigurationButtonWidths(settings: NewSessionDraftSettings): List<Int> =
    when (val runner = settings.providerConfig) {
        is AgentProviderSelection.Responses -> runtimeConfigurationButtonWidths(RuntimeConfiguration(
            model = runner.model,
            reasoning = runner.reasoningEffort,
            tier = runner.serviceTier,
            requestUserInputMode = settings.requestUserInputMode,
            providerId = runner.providerId,
        ))
        else -> emptyList()
    }
