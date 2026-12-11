@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.accountusage.AccountUsageState
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState
import io.github.stream29.kodex.app.providerssettings.CompactionStrategyKind
import io.github.stream29.kodex.app.providerssettings.ProviderConnectionTestState
import io.github.stream29.kodex.app.providerssettings.ProviderModelRefreshState
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsDialog
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsState
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.displayValue
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.accountusage.AccountUsageContent
import io.github.stream29.kodex.cli.modelcatalog.ModelCatalogStatusContent
import io.github.stream29.kodex.cli.usagereset.UsageResetContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
public actual fun ProvidersSettingsPage(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    key(viewModel) {
        UiColumn {
            // Section 1: Cloud Providers
            renderer.SectionHeader("Providers") {
                renderer.Action(
                    label = "+ Add ChatGPT OAuth",
                    onClick = { viewModel.requestAddChatGptOAuth() },
                    enabled = loginAvailable,
                    autoFocus = false,
                    role = UiActionRole.Secondary,
                )
                renderer.Action(
                    label = "+ Add Codex API",
                    onClick = viewModel::openAddCodexApi,
                    enabled = true,
                    autoFocus = false,
                    role = UiActionRole.Secondary,
                )
            }
            if (!loginAvailable) {
                UiText("ChatGPT OAuth sign-in is unavailable in this host.", UiTextRole.Supporting)
            }
            if (state.providers.isEmpty()) {
                UiText("No providers configured.", UiTextRole.Supporting)
            } else {
                for (provider in state.providers) {
                    key(provider.id) {
                        val testState = state.testStates[provider.id]
                        renderer.Entry(
                            label = provider.label,
                            supportingText = provider.supportingSummary(testState),
                            trailingText = provider.trailingBadge(),
                            enabled = true,
                        ) {
                            viewModel.openProviderDetails(provider.id)
                        }
                    }
                }
            }

            // Section 2: ACP clients
            renderer.SectionHeader("ACP clients") {
                renderer.Action(
                    label = "+ Add ACP client",
                    onClick = { viewModel.openAddAcpClient() },
                    enabled = true,
                    autoFocus = false,
                    role = UiActionRole.Secondary,
                )
            }
            if (state.acpClientsLoading && state.acpClients.isEmpty()) {
                UiText("Loading ACP clients…", UiTextRole.Supporting)
            } else if (state.acpClients.isEmpty()) {
                UiText("No ACP clients configured.", UiTextRole.Supporting)
            } else {
                for (client in state.acpClients) {
                    key(client.id) {
                        renderer.Entry(
                            label = client.name,
                            supportingText = if (client.args.any(::isHighPrivilegeFlag)) "⚠ Elevated permissions" else null,
                            trailingText = client.environmentConnectivityLabel(),
                            enabled = true,
                        ) {
                            viewModel.openAcpClientDetails(client.id)
                        }
                    }
                }
            }
            state.acpClientsError?.let { error ->
                UiText(error, UiTextRole.Error)
                UiAction("Retry", onClick = viewModel::refreshAcpClients)
            }

            // Section 3: Tool routing
            renderer.Section("Tool routing") {
                val webSearchId = state.toolRouting.webSearchProviderId
                val webSearchOptions = buildToolRoutingOptions(
                    providers = state.webSearchProviders,
                    selectedId = webSearchId,
                    formatLabel = { it.choiceLabel() },
                )
                renderer.Choice(
                    fieldKey = ProvidersChoiceField.WebSearchProvider.name,
                    label = "Web search",
                    options = webSearchOptions,
                    selectedKey = webSearchId.orEmpty(),
                    onSelect = { selected ->
                        viewModel.setWebSearchProvider(selected.takeIf(String::isNotBlank))
                    },
                    enabled = true,
                    supportingText = "Selects which provider handles web search requests.",
                )

                val imageId = state.toolRouting.imageProviderId
                val imageOptions = buildToolRoutingOptions(
                    providers = state.imageProviders,
                    selectedId = imageId,
                    formatLabel = { provider ->
                        val modelSuffix = provider.imageModel?.let { " ($it)" } ?: ""
                        "${provider.choiceLabel()}$modelSuffix"
                    },
                )
                renderer.Choice(
                    fieldKey = ProvidersChoiceField.ImageProvider.name,
                    label = "Image generation",
                    options = imageOptions,
                    selectedKey = imageId.orEmpty(),
                    onSelect = { selected ->
                        viewModel.setImageProvider(selected.takeIf(String::isNotBlank))
                    },
                    enabled = true,
                    supportingText = "Selects which provider handles image generation and edits.",
                )
            }
        }
    }
}

@Composable
public actual fun ProvidersSettingsDialogHost(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
    frame: ProvidersDialogFrameSlot,
    usageResetFrame: ProvidersDialogFrameSlot,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return

    when (val dialog = state.dialog) {
        ProvidersSettingsDialog.Hidden -> Unit
        is ProvidersSettingsDialog.ProviderDetails -> key(viewModel, dialog.token) {
            val entry = state.providerCatalogs.firstOrNull { it.provider.id == dialog.providerId }
            if (entry != null) {
                ProviderDetailsModal(
                    dialog = dialog,
                    entry = entry,
                    testState = state.testStates[entry.provider.id],
                    refreshState = state.catalogRefreshStates[entry.provider.id],
                    renderer = renderer,
                    loginAvailable = loginAvailable,
                    viewModel = viewModel,
                    frame = frame,
                )
            }
        }
        is ProvidersSettingsDialog.EditProvider -> key(viewModel, dialog.token) {
            ProviderEditorModal(
                dialog = dialog,
                renderer = renderer,
                viewModel = viewModel,
                frame = frame,
            )
        }
        is ProvidersSettingsDialog.DeleteProvider -> key(viewModel, dialog.token) {
            val dismiss = { viewModel.dismissDialog(dialog.token) }
            frame("Delete provider", dismiss) {
                UiColumn {
                    UiText("Delete '${dialog.provider.label}'?")
                    UiText(
                        "Bound tool routing or session defaults pointing to this provider will degrade until reassigned.",
                        UiTextRole.Supporting,
                    )
                    dialog.error?.let { UiText(it, UiTextRole.Error) }
                    UiActions {
                        UiAction("Cancel", onClick = dismiss, enabled = !dialog.deleting, autoFocus = true)
                        UiAction(
                            label = if (dialog.deleting) "Deleting…" else "Delete",
                            onClick = { viewModel.confirmDeleteProvider(dialog.token) },
                            enabled = !dialog.deleting,
                            role = UiActionRole.Destructive,
                        )
                    }
                }
            }
        }
        is ProvidersSettingsDialog.AcpClientDetails -> key(viewModel, dialog.token) {
            val client = state.acpClients.firstOrNull { it.id == dialog.clientId }
            if (client != null) {
                AcpClientDetailsModal(
                    dialog = dialog,
                    client = client,
                    viewModel = viewModel,
                    frame = frame,
                )
            }
        }
        is ProvidersSettingsDialog.EditAcpClient -> key(viewModel, dialog.token) {
            AcpClientEditorModal(
                dialog = dialog,
                environments = state.environments,
                renderer = renderer,
                viewModel = viewModel,
                frame = frame,
            )
        }
        is ProvidersSettingsDialog.DeleteAcpClient -> key(viewModel, dialog.token) {
            val dismiss = { viewModel.dismissDialog(dialog.token) }
            frame("Delete ACP client", dismiss) {
                UiColumn {
                    UiText("Delete '${dialog.client.name}'?")
                    dialog.error?.let { UiText(it, UiTextRole.Error) }
                    UiActions {
                        UiAction("Cancel", onClick = dismiss, enabled = !dialog.deleting, autoFocus = true)
                        UiAction(
                            label = if (dialog.deleting) "Deleting…" else "Delete",
                            onClick = { viewModel.confirmDeleteAcpClient(dialog.token) },
                            enabled = !dialog.deleting,
                            role = UiActionRole.Destructive,
                        )
                    }
                }
            }
        }
    }

    val usageReset by viewModel.usageReset.collectAsState()
    usageReset?.let { resetVm ->
        key(resetVm) {
            UsageResetContent(resetVm) { title, dismiss, content ->
                usageResetFrame(title, dismiss, content)
            }
        }
    }
}

@Composable
private fun ProviderDetailsModal(
    dialog: ProvidersSettingsDialog.ProviderDetails,
    entry: ProviderCatalogEntry,
    testState: ProviderConnectionTestState?,
    refreshState: ProviderModelRefreshState?,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val provider = entry.provider
    val dismiss = { viewModel.dismissDialog(dialog.token) }
    val hasLlm = ProviderCapability.Llm in provider.capabilities
    val hasImage = ProviderCapability.Image in provider.capabilities
    val maxCaps = provider.protocol.maxCapabilities()
    val testing = testState == ProviderConnectionTestState.Testing

    frame(provider.label, dismiss) {
        UiColumn {
            UiText("Protocol: ${provider.protocol.settingsLabel()}", UiTextRole.Supporting)
            when (provider.protocol) {
                ProviderProtocol.ChatGptOAuth -> {
                    UiText("Account: ${provider.oauthIdentityLabel()}", UiTextRole.Supporting)
                }
                ProviderProtocol.CodexApi -> {
                    provider.baseUrl?.let { UiText("Base URL: $it", UiTextRole.Supporting) }
                    provider.apiKeyMasked?.let { UiText("API key: $it", UiTextRole.Supporting) }
                }
            }
            if (provider.health == ProviderHealth.RefreshFailed) {
                UiText(
                    "Status: ${provider.lastError ?: "Refresh failed"}",
                    UiTextRole.Error,
                )
            } else {
                UiText("Status: Active", UiTextRole.Supporting)
            }
            if (hasImage) {
                UiText("Image model: ${provider.imageModel ?: "Default"}", UiTextRole.Supporting)
            }
            if (provider.customModels.isNotEmpty()) {
                val formatted = provider.customModels.joinToString(", ") { spec ->
                    if (spec.contextWindowTokens != null) "${spec.id} (${spec.contextWindowTokens})" else spec.id
                }
                UiText("Custom models: $formatted", UiTextRole.Supporting)
            }

            renderer.Item(
                label = "Capabilities",
                supportingText = if (provider.protocol == ProviderProtocol.CodexApi) {
                    "Codex API providers support LLM and Image capabilities."
                } else {
                    null
                },
                enabled = !dialog.updating,
            ) {
                for (capability in ProviderCapability.entries) {
                    if (capability in maxCaps) {
                        val checked = capability in provider.capabilities
                        renderer.InlineToggle(
                            label = capability.settingsLabel(),
                            contentDescription = "${provider.label} ${capability.settingsLabel()} capability",
                            checked = checked,
                            onChange = { next ->
                                viewModel.toggleProviderCapability(provider.id, capability, next)
                            },
                            enabled = !dialog.updating,
                        )
                    }
                }
            }

            if (hasLlm) {
                val currentKind = provider.compactionStrategy.toKind()
                val summaryDetail = (provider.compactionStrategy as? ProviderCompactionStrategy.LocalSummary)
                    ?.summaryModel
                    ?.let { "Summary model: ${it.value}. Use Edit to change." }
                renderer.Choice(
                    fieldKey = ProvidersChoiceField.CompactionStrategy.name,
                    label = "Compaction",
                    options = CompactionStrategyKind.entries.map {
                        UiChoiceOption(it.name, it.settingsLabel())
                    },
                    selectedKey = currentKind.name,
                    onSelect = { selected ->
                        CompactionStrategyKind.entries.firstOrNull { it.name == selected }?.let { kind ->
                            val strategy = when (kind) {
                                CompactionStrategyKind.RemoteV2 -> ProviderCompactionStrategy.RemoteV2
                                CompactionStrategyKind.LocalSummary -> {
                                    val existing = (provider.compactionStrategy as? ProviderCompactionStrategy.LocalSummary)
                                        ?.summaryModel
                                    ProviderCompactionStrategy.LocalSummary(existing)
                                }
                                CompactionStrategyKind.Disabled -> ProviderCompactionStrategy.Disabled
                            }
                            viewModel.setProviderCompactionStrategy(provider.id, strategy)
                        }
                    },
                    enabled = !dialog.updating,
                    supportingText = summaryDetail,
                )
            }

            when (testState) {
                null -> Unit
                ProviderConnectionTestState.Testing ->
                    UiText("Testing connection…", UiTextRole.Supporting)
                is ProviderConnectionTestState.Completed -> {
                    val res = testState.result
                    if (res.ok) {
                        val modelsText = if (res.modelCount == 1) "1 model" else "${res.modelCount} models"
                        UiText("Connection OK ($modelsText, ${res.latencyMs} ms).", UiTextRole.Supporting)
                    } else {
                        UiText(res.message ?: "Connection test failed.", UiTextRole.Error)
                    }
                }
                is ProviderConnectionTestState.Failed ->
                    UiText(testState.message, UiTextRole.Error)
            }

            if (hasLlm) {
                ModelCatalogStatusContent(
                    state = ModelCatalogSettingsState(
                        status = entry.catalogStatus,
                        refreshing = refreshState?.refreshing == true,
                        lastRefreshOutcome = refreshState?.lastOutcome,
                        retryAfterAt = refreshState?.retryAfterAt,
                    ),
                    onRefresh = { viewModel.refreshProviderModels(provider.id) },
                )
                refreshState?.error?.let { UiProse(it, UiTextRole.Error) }
            }

            if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
                AccountUsageContent(
                    state = AccountUsageState(usage = dialog.usage),
                    onRefresh = { viewModel.refreshProviderUsage(provider.id) },
                    onUseReset = { viewModel.requestProviderUsageReset(provider.id) },
                )
            }

            dialog.error?.let { UiText(it, UiTextRole.Error) }

            UiActions {
                UiAction(
                    label = if (testing) "Testing…" else "Test",
                    onClick = { viewModel.testProviderConnection(provider.id) },
                    enabled = !testing && !dialog.updating,
                )
                UiAction(
                    label = "Edit",
                    onClick = { viewModel.openEditProvider(provider.id) },
                    enabled = !dialog.updating,
                )
                if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
                    UiAction(
                        label = "Re-login",
                        onClick = { viewModel.requestReloginProvider(provider.id) },
                        enabled = loginAvailable && !dialog.updating,
                    )
                }
                UiAction(
                    label = "Delete",
                    onClick = { viewModel.requestDeleteProvider(provider.id) },
                    enabled = !dialog.updating,
                    role = UiActionRole.Destructive,
                )
                UiAction("Close", onClick = dismiss)
            }
        }
    }
}

@Composable
private fun ProviderEditorModal(
    dialog: ProvidersSettingsDialog.EditProvider,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val draft = dialog.draft
    val dismiss = { viewModel.dismissDialog(dialog.token) }
    val maxCaps = draft.protocol.maxCapabilities()
    val title = if (draft.isNew) "Add Codex API provider" else "Edit provider"

    frame(title, dismiss) {
        UiColumn {
            UiText("Protocol: ${draft.protocol.settingsLabel()}", UiTextRole.Supporting)
            renderer.TextField(
                token = "provider-label-${dialog.token}",
                label = "Label",
                value = draft.label,
                autoFocus = true,
                onChange = { value -> viewModel.updateProviderDraft(dialog.token) { it.copy(label = value) } },
            )
            if (draft.protocol == ProviderProtocol.CodexApi) {
                renderer.TextField(
                    token = "provider-base-url-${dialog.token}",
                    label = "Base URL",
                    value = draft.baseUrl,
                    autoFocus = false,
                    onChange = { value -> viewModel.updateProviderDraft(dialog.token) { it.copy(baseUrl = value) } },
                )
                renderer.TextField(
                    token = "provider-api-key-${dialog.token}",
                    label = if (draft.isNew) "API key" else "API key (leave blank to keep current)",
                    value = draft.apiKey,
                    autoFocus = false,
                    onChange = { value -> viewModel.updateProviderDraft(dialog.token) { it.copy(apiKey = value) } },
                )
            }
            renderer.Item(
                label = "Capabilities",
                supportingText = null,
                enabled = !dialog.saving,
            ) {
                for (capability in ProviderCapability.entries) {
                    if (capability in maxCaps) {
                        val checked = capability in draft.capabilities
                        renderer.InlineToggle(
                            label = capability.settingsLabel(),
                            contentDescription = "Provider ${capability.settingsLabel()} capability",
                            checked = checked,
                            onChange = { next ->
                                viewModel.updateProviderDraft(dialog.token) { current ->
                                    val nextCaps = if (next) {
                                        current.capabilities + capability
                                    } else {
                                        current.capabilities - capability
                                    }
                                    if (nextCaps.isEmpty()) current else current.copy(capabilities = nextCaps)
                                }
                            },
                            enabled = !dialog.saving,
                        )
                    }
                }
            }
            if (ProviderCapability.Llm in draft.capabilities) {
                renderer.Choice(
                    fieldKey = ProvidersChoiceField.CompactionStrategy.name,
                    label = "Compaction",
                    options = CompactionStrategyKind.entries.map {
                        UiChoiceOption(it.name, it.settingsLabel())
                    },
                    selectedKey = draft.compactionKind.name,
                    onSelect = { selected ->
                        CompactionStrategyKind.entries.firstOrNull { it.name == selected }?.let { kind ->
                            viewModel.updateProviderDraft(dialog.token) { it.copy(compactionKind = kind) }
                        }
                    },
                    enabled = !dialog.saving,
                    supportingText = null,
                )
                if (draft.compactionKind == CompactionStrategyKind.LocalSummary) {
                    renderer.TextField(
                        token = "provider-summary-model-${dialog.token}",
                        label = "Summary model (optional)",
                        value = draft.summaryModel,
                        autoFocus = false,
                        onChange = { value ->
                            viewModel.updateProviderDraft(dialog.token) { it.copy(summaryModel = value) }
                        },
                    )
                }
                if (draft.protocol == ProviderProtocol.CodexApi) {
                    renderer.TextField(
                        token = "provider-custom-models-${dialog.token}",
                        label = "Custom models (optional, comma-separated, id or id:contextWindow)",
                        value = draft.customModelsText,
                        autoFocus = false,
                        onChange = { value ->
                            viewModel.updateProviderDraft(dialog.token) { it.copy(customModelsText = value) }
                        },
                    )
                }
            }
            if (ProviderCapability.Image in draft.capabilities) {
                renderer.TextField(
                    token = "provider-image-model-${dialog.token}",
                    label = "Image model (optional)",
                    value = draft.imageModel,
                    autoFocus = false,
                    onChange = { value ->
                        viewModel.updateProviderDraft(dialog.token) { it.copy(imageModel = value) }
                    },
                )
            }
            dialog.error?.let { UiText(it, UiTextRole.Error) }
            UiActions {
                UiAction("Cancel", onClick = dismiss, enabled = !dialog.saving)
                UiAction(
                    label = if (dialog.saving) "Saving…" else "Save",
                    onClick = { viewModel.saveProviderDraft(dialog.token) },
                    enabled = !dialog.saving,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

@Composable
private fun AcpClientDetailsModal(
    dialog: ProvidersSettingsDialog.AcpClientDetails,
    client: AcpClientConfig,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val dismiss = { viewModel.dismissDialog(dialog.token) }
    val envLabel = client.environmentName.ifBlank { client.environmentId }
    val argsText = client.args.joinToString(" ").ifEmpty { "None" }
    val optionsById = client.cachedConfigOptions.associateBy { it.id }
    val defaultsText = client.defaults.entries.joinToString(", ") { (id, value) ->
        val option = optionsById[id]
        "${option?.name?.ifBlank { id } ?: id}: ${option?.displayValue(value) ?: value}"
    }.ifEmpty { "None" }
    val cachedText = client.cachedConfigOptions.joinToString(", ") { option ->
        "${option.name.ifBlank { option.id }}: ${option.displayValue(option.currentValue)}"
    }.ifEmpty { "None" }

    frame("ACP client details", dismiss) {
        UiColumn {
            UiText("Name: ${client.name}", UiTextRole.Supporting)
            UiText("Environment: $envLabel", UiTextRole.Supporting)
            UiText(client.environmentConnectivityLabel(), UiTextRole.Supporting)
            UiText("Command: ${client.command}", UiTextRole.Supporting)
            UiText("Arguments: $argsText", UiTextRole.Supporting)
            AcpPrivilegeWarning(client.args)
            UiText("Defaults: $defaultsText", UiTextRole.Supporting)
            UiText("Cached options: $cachedText", UiTextRole.Supporting)
            dialog.probedOptionNames?.let { names ->
                UiText("Probed: ${names.joinToString(", ").ifEmpty { "no options advertised" }}", UiTextRole.Supporting)
            }
            dialog.probeError?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                UiAction(
                    label = "Edit",
                    onClick = { viewModel.openEditAcpClient(client.id) },
                    enabled = !dialog.probing,
                )
                UiAction(
                    label = if (dialog.probing) "Probing options…" else "Probe options",
                    onClick = { viewModel.probeAcpClientOptions(client.id) },
                    enabled = client.online && !dialog.probing,
                )
                UiAction(
                    label = "Delete",
                    onClick = { viewModel.requestDeleteAcpClient(client.id) },
                    enabled = !dialog.probing,
                    role = UiActionRole.Destructive,
                )
                UiAction("Close", onClick = dismiss)
            }
        }
    }
}

@Composable
private fun AcpClientEditorModal(
    dialog: ProvidersSettingsDialog.EditAcpClient,
    environments: List<EnvironmentDescriptor>,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val draft = dialog.draft
    val dismiss = { viewModel.dismissDialog(dialog.token) }
    val title = if (draft.isNew) "Add ACP client" else "Edit ACP client"
    val editable = !dialog.saving
    val launchEditable = editable && draft.isNew

    frame(title, dismiss) {
        UiColumn {
            renderer.TextField(
                token = "acp-name-${dialog.token}",
                label = "Name",
                value = draft.name,
                autoFocus = true,
                onChange = { value -> viewModel.updateAcpClientDraft(dialog.token) { it.copy(name = value) } },
            )
            val envOptions = buildList {
                for (env in environments) {
                    val id = env.environmentId.value
                    val base = env.displayName.ifBlank { id }
                    val label = if (env.status == EnvironmentStatus.Offline) "$base (offline)" else base
                    add(UiChoiceOption(id, label))
                }
                if (draft.environmentId.isNotBlank() && environments.none { it.environmentId.value == draft.environmentId }) {
                    add(UiChoiceOption(draft.environmentId, draft.environmentId))
                }
            }
            renderer.Choice(
                fieldKey = ProvidersChoiceField.AcpEnvironment.name,
                label = "Environment",
                options = envOptions,
                selectedKey = draft.environmentId.ifBlank { "Select an environment" },
                onSelect = { id -> viewModel.updateAcpClientDraft(dialog.token) { it.copy(environmentId = id) } },
                enabled = launchEditable,
                supportingText = when {
                    !draft.isNew -> "Add a new ACP client to use a different environment, command, or arguments."
                    environments.isEmpty() -> "Connect an execution environment in Settings first."
                    else -> null
                },
            )
            if (launchEditable) {
                renderer.TextField(
                    token = "acp-command-${dialog.token}",
                    label = "Command",
                    value = draft.command,
                    autoFocus = false,
                    onChange = { value -> viewModel.updateAcpClientDraft(dialog.token) { it.copy(command = value) } },
                )
                renderer.TextField(
                    token = "acp-args-${dialog.token}",
                    label = "Arguments",
                    value = draft.argsText,
                    autoFocus = false,
                    onChange = { value -> viewModel.updateAcpClientDraft(dialog.token) { it.copy(argsText = value) } },
                )
            } else {
                UiText("Command: ${draft.command}", UiTextRole.Supporting)
                UiText("Arguments: ${draft.argsText.ifBlank { "None" }}", UiTextRole.Supporting)
            }
            AcpPrivilegeWarning(draft.argsText.split(Regex("\\s+")))

            UiText("Default options (optional)", UiTextRole.Title)
            val cachedIds = draft.cachedConfigOptions.map { it.id }.toSet()
            for (option in draft.cachedConfigOptions) {
                key(option.id) {
                    val savedValue = draft.defaults[option.id]
                    val choices = option.options.map { UiChoiceOption("value:${it.value}", it.name) }
                    val unlisted = savedValue?.takeUnless { v -> option.options.any { it.value == v } }
                    renderer.Choice(
                        fieldKey = "$ProvidersAcpDefaultChoicePrefix${option.id}",
                        label = option.name,
                        options = listOf(UiChoiceOption("", "Use client default")) +
                            choices +
                            listOfNotNull(unlisted?.let { UiChoiceOption("value:$it", it) }),
                        selectedKey = savedValue?.let { "value:$it" }.orEmpty(),
                        onSelect = { picked ->
                            val nextVal = picked.takeIf(String::isNotEmpty)?.removePrefix("value:")
                            viewModel.updateAcpClientDraft(dialog.token) { cur ->
                                cur.copy(
                                    defaults = if (nextVal == null) cur.defaults - option.id
                                    else cur.defaults + (option.id to nextVal),
                                )
                            }
                        },
                        enabled = editable,
                        supportingText = null,
                    )
                }
            }
            val manualIds = if (cachedIds.isEmpty()) setOf("model", "thought_level", "mode") else emptySet()
            for (id in (manualIds + draft.defaults.keys) - cachedIds) {
                key(id) {
                    renderer.TextField(
                        token = "acp-default-$id-${dialog.token}",
                        label = id,
                        value = draft.defaults[id].orEmpty(),
                        autoFocus = false,
                        onChange = { value ->
                            viewModel.updateAcpClientDraft(dialog.token) { cur ->
                                cur.copy(
                                    defaults = if (value.isEmpty()) cur.defaults - id
                                    else cur.defaults + (id to value),
                                )
                            }
                        },
                    )
                }
            }

            dialog.error?.let { UiText(it, UiTextRole.Error) }
            UiActions {
                UiAction("Cancel", onClick = dismiss, enabled = !dialog.saving)
                UiAction(
                    label = if (dialog.saving) "Saving…" else "Save",
                    onClick = { viewModel.saveAcpClientDraft(dialog.token) },
                    enabled = editable,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

private fun buildToolRoutingOptions(
    providers: List<ProviderSummary>,
    selectedId: String?,
    formatLabel: (ProviderSummary) -> String,
): List<UiChoiceOption> = buildList {
    add(UiChoiceOption("", "Disabled"))
    providers.forEach { provider ->
        add(UiChoiceOption(provider.id, formatLabel(provider)))
    }
    if (selectedId != null && providers.none { it.id == selectedId }) {
        add(UiChoiceOption(selectedId, "Unavailable ($selectedId)"))
    }
}

private fun ProviderSummary.trailingBadge(): String =
    if (health == ProviderHealth.RefreshFailed) "Refresh failed" else protocol.settingsLabel()

private fun ProviderSummary.oauthIdentityLabel(): String {
    val identity = email ?: accountId ?: "Signed in"
    return planType?.rawValue?.let { "$identity ($it)" } ?: identity
}

private fun ProviderSummary.supportingSummary(testState: ProviderConnectionTestState?): String {
    val head = when (protocol) {
        ProviderProtocol.ChatGptOAuth -> oauthIdentityLabel()
        ProviderProtocol.CodexApi -> listOfNotNull(baseUrl, apiKeyMasked).joinToString(" | ").ifEmpty { "Codex API" }
    }
    val caps = ProviderCapability.entries
        .filter { it in capabilities }
        .joinToString(", ") { it.settingsLabel() }
    val detail = when {
        ProviderCapability.Llm in capabilities -> compactionStrategy.settingsLabel()
        ProviderCapability.Image in capabilities && imageModel != null -> imageModel
        else -> null
    }
    val testNote = when (testState) {
        null -> null
        ProviderConnectionTestState.Testing -> "Testing…"
        is ProviderConnectionTestState.Completed ->
            if (testState.result.ok) "Test OK (${testState.result.modelCount} models)" else "Test failed"
        is ProviderConnectionTestState.Failed -> "Test failed"
    }
    return listOfNotNull(head, caps, detail, testNote).joinToString(" | ")
}

private fun AcpClientConfig.environmentConnectivityLabel(): String =
    if (online) "Environment online" else "Environment offline"

private fun isHighPrivilegeFlag(argument: String): Boolean = when (argument.substringBefore('=')) {
    "--dangerously-skip-permissions", "--dangerously-bypass-approvals-and-sandbox", "--allow-all-tools" -> true
    else -> false
}

@Composable
private fun AcpPrivilegeWarning(args: List<String>) {
    val flags = args.filter(::isHighPrivilegeFlag).distinct()
    if (flags.isNotEmpty()) UiText("⚠ Elevated permissions: ${flags.joinToString(", ")}", UiTextRole.Error)
}

private fun ProviderCompactionStrategy.toKind(): CompactionStrategyKind = when (this) {
    ProviderCompactionStrategy.RemoteV2 -> CompactionStrategyKind.RemoteV2
    is ProviderCompactionStrategy.LocalSummary -> CompactionStrategyKind.LocalSummary
    ProviderCompactionStrategy.Disabled -> CompactionStrategyKind.Disabled
}
