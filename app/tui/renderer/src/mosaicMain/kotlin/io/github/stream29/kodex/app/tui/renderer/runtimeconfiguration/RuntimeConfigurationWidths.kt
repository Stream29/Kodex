package io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.tui.components.buttonWidth

internal fun runtimeConfigurationButtonWidths(
    configuration: RuntimeConfiguration,
): List<Int> = runtimeConfigurationButtonWidths(
    RuntimeConfigurationState(
        runner = RuntimeRunnerConfiguration.Responses(
            providerId = configuration.providerId,
            model = configuration.model,
            reasoning = configuration.reasoning,
            tier = configuration.tier,
        ),
    ),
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
            providerId = runner.providerConfig.providerId,
        ),
    )
    is AgentRunnerSettings.Acp -> runtimeConfigurationButtonWidths(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp(
                clientConfigId = runner.providerConfig.clientConfigId,
                configOverrides = runner.providerConfig.configOverrides,
                lastKnownConfigOptions = runner.lastKnownConfigOptions,
                frozenDefaultModel = runner.frozenDefaultModel,
            ),
        ),
    )
    is AgentRunnerSettings.Gemini -> runtimeConfigurationButtonWidths(RuntimeConfigurationState(
        runner = RuntimeRunnerConfiguration.Gemini(
            runner.providerConfig.providerId, runner.providerConfig.model, runner.providerConfig.reasoningEffort,
        ),
    ))
}

internal fun runtimeConfigurationButtonWidths(settings: NewSessionDraftSettings): List<Int> =
    when (val runner = settings.providerConfig) {
        is AgentProviderSelection.Responses -> runtimeConfigurationButtonWidths(RuntimeConfiguration(
            model = runner.model,
            reasoning = runner.reasoningEffort,
            tier = runner.serviceTier,
            providerId = runner.providerId,
        ))
        is AgentProviderConfig.Acp -> runtimeConfigurationButtonWidths(RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp(runner.clientConfigId, configOverrides = runner.configOverrides),
        ))
        is AgentProviderConfig.Gemini -> runtimeConfigurationButtonWidths(RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Gemini(runner.providerId, runner.model),
        ))
        null -> runtimeConfigurationButtonWidths(RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Unselected(settings.cwd?.environmentId.orEmpty()),
        ))
    }
