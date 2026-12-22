package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GeminiStorageDisclosure
import io.github.stream29.kodex.app.ui.*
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
                val gemini = state.settings.providerConfig as? AgentProviderConfig.Gemini
                val staged = state.pendingResponses
                val unselected = state.pendingEnvironment != null && staged == null
                val acpId = (state.settings.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId.takeUnless { unselected || staged != null }
                val environmentId = state.effectiveEnvironmentId
                val stagingMessage = when {
                    state.pendingEnvironment != null && staged != null ->
                        "Unapplied environment and model change (${staged.model.value}): choose a reasoning effort to apply."
                    state.pendingEnvironment != null ->
                        "Unapplied environment change: select a compatible provider to apply."
                    staged != null ->
                        "Unapplied model change (${staged.model.value}): choose a reasoning effort to apply."
                    else -> null
                }
                if (stagingMessage != null) {
                    renderer.StagingBanner(stagingMessage) {
                        renderer.Action(
                            label = "Cancel",
                            onClick = viewModel::cancelPending,
                            enabled = state.active,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                }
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
                    responsesId = if (staged == null) responses?.providerId ?: gemini?.providerId else staged.providerId.takeUnless { staged.automatic },
                    acpId = acpId,
                    unselected = unselected,
                    boundUnavailable = state.selectedProviderUnavailable,
                    enabled = state.active,
                    selectResponses = { viewModel.updateProvider(state.revision, it) },
                    selectAcp = { viewModel.selectAcpClient(state.revision, it) },
                    selectAutomatic = { viewModel.updateProvider(state.revision, null) },
                )
                val selectedModel = staged?.model ?: responses?.model ?: gemini?.model
                if (selectedModel != null) {
                    renderer.Choice(
                        fieldKey = DefaultsChoiceField.Model.name,
                        label = "Model",
                        options = state.modelOptions.map { UiChoiceOption(it.value, it.value) },
                        selectedKey = selectedModel.value,
                        onSelect = { selected ->
                            state.modelOptions.firstOrNull { it.value == selected }?.let {
                                viewModel.updateModel(state.revision, it)
                            }
                        },
                        enabled = state.active && state.modelOptions.isNotEmpty(),
                        supportingText = if (gemini != null && staged == null) GeminiStorageDisclosure else null,
                    )
                }
                if (responses != null || staged != null) {
                    renderer.Choice(
                        fieldKey = DefaultsChoiceField.Reasoning.name,
                        label = "Reasoning",
                        options = state.reasoningOptions.map { UiChoiceOption(it.wireName, it.wireName) },
                        selectedKey = if (staged == null) requireNotNull(responses).reasoningEffort.wireName else "Choose effort",
                        onSelect = { selected ->
                            state.reasoningOptions.firstOrNull { it.wireName == selected }?.let {
                                viewModel.updateReasoningEffort(state.revision, it)
                            }
                        },
                        enabled = state.active && state.reasoningOptions.isNotEmpty(),
                        supportingText = null,
                    )
                    renderer.Choice(
                        fieldKey = DefaultsChoiceField.ServiceTier.name,
                        label = "Service tier",
                        options = state.serviceTierOptions.map { UiChoiceOption(it.name, it.settingsLabel()) },
                        selectedKey = (if (staged == null) requireNotNull(responses).serviceTier else ServiceTier.Default).name,
                        onSelect = { selected ->
                            state.serviceTierOptions.firstOrNull { it.name == selected }?.let {
                                viewModel.updateServiceTier(state.revision, it)
                            }
                        },
                        enabled = state.active && staged == null && state.serviceTierOptions.isNotEmpty(),
                        supportingText = null,
                    )
                }
            }
        }
    }
}
