package io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.tui.components.buttonWidth

internal fun runtimeConfigurationButtonWidths(
    controls: List<RuntimeMenuControl>,
): List<Int> = controls.map { control ->
    buttonWidth(control.triggerLabel)
}

internal fun runtimeConfigurationButtonWidths(
    state: RuntimeConfigurationState,
): List<Int> = runtimeConfigurationButtonWidths(projectRuntimeMenuControls(state))

internal fun runtimeConfigurationButtonWidths(
    settings: KodexAgentSettings,
): List<Int> = when (val runner = settings.runner) {
    is AgentRunnerSettings.Responses -> runtimeConfigurationButtonWidths(
        RuntimeConfigurationState(
            runner = when (val recorded = runner.providerConfig) {
                is Recorded.Current -> RuntimeRunnerConfiguration.Responses(config = recorded.value)
                is Recorded.Legacy -> RuntimeRunnerConfiguration.LegacyResponses(legacy = recorded.value)
            },
        ),
    )
    is AgentRunnerSettings.Acp -> runtimeConfigurationButtonWidths(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Acp(
                config = runner.providerConfig.value,
                lastKnownConfigOptions = runner.lastKnownConfigOptions,
                frozenDefaultModel = runner.frozenDefaultModel,
            ),
        ),
    )
    is AgentRunnerSettings.Gemini -> runtimeConfigurationButtonWidths(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Gemini(config = runner.providerConfig.value),
        ),
    )
}

internal fun runtimeConfigurationButtonWidths(settings: NewSessionDraftSettings): List<Int> =
    when (val runner = settings.providerConfig) {
        is LlmConfig.Responses -> runtimeConfigurationButtonWidths(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Responses(config = runner),
            ),
        )
        is LlmConfig.Acp -> runtimeConfigurationButtonWidths(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Acp(config = runner),
            ),
        )
        is LlmConfig.Gemini -> runtimeConfigurationButtonWidths(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Gemini(config = runner),
            ),
        )
        null -> runtimeConfigurationButtonWidths(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Unselected(settings.cwd?.environmentId.orEmpty()),
            ),
        )
    }
