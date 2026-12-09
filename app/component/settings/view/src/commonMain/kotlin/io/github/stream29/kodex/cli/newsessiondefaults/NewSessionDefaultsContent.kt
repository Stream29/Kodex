package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.settings.KnownReasoningEfforts
import io.github.stream29.kodex.cli.settings.choiceLabel
import io.github.stream29.kodex.cli.settings.settingsLabel
import io.github.stream29.kodex.openai.*

@Composable
public actual fun NewSessionDefaultsContent(
    viewModel: NewSessionSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val state = viewModel.state.collectAsState().value
    key(viewModel) {
        UiColumn {
            renderer.Section("Model behavior") {
                val selectedProviderId = state.settings.providerId
                val providerChoices = buildList {
                    add(UiChoiceOption("", "Default (unselected)"))
                    state.providerOptions.forEach { provider ->
                        add(UiChoiceOption(provider.id, provider.choiceLabel()))
                    }
                    if (selectedProviderId != null && state.selectedProviderUnavailable) {
                        add(UiChoiceOption(selectedProviderId, "Unavailable ($selectedProviderId)"))
                    }
                }
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.Provider.name,
                    label = "Provider",
                    options = providerChoices,
                    selectedKey = selectedProviderId.orEmpty(),
                    onSelect = { selected ->
                        viewModel.updateProvider(state.revision, selected.takeIf(String::isNotBlank))
                    },
                    enabled = state.active,
                    supportingText = if (state.selectedProviderUnavailable) {
                        "Selected provider is unavailable. Choose another provider."
                    } else {
                        null
                    },
                )
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.Model.name,
                    label = "Model",
                    options = state.modelOptions.map { UiChoiceOption(it.value, it.value) },
                    selectedKey = state.settings.model.value,
                    onSelect = { selected ->
                        state.modelOptions.firstOrNull { it.value == selected }?.let {
                            viewModel.updateModel(state.revision, it)
                        }
                    },
                    enabled = state.active,
                    supportingText = null,
                )
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.Reasoning.name,
                    label = "Reasoning",
                    options = KnownReasoningEfforts.map { UiChoiceOption(it.wireName, it.wireName) },
                    selectedKey = state.settings.reasoningEffort.wireName,
                    onSelect = { selected ->
                        KnownReasoningEfforts.firstOrNull { it.wireName == selected }?.let {
                            viewModel.updateReasoningEffort(state.revision, it)
                        }
                    },
                    enabled = state.active,
                    supportingText = null,
                )
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.ServiceTier.name,
                    label = "Service tier",
                    options = ServiceTier.entries.map { UiChoiceOption(it.name, it.settingsLabel()) },
                    selectedKey = state.settings.serviceTier.name,
                    onSelect = { selected ->
                        ServiceTier.entries.firstOrNull { it.name == selected }?.let {
                            viewModel.updateServiceTier(state.revision, it)
                        }
                    },
                    enabled = state.active,
                    supportingText = null,
                )
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.Questions.name,
                    label = "Questions",
                    options = RequestUserInputMode.entries.map { UiChoiceOption(it.name, it.settingsLabel()) },
                    selectedKey = state.settings.requestUserInputMode.name,
                    onSelect = { selected ->
                        RequestUserInputMode.entries.firstOrNull { it.name == selected }?.let {
                            viewModel.updateRequestUserInputMode(state.revision, it)
                        }
                    },
                    enabled = state.active,
                    supportingText = "Controls whether the agent may pause to ask for input.",
                )
            }
        }
    }
}
