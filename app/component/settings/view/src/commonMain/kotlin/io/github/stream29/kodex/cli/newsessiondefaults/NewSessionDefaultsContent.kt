package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
                val responses = state.settings.providerConfig as? AgentProviderSelection.Responses
                val acpId = (state.settings.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId
                val environmentId = state.settings.defaultEnvironmentId
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.DefaultEnvironment.name,
                    label = "Default environment",
                    options = buildList {
                        add(UiChoiceOption("", "Automatic"))
                        for (env in state.environments) {
                            val id = env.environmentId.value
                            if (env.status != EnvironmentStatus.Revoked || id == environmentId) {
                                add(UiChoiceOption(id, env.displayName.ifBlank { id }))
                            }
                        }
                        if (environmentId != null && state.environments.none { it.environmentId.value == environmentId }) {
                            add(UiChoiceOption(environmentId, "Unavailable ($environmentId)"))
                        }
                    },
                    selectedKey = environmentId.orEmpty(),
                    onSelect = { viewModel.updateDefaultEnvironment(state.revision, it.ifEmpty { null }) },
                    enabled = state.active && responses != null,
                    supportingText = if (acpId != null) "Set by the selected ACP client." else null,
                )
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.DefaultRunner.name,
                    label = "Default runner",
                    options = buildList {
                        add(UiChoiceOption("", "Responses"))
                        for (client in state.acpClients) {
                            val host = client.environmentName.ifBlank { client.environmentId }
                            add(UiChoiceOption(client.id, "${client.name} ($host)"))
                        }
                        if (acpId != null && state.acpClients.none { it.id == acpId }) {
                            add(UiChoiceOption(acpId, "Unavailable ($acpId)"))
                        }
                    },
                    selectedKey = acpId.orEmpty(),
                    onSelect = { viewModel.updateDefaultAcpClient(state.revision, it.ifEmpty { null }) },
                    enabled = state.active,
                    supportingText = null,
                )
                if (responses != null) {
                    val selectedProviderId = responses.providerId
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
                        selectedKey = responses.model.value,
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
                        selectedKey = responses.reasoningEffort.wireName,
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
                        selectedKey = responses.serviceTier.name,
                        onSelect = { selected ->
                            ServiceTier.entries.firstOrNull { it.name == selected }?.let {
                                viewModel.updateServiceTier(state.revision, it)
                            }
                        },
                        enabled = state.active,
                        supportingText = null,
                    )
                }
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
