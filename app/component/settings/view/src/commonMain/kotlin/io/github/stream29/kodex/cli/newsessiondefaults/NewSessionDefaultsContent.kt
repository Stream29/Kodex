package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.runtimeconfiguration.modelPickerLabels
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.modelcatalog.GeminiCandidateRisk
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
                val pendingGemini = state.pendingGeminiId
                val unselected = state.pendingEnvironment != null && staged == null && pendingGemini == null
                val acpId = (state.settings.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId.takeUnless { unselected || staged != null || pendingGemini != null }
                val environmentId = state.effectiveEnvironmentId
                val labels = modelPickerLabels(
                    state.modelOptions.associate { it.value to (state.modelLabels[it] ?: it.value) },
                    renderer::choiceTriggerText,
                )
                val stagedLabel = staged?.let { labels[it.model.value] ?: state.modelLabels[it.model] ?: it.model.value }
                val stagingMessage = when {
                    pendingGemini != null -> "Choose a model to apply the pending settings."
                    state.pendingEnvironment != null && staged != null ->
                        "Unapplied environment and model change ($stagedLabel): choose a reasoning effort to apply."
                    state.pendingEnvironment != null ->
                        "Unapplied environment change: select a compatible provider to apply."
                    staged != null ->
                        "Unapplied model change ($stagedLabel): choose a reasoning effort to apply."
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
                    responsesId = pendingGemini ?: if (staged == null) responses?.providerId ?: gemini?.providerId else staged.providerId.takeUnless { staged.automatic },
                    acpId = acpId,
                    unselected = unselected,
                    boundUnavailable = state.selectedProviderUnavailable,
                    enabled = state.active,
                    selectResponses = { viewModel.updateProvider(state.revision, it) },
                    selectAcp = { viewModel.selectAcpClient(state.revision, it) },
                    selectAutomatic = { viewModel.updateProvider(state.revision, null) },
                )
                val selectedModel = if (pendingGemini == null) staged?.model ?: responses?.model ?: gemini?.model else null
                val selectingGemini = pendingGemini != null || (gemini != null && staged == null)
                if (selectedModel != null || pendingGemini != null) {
                    renderer.Choice(
                        fieldKey = DefaultsChoiceField.Model.name,
                        label = "Model",
                        options = state.modelOptions.map { UiChoiceOption(it.value, labels.getValue(it.value)) },
                        selectedKey = selectedModel?.value ?: "Choose model",
                        onSelect = { selected ->
                            state.modelOptions.firstOrNull { it.value == selected }?.let {
                                viewModel.updateModel(state.revision, it)
                            }
                        },
                        enabled = state.active && state.modelOptions.isNotEmpty(),
                        supportingText = when {
                            selectingGemini && state.modelOptions.isEmpty() ->
                                "No candidates available. Refresh in Providers or choose another provider."
                            selectedModel != null && selectedModel !in state.modelOptions ->
                                "Model unavailable. Refresh in Providers or choose another model."
                            else -> null
                        },
                    )
                }
                if (selectingGemini && state.modelOptions.isNotEmpty()) {
                    UiProse(GeminiCandidateRisk, UiTextRole.Supporting)
                }
                if (pendingGemini == null && (responses != null || staged != null || gemini != null)) {
                    val effort = if (staged == null) responses?.reasoningEffort ?: gemini?.reasoningEffort else null
                    renderer.Choice(
                        fieldKey = DefaultsChoiceField.Reasoning.name,
                        label = "Reasoning",
                        options = buildList {
                            if (selectingGemini) {
                                val label = state.defaultEffort?.let { "Server default (${it.wireName})" } ?: "Server default"
                                add(UiChoiceOption("", label))
                            }
                            state.reasoningOptions.forEach { add(UiChoiceOption(it.wireName, it.wireName)) }
                        },
                        selectedKey = effort?.wireName ?: if (selectingGemini) "" else "Choose effort",
                        onSelect = { selected ->
                            if (selectingGemini && selected.isEmpty()) viewModel.updateReasoningEffort(state.revision, null)
                            else state.reasoningOptions.firstOrNull { it.wireName == selected }?.let {
                                viewModel.updateReasoningEffort(state.revision, it)
                            }
                        },
                        enabled = state.active && (state.reasoningOptions.isNotEmpty() ||
                            (selectingGemini && effort != null && selectedModel != null && selectedModel in state.modelOptions)),
                        supportingText = if (effort != null && effort !in state.reasoningOptions) {
                            if (selectingGemini && selectedModel != null && selectedModel in state.modelOptions)
                                "Reasoning effort unavailable. Choose Server default to clear it."
                            else "Reasoning effort unavailable. Choose another effort or model."
                        } else null,
                    )
                }
                if (!selectingGemini && (responses != null || staged != null)) {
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
