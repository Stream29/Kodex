package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.settings.KnownReasoningEfforts
import io.github.stream29.kodex.cli.settings.ProviderChoice
import io.github.stream29.kodex.cli.settings.settingsLabel
import io.github.stream29.kodex.cli.settings.settingsDisplayLabel
import io.github.stream29.kodex.openai.*

@Composable
public actual fun NewSessionDefaultsContent(
    viewModel: NewSessionSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val state = viewModel.state.collectAsState().value
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    key(viewModel) {
        UiColumn {
            renderer.Section("Model behavior") {
                val responses = state.settings.providerConfig as? AgentProviderSelection.Responses
                val unselected = state.pendingEnvironment != null
                val acpId = (state.settings.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId.takeUnless { unselected }
                val environmentId = state.effectiveEnvironmentId
                renderer.Choice(
                    fieldKey = DefaultsChoiceField.DefaultEnvironment.name,
                    label = "Default environment",
                    options = buildList {
                        add(UiChoiceOption("", "Automatic"))
                        for (env in state.environments) {
                            val id = env.environmentId.value
                            if (env.status != EnvironmentStatus.Revoked || id == environmentId) {
                                add(UiChoiceOption(id, env.settingsDisplayLabel(), enabled = env.status != EnvironmentStatus.Revoked))
                            }
                        }
                        if (environmentId != null && state.environments.none { it.environmentId.value == environmentId }) {
                            add(UiChoiceOption(environmentId, "Unavailable ($environmentId)"))
                        }
                    },
                    selectedKey = environmentId.orEmpty(),
                    onSelect = { viewModel.updateDefaultEnvironment(state.revision, it.ifEmpty { null }) },
                    enabled = state.active,
                    supportingText = null,
                )
                renderer.ProviderChoice(
                    fieldKey = DefaultsChoiceField.Provider.name,
                    providers = state.providerOptions,
                    acpClients = state.acpClients,
                    responsesId = responses?.providerId,
                    acpId = acpId,
                    unselected = unselected,
                    boundUnavailable = state.selectedProviderUnavailable,
                    enabled = state.active,
                    selectResponses = { viewModel.updateProvider(state.revision, it) },
                    selectAcp = { viewModel.selectAcpClient(state.revision, it) },
                    selectAutomatic = { viewModel.updateProvider(state.revision, null) },
                )
                if (responses != null) {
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
