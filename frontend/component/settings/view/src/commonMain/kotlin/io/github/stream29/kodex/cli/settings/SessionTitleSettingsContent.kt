package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.runtimeconfiguration.modelPickerLabels
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn

private const val TitleAutoBindKey: String = "auto"
private const val TitleDisabledKey: String = "disabled"
private const val TitleProviderKeyPrefix: String = "provider:"

@Composable
public actual fun SessionTitleSettingsContent(
    viewModel: SessionTitleSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    DisposableEffect(viewModel) { onDispose(viewModel::cancelPending) }
    key(viewModel) {
        UiColumn {
            renderer.Section(title = "Title generation") {
                val staged = state.pendingResponses
                val labels = modelPickerLabels(
                    state.modelOptions.associate { it.value to (state.modelLabels[it] ?: it.value) },
                    renderer::choiceTriggerText,
                )
                val stagedLabel = staged?.model?.let { labels[it.value] ?: state.modelLabels[it] ?: it.value }
                if (staged != null) {
                    val bannerText = if (staged.model == null) {
                        "Unapplied title provider change: choose a title model to apply."
                    } else {
                        "Unapplied title model ($stagedLabel): choose a reasoning effort to apply."
                    }
                    renderer.StagingBanner(bannerText) {
                        renderer.Action(
                            label = "Cancel",
                            onClick = viewModel::cancelPending,
                            enabled = !state.closed,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                }
                val selectedProviderId = staged?.providerId ?: state.providerId
                val autoBindActive = state.providerId == null && state.autoBindFirstResponses
                val selectedProviderKey = when {
                    selectedProviderId != null -> "$TitleProviderKeyPrefix$selectedProviderId"
                    autoBindActive -> TitleAutoBindKey
                    else -> TitleDisabledKey
                }
                val providerChoices = buildList {
                    if (autoBindActive) {
                        add(UiChoiceOption(TitleAutoBindKey, "Auto-select on first connect"))
                    }
                    add(UiChoiceOption(TitleDisabledKey, "Disabled"))
                    state.providerOptions.forEach { provider ->
                        add(UiChoiceOption("$TitleProviderKeyPrefix${provider.id}", provider.choiceLabel()))
                    }
                    if (selectedProviderId != null && state.selectedProviderUnavailable) {
                        add(
                            UiChoiceOption(
                                "$TitleProviderKeyPrefix$selectedProviderId",
                                "Unavailable ($selectedProviderId)",
                                enabled = false,
                            ),
                        )
                    }
                }
                renderer.Choice(
                    fieldKey = TitleChoiceField.Provider.name,
                    label = "Title provider",
                    options = providerChoices,
                    selectedKey = selectedProviderKey,
                    onSelect = { selected ->
                        when {
                            selected == TitleAutoBindKey -> viewModel.cancelPending()
                            selected == TitleDisabledKey -> viewModel.setProviderId(null)
                            selected.startsWith(TitleProviderKeyPrefix) ->
                                viewModel.setProviderId(selected.removePrefix(TitleProviderKeyPrefix))
                        }
                    },
                    enabled = true,
                    supportingText = when {
                        state.selectedProviderUnavailable ->
                            "The selected provider is unavailable. Choose another provider or disable title generation."
                        selectedProviderId == null && autoBindActive ->
                            "Off until the first newly connected Responses LLM provider loads its remote catalog. Choose Disabled to turn off auto-selection, or select a provider manually."
                        else ->
                            "Applies to all sessions, whether they use Responses or ACP."
                    },
                )
                val disabledByProvider = selectedProviderId == null
                val displayedModel = if (staged != null) staged.model else state.effectiveModel
                renderer.Choice(
                    fieldKey = TitleChoiceField.Model.name,
                    label = "Title model",
                    options = state.modelOptions.map { UiChoiceOption(it.value, labels.getValue(it.value)) },
                    selectedKey = displayedModel?.value ?: "Choose model",
                    onSelect = { selected ->
                        state.modelOptions.firstOrNull { it.value == selected }?.let(viewModel::setModel)
                    },
                    enabled = !disabledByProvider && state.modelOptions.isNotEmpty(),
                    supportingText = when {
                        disabledByProvider -> if (autoBindActive) {
                            "Will be selected automatically on first connect, or select a title provider above."
                        } else {
                            "Select a title provider above to choose a title model."
                        }
                        state.selectedProviderUnavailable -> "Unavailable until a valid title provider is selected."
                        state.modelOptions.isEmpty() ->
                            state.catalogDiagnostic ?: "No supported models are available for the selected title provider."
                        displayedModel != null && displayedModel !in state.modelOptions ->
                            "Model unavailable. Refresh in Providers or choose another model."
                        displayedModel != null && displayedModel in state.configuredModelIds ->
                            state.configuredModelHint
                        else -> null
                    },
                )
                val displayedEffort = if (staged != null) staged.reasoningEffort else state.reasoningEffort
                renderer.Choice(
                    fieldKey = TitleChoiceField.Reasoning.name,
                    label = "Title reasoning",
                    options = state.reasoningOptions.map { UiChoiceOption(it.wireName, it.wireName) },
                    selectedKey = when {
                        staged != null && staged.model == null -> "Choose model first"
                        displayedEffort != null -> displayedEffort.wireName
                        else -> "Choose effort"
                    },
                    onSelect = { selected ->
                        state.reasoningOptions.firstOrNull { it.wireName == selected }?.let(viewModel::setReasoningEffort)
                    },
                    enabled = !disabledByProvider && displayedModel != null && state.reasoningOptions.isNotEmpty(),
                    supportingText = when {
                        disabledByProvider -> "Select a title provider above to configure title reasoning effort."
                        state.selectedProviderUnavailable -> "Unavailable until a valid title provider is selected."
                        staged != null && staged.model == null -> "Choose a title model above first."
                        staged != null && staged.reasoningEffort == null && state.reasoningOptions.isNotEmpty() ->
                            "Choose a reasoning effort to apply the title model."
                        displayedEffort != null && displayedModel != null && displayedModel in state.modelOptions &&
                            displayedEffort !in state.reasoningOptions ->
                            "Reasoning effort unavailable. Choose another effort or model."
                        else -> "Reasoning effort used to generate automatic session titles."
                    },
                )
            }
        }
    }
}
