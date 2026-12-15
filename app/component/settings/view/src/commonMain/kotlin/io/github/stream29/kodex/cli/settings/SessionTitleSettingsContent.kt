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
                val staged = state.pendingResponses
                val selectedProviderId = staged?.providerId ?: state.providerId
                val providerChoices = buildList {
                    add(UiChoiceOption("", "Disabled"))
                    state.providerOptions.forEach { provider ->
                        add(UiChoiceOption(provider.id, provider.choiceLabel()))
                    }
                    if (selectedProviderId != null && state.selectedProviderUnavailable) {
                        add(UiChoiceOption(selectedProviderId, "Unavailable ($selectedProviderId)", enabled = false))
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
                    enabled = true,
                    supportingText = if (state.selectedProviderUnavailable) {
                        "The selected provider is unavailable. Choose another provider or disable title generation."
                    } else {
                        "Applies to all sessions, whether they use Responses or ACP."
                    },
                )
                renderer.Choice(
                    fieldKey = TitleChoiceField.Model.name,
                    label = "Title model",
                    options = state.modelOptions.map { UiChoiceOption(it.value, it.value) },
                    selectedKey = (staged?.model ?: state.effectiveModel).value,
                    onSelect = { selected ->
                        state.modelOptions.firstOrNull { it.value == selected }?.let(viewModel::setModel)
                    },
                    enabled = state.modelOptions.isNotEmpty(),
                    supportingText = null,
                )
                renderer.Choice(
                    fieldKey = TitleChoiceField.Reasoning.name,
                    label = "Title reasoning",
                    options = state.reasoningOptions.map { UiChoiceOption(it.wireName, it.wireName) },
                    selectedKey = if (staged == null) state.reasoningEffort.wireName else "Choose effort",
                    onSelect = { selected ->
                        state.reasoningOptions.firstOrNull { it.wireName == selected }?.let(viewModel::setReasoningEffort)
                    },
                    enabled = state.reasoningOptions.isNotEmpty(),
                    supportingText = "Reasoning effort used to generate automatic session titles.",
                )
            }
        }
    }
}
