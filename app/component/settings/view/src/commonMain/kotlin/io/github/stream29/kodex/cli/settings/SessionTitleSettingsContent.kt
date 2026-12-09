package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiColumn

@Composable
public actual fun SessionTitleSettingsContent(
    viewModel: SessionTitleSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    key(viewModel) {
        UiColumn {
            renderer.Section(title = "Title generation") {
                renderer.Toggle(
                    label = "Automatic session title",
                    checked = state.enabled,
                    onChange = viewModel::setEnabled,
                    enabled = true,
                    supportingText = null,
                )
                val selectedProviderId = state.providerId
                val providerChoices = buildList {
                    add(UiChoiceOption("", "Default (auto)"))
                    state.providerOptions.forEach { provider ->
                        add(UiChoiceOption(provider.id, provider.choiceLabel()))
                    }
                    if (selectedProviderId != null && state.selectedProviderUnavailable) {
                        add(UiChoiceOption(selectedProviderId, "Unavailable ($selectedProviderId)"))
                    }
                }
                renderer.Choice(
                    fieldKey = TitleChoiceField.Provider.name,
                    label = "Title provider",
                    options = providerChoices,
                    selectedKey = selectedProviderId.orEmpty(),
                    onSelect = { selected ->
                        viewModel.setProviderId(selected.takeIf(String::isNotBlank))
                    },
                    enabled = state.enabled,
                    supportingText = when {
                        !state.enabled -> "Available when automatic session titles are enabled."
                        state.selectedProviderUnavailable -> "Selected provider is unavailable. Choose another provider."
                        else -> "Provider used to generate automatic session titles."
                    },
                )
                renderer.Choice(
                    fieldKey = TitleChoiceField.Model.name,
                    label = "Title model",
                    options = state.modelOptions.map { UiChoiceOption(it.value, it.value) },
                    selectedKey = state.effectiveModel.value,
                    onSelect = { selected ->
                        state.modelOptions.firstOrNull { it.value == selected }?.let(viewModel::setModel)
                    },
                    enabled = state.enabled,
                    supportingText = if (state.enabled) {
                        null
                    } else {
                        "Available when automatic session titles are enabled."
                    },
                )
                renderer.Choice(
                    fieldKey = TitleChoiceField.Reasoning.name,
                    label = "Title reasoning",
                    options = state.reasoningOptions.map { UiChoiceOption(it.wireName, it.wireName) },
                    selectedKey = state.reasoningEffort.wireName,
                    onSelect = { selected ->
                        state.reasoningOptions.firstOrNull { it.wireName == selected }?.let(viewModel::setReasoningEffort)
                    },
                    enabled = state.enabled,
                    supportingText = "Reasoning effort used to generate automatic session titles.",
                )
            }
        }
    }
}
