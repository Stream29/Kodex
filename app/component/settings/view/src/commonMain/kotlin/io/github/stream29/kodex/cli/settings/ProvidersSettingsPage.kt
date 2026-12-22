@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.accountusage.AccountUsageState
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState
import io.github.stream29.kodex.app.providerssettings.CompactionStrategyKind
import io.github.stream29.kodex.app.providerssettings.ProviderConnectionTestState
import io.github.stream29.kodex.app.providerssettings.ProvidersDialog
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsState
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.RuleDraft
import io.github.stream29.kodex.app.providerssettings.compactionKinds
import io.github.stream29.kodex.app.providerssettings.displayLabel
import io.github.stream29.kodex.app.providerssettings.formatAcpClientArgs
import io.github.stream29.kodex.app.runtimeconfiguration.displayValue
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.GeminiStorageDisclosure
import io.github.stream29.kodex.app.settings.contract.builtInModels
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiBadgeTone
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiSplitActions
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.accountusage.AccountUsageContent
import io.github.stream29.kodex.cli.accountusage.AcpAccountUsageContent
import io.github.stream29.kodex.cli.modelcatalog.ModelCatalogStatusContent
import io.github.stream29.kodex.cli.usagereset.UsageResetContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.EffectiveModelProjection
import io.github.stream29.kodex.openai.ModelFieldSource
import io.github.stream29.kodex.openai.ModelOverrideWarning
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.matchesModelPattern
import io.github.stream29.kodex.openai.parseHumanTokenCount
import io.github.stream29.kodex.openai.projectEffectiveModel

@Composable
public actual fun ProvidersSettingsPage(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    key(viewModel) {
        when (val route = state.route) {
            ProvidersRoute.Overview -> ProvidersOverviewContent(
                state = state,
                renderer = renderer,
                loginAvailable = loginAvailable,
                viewModel = viewModel,
            )
            is ProvidersRoute.ProviderDetail -> {
                val entry = state.providerCatalogs.firstOrNull { it.provider.id == route.providerId }
                if (entry == null) {
                    ProvidersOverviewContent(
                        state = state,
                        renderer = renderer,
                        loginAvailable = loginAvailable,
                        viewModel = viewModel,
                    )
                } else {
                    ProviderDetailContent(
                        entry = entry,
                        state = state,
                        renderer = renderer,
                        loginAvailable = loginAvailable,
                        viewModel = viewModel,
                    )
                }
            }
            is ProvidersRoute.AcpClientDetail -> {
                val client = state.acpClients.firstOrNull { it.id == route.clientId }
                if (client != null) AcpClientDetailContent(client, state, renderer, viewModel)
                else ProvidersOverviewContent(state, renderer, loginAvailable, viewModel)
            }
        }
    }
}

@Composable
private fun ProvidersOverviewContent(
    state: ProvidersSettingsState,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
    viewModel: ProvidersSettingsViewModel,
) {
    val addProviderOptions = buildList {
        add(
            UiChoiceOption(
                key = ProviderProtocol.ChatGptOAuth.name,
                label = if (loginAvailable) {
                    ProviderProtocol.ChatGptOAuth.displayLabel()
                } else {
                    "${ProviderProtocol.ChatGptOAuth.displayLabel()} (unavailable in this host)"
                },
                enabled = loginAvailable,
            ),
        )
        for (protocol in ProviderProtocol.entries) {
            if (!protocol.isApiKey) continue
            add(UiChoiceOption(key = protocol.name, label = protocol.displayLabel()))
        }
    }
    UiColumn {
        // Section 1: Cloud Providers
        renderer.SectionHeader("Providers") {
            renderer.ActionMenu(
                menuKey = ProvidersChoiceField.AddProvider.name,
                label = "+ Add provider",
                options = addProviderOptions,
                onSelect = { selected ->
                    when (val protocol = ProviderProtocol.entries.firstOrNull { it.name == selected }) {
                        ProviderProtocol.ChatGptOAuth -> if (loginAvailable) viewModel.requestAddChatGptOAuth()
                        null -> Unit
                        else -> if (protocol.isApiKey) viewModel.openAddApiKey(protocol)
                    }
                },
                enabled = true,
                role = UiActionRole.Secondary,
            )
        }
        if (!loginAvailable) {
            UiText("ChatGPT OAuth sign-in is unavailable in this host.", UiTextRole.Supporting)
        }
        if (state.providerCatalogs.isEmpty()) {
            UiText("No providers configured.", UiTextRole.Supporting)
        } else {
            for (entry in state.providerCatalogs) {
                val provider = entry.provider
                key(provider.id) {
                    renderer.Entry(
                        label = provider.label,
                        supportingText = provider.overviewIdentity(),
                        trailingText = provider.overviewBadge(entry),
                        trailingTone = provider.overviewBadgeTone(entry),
                        enabled = true,
                        autoFocus = state.returnFocusProviderId == provider.id,
                        trailingActions = null,
                    ) {
                        viewModel.openProviderDetail(provider.id)
                    }
                }
            }
        }

        // Section 2: ACP Clients
        renderer.SectionHeader("ACP clients") {
            renderer.Action(
                label = "+ Add ACP client",
                onClick = { viewModel.openAddAcpClient() },
                enabled = true,
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
            renderer.Action(
                label = if (state.acpClientsLoading) "Refreshing…" else "Refresh",
                onClick = viewModel::refreshAcpClients,
                enabled = !state.acpClientsLoading,
                autoFocus = false,
                role = UiActionRole.Normal,
            )
        }
        state.acpClientsError?.let { UiText(it, UiTextRole.Error) }
        if (state.acpClients.isEmpty() && !state.acpClientsLoading) {
            UiText("No ACP clients configured.", UiTextRole.Supporting)
        } else {
            for (client in state.acpClients) {
                key(client.id) {
                    val envLabel = client.environmentName.ifBlank { client.environmentId }
                    renderer.Entry(
                        label = client.name,
                        supportingText = "$envLabel: ${client.command}",
                        trailingText = if (client.online) "Online" else "Offline",
                        trailingTone = if (client.online) UiBadgeTone.Positive else UiBadgeTone.Error,
                        enabled = true,
                        autoFocus = state.returnFocusAcpClientId == client.id,
                        trailingActions = null,
                    ) {
                        viewModel.openAcpClientDetail(client.id)
                    }
                }
            }
        }

        // Section 3: Tool Routing
        renderer.Section("Tool routing") {
            val webSearchSelected = state.toolRouting.webSearchProviderId.orEmpty()
            renderer.Choice(
                fieldKey = ProvidersChoiceField.WebSearchProvider.name,
                label = "Web search",
                options = buildToolRoutingOptions(
                    providers = state.webSearchProviders,
                    selectedId = state.toolRouting.webSearchProviderId,
                    formatLabel = { it.choiceLabel() },
                ),
                selectedKey = webSearchSelected,
                onSelect = { selected ->
                    viewModel.setWebSearchProvider(selected.takeIf(String::isNotEmpty))
                },
                enabled = true,
                supportingText = if (state.webSearchProviders.isEmpty()) {
                    "Enable Web search on a supported provider to use this tool."
                } else {
                    "Provider used by built-in web search tools."
                },
            )

            val imageSelected = state.toolRouting.imageProviderId.orEmpty()
            renderer.Choice(
                fieldKey = ProvidersChoiceField.ImageProvider.name,
                label = "Image generation",
                options = buildToolRoutingOptions(
                    providers = state.imageProviders,
                    selectedId = state.toolRouting.imageProviderId,
                    formatLabel = { provider ->
                        val modelSuffix = provider.imageModel?.let { " ($it)" }.orEmpty()
                        "${provider.choiceLabel()}$modelSuffix"
                    },
                ),
                selectedKey = imageSelected,
                onSelect = { selected ->
                    viewModel.setImageProvider(selected.takeIf(String::isNotEmpty))
                },
                enabled = true,
                supportingText = if (state.imageProviders.isEmpty()) {
                    "Enable Image on a ChatGPT OAuth or Codex API provider to generate and edit images."
                } else {
                    "Provider used by built-in image generation and editing tools."
                },
            )
        }
    }
}

@Composable
private fun AcpClientDetailContent(
    client: AcpClientConfig,
    state: ProvidersSettingsState,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
) {
    UiColumn {
        renderer.Action(
            label = "← Providers",
            onClick = viewModel::navigateToOverview,
            enabled = true,
            autoFocus = false,
            role = UiActionRole.Normal,
        )
        UiText(client.name, UiTextRole.Title)
        renderer.Section("Connection") {
            val environment = client.environmentName.ifBlank { client.environmentId }
            UiProse("Environment: $environment (${if (client.online) "Online" else "Offline"})")
            UiProse("Command: ${client.command}")
            UiProse("Arguments: ${formatAcpClientArgs(client.args).ifEmpty { "none" }}")
            AcpPrivilegeWarning(client.args)
            UiActions {
                UiAction("Edit…", onClick = { viewModel.openEditAcpClient(client.id) })
                UiAction(
                    if (state.acpClientProbing) "Probing…" else "Probe options",
                    enabled = client.online && !state.acpClientProbing,
                    onClick = { viewModel.probeAcpClientOptions(client.id) },
                )
            }
            state.acpClientProbeError?.let { UiProse(it, UiTextRole.Error) }
        }
        state.acpClientUsage
            ?.takeUnless {
                it is AcpAccountUsageState.Unavailable &&
                    it.reason == AcpAccountUsageUnavailableReason.UnsupportedClient
            }
            ?.let { usage ->
                renderer.Section("Account usage") {
                    AcpAccountUsageContent(
                        state = usage,
                        onRefresh = { viewModel.refreshAcpClientUsage(client.id) },
                        showHeading = false,
                    )
                }
            }
        renderer.Section("Default options") {
            if (client.cachedConfigOptions.isEmpty() && client.defaults.isEmpty()) {
                UiText("No options cached. Probe options to discover what this client supports.", UiTextRole.Supporting)
            }
            client.cachedConfigOptions.forEach { option ->
                val value = option.displayValue(client.defaults[option.id] ?: option.currentValue)
                UiProse("${option.name}: $value")
            }
            val cachedIds = client.cachedConfigOptions.mapTo(mutableSetOf()) { it.id }
            client.defaults.forEach { (id, value) ->
                if (id !in cachedIds) UiProse("$id: $value")
            }
        }
        renderer.Section("Danger zone") {
            UiActions {
                UiAction(
                    "Delete ACP client",
                    role = UiActionRole.Destructive,
                    onClick = { viewModel.requestDeleteAcpClient(client.id) },
                )
            }
        }
    }
}

@Composable
private fun ProviderDetailContent(
    entry: ProviderCatalogEntry,
    state: ProvidersSettingsState,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
    viewModel: ProvidersSettingsViewModel,
) {
    val provider = entry.provider
    val testState = state.testStates[provider.id]
    val refreshState = state.catalogRefreshStates[provider.id]
    val llmEnabled = ProviderCapability.Llm in provider.capabilities
    val imageEnabled = ProviderCapability.Image in provider.capabilities

    UiColumn {
        // Top-left standalone back navigation row above the L2 title.
        renderer.Action(
            label = "← Providers",
            onClick = viewModel::navigateToOverview,
            enabled = true,
            autoFocus = false,
            role = UiActionRole.Normal,
        )
        UiText(provider.label, UiTextRole.Title)

        state.detailError?.let { error ->
            UiProse(error, UiTextRole.Error)
            UiActions {
                renderer.Action(
                    label = "Dismiss",
                    onClick = viewModel::dismissDetailError,
                    enabled = true,
                    autoFocus = false,
                    role = UiActionRole.Normal,
                )
            }
        }

        // 1. Connection
        renderer.Section("Connection") {
            when (provider.protocol) {
                ProviderProtocol.GeminiInteractions -> {
                    UiText("Protocol: Gemini Interactions (official Google API)", UiTextRole.Supporting)
                    UiText("Remote interaction storage: ${if (provider.geminiStore == true) "On" else "Off"}")
                    UiProse(GeminiStorageDisclosure, UiTextRole.Supporting)
                    renderer.Action(
                        label = "Edit connection…",
                        onClick = { viewModel.openEditConnection(provider.id) },
                        enabled = !state.detailUpdating,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
                ProviderProtocol.CodexApi, ProviderProtocol.DeepSeekResponses -> {
                    UiText("Protocol: ${provider.protocol.displayLabel()}", UiTextRole.Supporting)
                    UiText("Base URL: ${provider.baseUrl ?: "(not set)"}")
                    UiText("API key: ${provider.apiKeyMasked ?: "(not set)"}")
                    when (testState) {
                        null -> Unit
                        ProviderConnectionTestState.Testing ->
                            UiText("Testing /models connectivity…", UiTextRole.Supporting)
                        is ProviderConnectionTestState.Completed -> {
                            val result = testState.result
                            if (result.ok) {
                                UiText(
                                    "Connection OK (${result.modelCount} models, ${result.latencyMs} ms)",
                                    UiTextRole.Supporting,
                                )
                            } else {
                                UiProse(
                                    "Connection failed: ${result.message ?: "Unknown error"}",
                                    UiTextRole.Error,
                                )
                            }
                        }
                        is ProviderConnectionTestState.Failed ->
                            UiProse("Connection test failed: ${testState.message}", UiTextRole.Error)
                    }
                    UiText(
                        "Test checks the saved connection settings against /models.",
                        UiTextRole.Supporting,
                    )
                    UiActions {
                        renderer.Action(
                            label = "Edit connection…",
                            onClick = { viewModel.openEditConnection(provider.id) },
                            enabled = !state.detailUpdating,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                        renderer.Action(
                            label = if (testState is ProviderConnectionTestState.Testing) "Testing…" else "Test",
                            onClick = { viewModel.testProviderConnection(provider.id) },
                            enabled = testState !is ProviderConnectionTestState.Testing,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                }
                ProviderProtocol.ChatGptOAuth -> {
                    UiText("Protocol: ${provider.protocol.displayLabel()}", UiTextRole.Supporting)
                    UiText("Account: ${provider.oauthIdentityLabel()}")
                    if (provider.health == ProviderHealth.RefreshFailed) {
                        val reason = provider.lastError?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()
                        UiProse("Refresh failed$reason", UiTextRole.Error)
                    }
                    UiActions {
                        renderer.Action(
                            label = "Rename…",
                            onClick = { viewModel.openEditConnection(provider.id) },
                            enabled = !state.detailUpdating,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                        renderer.Action(
                            label = "Re-login",
                            onClick = { viewModel.requestReloginProvider(provider.id) },
                            enabled = loginAvailable,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                    if (!loginAvailable) {
                        UiText("ChatGPT OAuth sign-in is unavailable in this host.", UiTextRole.Supporting)
                    }
                    AccountUsageContent(
                        state = AccountUsageState(usage = state.detailUsage),
                        onRefresh = { viewModel.refreshProviderUsage(provider.id) },
                        onUseReset = { viewModel.requestProviderUsageReset(provider.id) },
                    )
                }
            }
        }

        // 2. Capabilities
        renderer.Section("Capabilities") {
            val allowedCaps = provider.protocol.maxCapabilities()
            renderer.Item(
                label = "Enabled capabilities",
                supportingText = "At least one capability must remain enabled.",
                enabled = !state.detailUpdating,
            ) {
                for (cap in ProviderCapability.entries) {
                    if (cap !in allowedCaps) continue
                    val checked = cap in provider.capabilities
                    val canChange = !state.detailUpdating && (!checked || provider.capabilities.size > 1)
                    renderer.InlineToggle(
                        label = cap.settingsLabel(),
                        contentDescription = "${cap.settingsLabel()} capability",
                        checked = checked,
                        onChange = { next -> viewModel.toggleProviderCapability(provider.id, cap, next) },
                        enabled = canChange,
                    )
                }
            }
            if (imageEnabled) {
                renderer.Item(
                    label = "Image model",
                    supportingText = provider.imageModel ?: "Default model",
                    enabled = !state.detailUpdating,
                ) {
                    renderer.Action(
                        label = "Edit…",
                        onClick = { viewModel.openEditImageModel(provider.id) },
                        enabled = !state.detailUpdating,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
            }
        }

        // 3. Compaction (visible only when LLM is enabled)
        if (llmEnabled) {
            renderer.Section("Compaction") {
                renderer.CompactionChoice(
                    protocol = provider.protocol,
                    selected = provider.compactionStrategy.toKind(),
                    enabled = !state.detailUpdating,
                ) { kind -> viewModel.setProviderCompactionKind(provider.id, kind) }
                val localSummary = provider.compactionStrategy as? ProviderCompactionStrategy.LocalSummary
                if (localSummary != null) {
                    val selectedSummaryModel = localSummary.summaryModel?.value.orEmpty()
                    val summaryOptions = buildSummaryModelOptions(entry, localSummary.summaryModel)
                    renderer.Choice(
                        fieldKey = ProvidersChoiceField.SummaryModel.name,
                        label = "Summary model",
                        options = summaryOptions,
                        selectedKey = selectedSummaryModel,
                        onSelect = { picked ->
                            val modelId = picked.takeIf(String::isNotEmpty)?.let(::OpenAiModelId)
                            viewModel.setProviderSummaryModel(provider.id, modelId)
                        },
                        enabled = !state.detailUpdating,
                        supportingText = "Model used to synthesize local compaction summaries.",
                    )
                }
            }
        }

        // 4. Models (visible only when LLM is enabled)
        if (llmEnabled) {
            renderer.Section("Models") {
                if (provider.protocol == ProviderProtocol.GeminiInteractions) {
                    UiText("Built-in Gemini Interactions catalog", UiTextRole.Supporting)
                } else {
                    ModelCatalogStatusContent(
                        state = ModelCatalogSettingsState(
                            status = entry.catalogStatus,
                            refreshing = refreshState?.refreshing == true,
                            lastRefreshOutcome = refreshState?.lastOutcome,
                            retryAfterAt = refreshState?.retryAfterAt,
                            statusLoadDiagnostic = refreshState?.error,
                        ),
                        onRefresh = { viewModel.refreshProviderModels(provider.id) },
                    )

                    renderer.SectionHeader("Extra model IDs") {
                        renderer.Action(
                            label = "+ Add model ID",
                            onClick = { viewModel.openAddExtraModel(provider.id) },
                            enabled = !state.detailUpdating,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                    if (provider.extraModelIds.isEmpty()) {
                        UiText(
                            "No extra model IDs configured. Add exact model slugs not returned by /models.",
                            UiTextRole.Supporting,
                        )
                    } else {
                        for (modelId in provider.extraModelIds) {
                            key(modelId.value) {
                                renderer.Item(
                                    label = modelId.value,
                                    supportingText = "Appended to base catalog.",
                                    enabled = !state.detailUpdating,
                                ) {
                                    renderer.Action(
                                        label = "Remove",
                                        onClick = { viewModel.removeExtraModelId(provider.id, modelId) },
                                        enabled = !state.detailUpdating,
                                        autoFocus = false,
                                        role = UiActionRole.Destructive,
                                    )
                                }
                            }
                        }
                    }
                }
                val (projections, changedProjections, ruleMatchCounts) = remember(
                    entry.baseModels,
                    provider.modelOverrides,
                    provider.protocol,
                ) {
                    val builtInCatalog = provider.protocol.builtInModels()
                    val ruleMatchCounts = IntArray(provider.modelOverrides.size)
                    val projections = ArrayList<EffectiveModelProjection>(entry.baseModels.size)
                    val changedProjections = mutableListOf<EffectiveModelProjection>()
                    for (base in entry.baseModels) {
                        val projection = projectEffectiveModel(
                            baseModel = base,
                            rules = provider.modelOverrides,
                            builtInCatalog = builtInCatalog,
                        )
                        projections += projection
                        for (ruleIndex in projection.matchedRuleIndices) {
                            ruleMatchCounts[ruleIndex]++
                        }
                        if (projection.hasOverrideChange) {
                            changedProjections += projection
                        }
                    }
                    Triple(projections, changedProjections, ruleMatchCounts)
                }
                // Override rules
                renderer.SectionHeader("Override rules") {
                    renderer.Action(
                        label = "+ Add rule",
                        onClick = { viewModel.openAddRule(provider.id) },
                        enabled = !state.detailUpdating,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
                if (provider.modelOverrides.isEmpty()) {
                    UiText(
                        "No override rules configured. Rules match exact slugs or * wildcards in order; later rules win.",
                        UiTextRole.Supporting,
                    )
                } else {
                    UiText(
                        "Rules apply in order (later rules win). Select a rule to edit, reorder, or remove.",
                        UiTextRole.Supporting,
                    )
                    provider.modelOverrides.forEachIndexed { index, rule ->
                        key("${index}:${rule.pattern}") {
                            val matchedCount = ruleMatchCounts[index]
                            renderer.Entry(
                                label = rule.pattern,
                                supportingText = rule.naturalSummary(),
                                trailingText = "#${index + 1} ($matchedCount/${entry.baseModels.size})",
                                trailingTone = UiBadgeTone.Neutral,
                                enabled = !state.detailUpdating,
                                autoFocus = false,
                                trailingActions = null,
                            ) {
                                viewModel.openEditRule(provider.id, index)
                            }
                        }
                    }
                }

                // Effective models preview
                val showingAll = state.showAllEffectiveModels || (changedProjections.size == projections.size && projections.isNotEmpty())
                val visibleProjections = if (showingAll) projections else changedProjections

                renderer.SectionHeader("Effective models (${projections.size})") {
                    if (projections.isNotEmpty() && changedProjections.size < projections.size) {
                        renderer.Action(
                            label = if (state.showAllEffectiveModels) "Show overridden only" else "Show all ${projections.size}",
                            onClick = { viewModel.setShowAllEffectiveModels(!state.showAllEffectiveModels) },
                            enabled = true,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                }
                if (projections.isEmpty()) {
                    UiText("No models in catalog.", UiTextRole.Supporting)
                } else if (visibleProjections.isEmpty()) {
                    UiText(
                        "No models changed by override rules. Choose Show all ${projections.size} to inspect every model.",
                        UiTextRole.Supporting,
                    )
                } else {
                    for (projection in visibleProjections) {
                        key(projection.effective.slug.value) {
                            EffectiveModelRow(projection)
                        }
                    }
                }
            }
        }

        // 5. Danger zone
        renderer.Section("Danger zone") {
            UiText(
                "Deleting this provider removes its stored credentials and model overrides.",
                UiTextRole.Supporting,
            )
            UiActions {
                renderer.Action(
                    label = "Delete provider",
                    onClick = { viewModel.requestDeleteProvider(provider.id) },
                    enabled = !state.detailUpdating,
                    autoFocus = false,
                    role = UiActionRole.Destructive,
                )
            }
        }
    }
}

@Composable
private fun EffectiveModelRow(projection: EffectiveModelProjection) {
    UiColumn {
        UiText(projection.effective.slug.value)
        UiText(projection.metricsSummary(), UiTextRole.Supporting)
        for (warning in projection.warnings) {
            UiText(warning.displayText(), UiTextRole.Error)
        }
    }
}

@Composable
public actual fun ProvidersSettingsDialogHost(
    viewModel: ProvidersSettingsViewModel,
    renderer: PasswordSettingsRenderer,
    loginAvailable: Boolean,
    frame: ProvidersDialogFrameSlot,
    footerFrame: ProvidersFooterDialogFrameSlot,
    usageResetFrame: ProvidersDialogFrameSlot,
) {
    val state by viewModel.state.collectAsState()
    val usageReset by viewModel.usageReset.collectAsState()
    if (state.closed) return

    when (val dialog = state.dialog) {
        ProvidersDialog.Hidden -> Unit
        is ProvidersDialog.AddApiKey -> key(viewModel, dialog.token) {
            AddApiKeyModal(
                dialog = dialog,
                renderer = renderer,
                viewModel = viewModel,
                frame = footerFrame,
            )
        }
        is ProvidersDialog.EditConnection -> key(viewModel, dialog.token) {
            EditConnectionModal(
                dialog = dialog,
                renderer = renderer,
                viewModel = viewModel,
                frame = frame,
            )
        }
        is ProvidersDialog.EditImageModel -> key(viewModel, dialog.token) {
            EditImageModelModal(
                dialog = dialog,
                renderer = renderer,
                viewModel = viewModel,
                frame = frame,
            )
        }
        is ProvidersDialog.AddExtraModel -> key(viewModel, dialog.token) {
            AddExtraModelModal(
                dialog = dialog,
                renderer = renderer,
                viewModel = viewModel,
                frame = frame,
            )
        }
        is ProvidersDialog.EditRule -> key(viewModel, dialog.token) {
            val entry = state.providerCatalogs.firstOrNull { it.provider.id == dialog.providerId }
            EditRuleModal(
                dialog = dialog,
                entry = entry,
                renderer = renderer,
                viewModel = viewModel,
                frame = footerFrame,
            )
        }
        is ProvidersDialog.DeleteProvider -> key(viewModel, dialog.token) {
            val dismiss = { if (!dialog.deleting) viewModel.dismissDialog(dialog.token) }
            frame("Delete provider", dismiss) {
                UiColumn {
                    UiText("Delete '${dialog.provider.label}'?")
                    UiProse(
                        "Session history stays available. Switch affected sessions and subagents to another provider before continuing. Session titles, web search, and image generation routed to this provider will be disabled.",
                        UiTextRole.Supporting,
                    )
                    dialog.error?.let { UiProse(it, UiTextRole.Error) }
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
        is ProvidersDialog.EditAcpClient -> key(viewModel, dialog.token) {
            val existingClient = dialog.draft.clientId?.let { id ->
                state.acpClients.firstOrNull { it.id == id }
            }
            EditAcpClientModal(
                dialog = dialog,
                existingClient = existingClient,
                environments = state.environments,
                renderer = renderer,
                viewModel = viewModel,
                frame = footerFrame,
            )
        }
        is ProvidersDialog.DeleteAcpClient -> key(viewModel, dialog.token) {
            val dismiss = { if (!dialog.deleting) viewModel.dismissDialog(dialog.token) }
            frame("Delete ACP client", dismiss) {
                UiColumn {
                    UiText("Delete ACP client '${dialog.client.name}'?")
                    UiText(
                        "Session history stays available. Switch affected sessions and subagents to another client or provider before continuing.",
                        UiTextRole.Supporting,
                    )
                    dialog.error?.let { UiProse(it, UiTextRole.Error) }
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

    usageReset?.let { child ->
        key(child) {
            UsageResetContent(child, usageResetFrame)
        }
    }
}

@Composable
private fun SettingsRenderer.CompactionChoice(
    protocol: ProviderProtocol,
    selected: CompactionStrategyKind,
    enabled: Boolean,
    onSelect: (CompactionStrategyKind) -> Unit,
) {
    val kinds = protocol.compactionKinds()
    Choice(
        fieldKey = ProvidersChoiceField.CompactionStrategy.name,
        label = "Compaction strategy",
        options = kinds.map { UiChoiceOption(it.name, it.settingsLabel()) },
        selectedKey = selected.name,
        onSelect = { picked -> kinds.firstOrNull { it.name == picked }?.let(onSelect) },
        enabled = enabled,
        supportingText = if (CompactionStrategyKind.RemoteV2 in kinds) {
            "Remote V2 encrypted compaction cannot migrate directly across providers and fails without automatic downgrade."
        } else null,
    )
}

@Composable
private fun AddApiKeyModal(
    dialog: ProvidersDialog.AddApiKey,
    renderer: PasswordSettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersFooterDialogFrameSlot,
) {
    val draft = dialog.draft
    val editable = !dialog.saving
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }
    val allowedCaps = draft.protocol.maxCapabilities()

    frame(
        "Add ${draft.protocol.displayLabel()} provider",
        dismiss,
        {
            UiActions {
                UiAction("Cancel", onClick = dismiss, enabled = editable)
                UiAction(
                    label = if (dialog.saving) "Saving…" else "Save",
                    onClick = { viewModel.saveAddApiKey(dialog.token) },
                    enabled = editable,
                    role = UiActionRole.Primary,
                )
            }
        },
    ) {
        UiColumn {
            renderer.TextField(
                token = "add-api-key-label-${dialog.token}",
                label = "Label",
                value = draft.label,
                autoFocus = true,
                onChange = { value ->
                    viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(label = value) }
                },
            )
            if (draft.protocol == ProviderProtocol.GeminiInteractions) {
                renderer.GeminiStorageChoice(draft.geminiStore, editable) { store ->
                    viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(geminiStore = store) }
                }
            } else renderer.TextField(
                token = "add-api-key-baseurl-${dialog.token}",
                label = "Base URL",
                value = draft.baseUrl,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(baseUrl = value) }
                },
            )
            renderer.PasswordField(
                token = "add-api-key-secret-${dialog.token}",
                label = "API key",
                value = draft.apiKey,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(apiKey = value) }
                },
            )
            renderer.Item(
                label = "Capabilities",
                supportingText = "At least one capability must remain enabled.",
                enabled = editable,
            ) {
                for (cap in ProviderCapability.entries) {
                    if (cap !in allowedCaps) continue
                    val checked = cap in draft.capabilities
                    renderer.InlineToggle(
                        label = cap.settingsLabel(),
                        contentDescription = "${cap.settingsLabel()} capability",
                        checked = checked,
                        onChange = { next ->
                            viewModel.updateAddApiKeyDraft(dialog.token) { cur ->
                                val updated = if (next) cur.capabilities + cap else cur.capabilities - cap
                                cur.copy(capabilities = updated)
                            }
                        },
                        enabled = editable && (!checked || draft.capabilities.size > 1),
                    )
                }
            }
            if (ProviderCapability.Llm in draft.capabilities) {
                renderer.CompactionChoice(draft.protocol, draft.compactionKind, editable) { kind ->
                    viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(compactionKind = kind) }
                }
                if (draft.compactionKind == CompactionStrategyKind.LocalSummary) {
                    renderer.TextField(
                        token = "add-api-key-summary-${dialog.token}",
                        label = "Summary model (optional)",
                        value = draft.summaryModel,
                        autoFocus = false,
                        onChange = { value ->
                            viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(summaryModel = value) }
                        },
                    )
                }
            }
            if (ProviderCapability.Image in draft.capabilities) {
                renderer.TextField(
                    token = "add-api-key-image-${dialog.token}",
                    label = "Image model (optional)",
                    value = draft.imageModel,
                    autoFocus = false,
                    onChange = { value ->
                        viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(imageModel = value) }
                    },
                )
            }
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

@Composable
private fun EditConnectionModal(
    dialog: ProvidersDialog.EditConnection,
    renderer: PasswordSettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val draft = dialog.draft
    val editable = !dialog.saving
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }
    val title = if (draft.protocol.isApiKey) "Edit connection" else "Rename provider"

    frame(title, dismiss) {
        UiColumn {
            renderer.TextField(
                token = "edit-conn-label-${dialog.token}-${dialog.expectedGeneration}",
                label = "Label",
                value = draft.label,
                autoFocus = true,
                onChange = { value ->
                    viewModel.updateConnectionDraft(dialog.token) { it.copy(label = value) }
                },
            )
            if (draft.protocol.isApiKey) {
                if (draft.protocol == ProviderProtocol.GeminiInteractions) {
                    renderer.GeminiStorageChoice(draft.geminiStore, editable) { store ->
                        viewModel.updateConnectionDraft(dialog.token) { it.copy(geminiStore = store) }
                    }
                } else renderer.TextField(
                    token = "edit-conn-baseurl-${dialog.token}-${dialog.expectedGeneration}",
                    label = "Base URL",
                    value = draft.baseUrl,
                    autoFocus = false,
                    onChange = { value ->
                        viewModel.updateConnectionDraft(dialog.token) { it.copy(baseUrl = value) }
                    },
                )
                renderer.PasswordField(
                    token = "edit-conn-apikey-${dialog.token}-${dialog.expectedGeneration}",
                    label = "API key (leave blank to keep current)",
                    value = draft.apiKey,
                    autoFocus = false,
                    onChange = { value ->
                        viewModel.updateConnectionDraft(dialog.token) { it.copy(apiKey = value) }
                    },
                )
            }
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                if (dialog.generationConflict) {
                    UiAction(
                        label = "Reload",
                        onClick = { viewModel.reloadDialog(dialog.token) },
                        enabled = editable,
                        role = UiActionRole.Secondary,
                    )
                }
                UiAction("Cancel", onClick = dismiss, enabled = editable)
                UiAction(
                    label = if (dialog.saving) "Saving…" else "Save",
                    onClick = { viewModel.saveConnectionDraft(dialog.token) },
                    enabled = editable,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

@Composable
private fun EditImageModelModal(
    dialog: ProvidersDialog.EditImageModel,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val editable = !dialog.saving
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }

    frame("Edit image model", dismiss) {
        UiColumn {
            renderer.TextField(
                token = "edit-image-model-${dialog.token}-${dialog.expectedGeneration}",
                label = "Image model (leave blank for default)",
                value = dialog.imageModel,
                autoFocus = true,
                onChange = { value -> viewModel.updateImageModelDraft(dialog.token, value) },
            )
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                if (dialog.generationConflict) {
                    UiAction(
                        label = "Reload",
                        onClick = { viewModel.reloadDialog(dialog.token) },
                        enabled = editable,
                        role = UiActionRole.Secondary,
                    )
                }
                UiAction("Cancel", onClick = dismiss, enabled = editable)
                UiAction(
                    label = if (dialog.saving) "Saving…" else "Save",
                    onClick = { viewModel.saveImageModel(dialog.token) },
                    enabled = editable,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

@Composable
private fun AddExtraModelModal(
    dialog: ProvidersDialog.AddExtraModel,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val editable = !dialog.saving
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }

    frame("Add extra model ID", dismiss) {
        UiColumn {
            renderer.TextField(
                token = "add-extra-model-${dialog.token}-${dialog.expectedGeneration}",
                label = "Model ID",
                value = dialog.modelId,
                autoFocus = true,
                onChange = { value -> viewModel.updateAddExtraModelDraft(dialog.token, value) },
            )
            UiText(
                "Exact model slug to append to this provider's base catalog. Wildcards (*) are not allowed.",
                UiTextRole.Supporting,
            )
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                if (dialog.generationConflict) {
                    UiAction(
                        label = "Reload",
                        onClick = { viewModel.reloadDialog(dialog.token) },
                        enabled = editable,
                        role = UiActionRole.Secondary,
                    )
                }
                UiAction("Cancel", onClick = dismiss, enabled = editable)
                UiAction(
                    label = if (dialog.saving) "Adding…" else "Add",
                    onClick = { viewModel.saveAddExtraModel(dialog.token) },
                    enabled = editable,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

@Composable
private fun EditRuleModal(
    dialog: ProvidersDialog.EditRule,
    entry: ProviderCatalogEntry?,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersFooterDialogFrameSlot,
) {
    val draft = dialog.draft
    val editable = !dialog.saving
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }
    val ruleIndex = dialog.ruleIndex
    val title = if (ruleIndex == null) "Add override rule" else "Edit override rule #${ruleIndex + 1}"
    val existingRules = dialog.baseRules

    frame(
        title,
        dismiss,
        {
            UiSplitActions(
                leading = {
                    if (ruleIndex != null) {
                        UiAction(
                            label = "Move up",
                            onClick = { viewModel.moveRuleInDialog(dialog.token, -1) },
                            enabled = editable && ruleIndex > 0,
                        )
                        UiAction(
                            label = "Move down",
                            onClick = { viewModel.moveRuleInDialog(dialog.token, 1) },
                            enabled = editable && ruleIndex < existingRules.lastIndex,
                        )
                        UiAction(
                            label = "Remove",
                            onClick = { viewModel.removeRuleInDialog(dialog.token) },
                            enabled = editable,
                            role = UiActionRole.Destructive,
                        )
                    }
                },
                trailing = {
                    if (dialog.generationConflict) {
                        UiAction(
                            label = "Reload",
                            onClick = { viewModel.reloadDialog(dialog.token) },
                            enabled = editable,
                            role = UiActionRole.Secondary,
                        )
                    }
                    UiAction("Cancel", onClick = dismiss, enabled = editable)
                    UiAction(
                        label = if (dialog.saving) "Saving…" else "Save",
                        onClick = { viewModel.saveRuleDraft(dialog.token) },
                        enabled = editable,
                        role = UiActionRole.Primary,
                    )
                },
            )
        },
    ) {
        UiColumn {
            renderer.TextField(
                token = "rule-pattern-${dialog.token}-${dialog.expectedGeneration}",
                label = "Pattern (exact slug or * wildcard)",
                value = draft.pattern,
                autoFocus = true,
                onChange = { value ->
                    viewModel.updateRuleDraft(dialog.token) { it.copy(pattern = value) }
                },
            )
            renderer.TextField(
                token = "rule-ctx-${dialog.token}-${dialog.expectedGeneration}",
                label = "Context window (e.g. 256k, 1m)",
                value = draft.contextWindowText,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateRuleDraft(dialog.token) { it.copy(contextWindowText = value) }
                },
            )
            if (draft.contextWindowText.isNotBlank()) {
                val parsed = parseHumanTokenCount(draft.contextWindowText)
                if (parsed != null) {
                    UiText("Parsed context window: ${parsed.groupedDecimal()} tokens", UiTextRole.Supporting)
                } else {
                    UiText("Invalid token count. Use a positive integer or decimal k/m suffix.", UiTextRole.Error)
                }
            }
            renderer.TextField(
                token = "rule-pct-${dialog.token}-${dialog.expectedGeneration}",
                label = "Usable % (1-100)",
                value = draft.usablePercentText,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateRuleDraft(dialog.token) { it.copy(usablePercentText = value) }
                },
            )
            if (draft.usablePercentText.isNotBlank()) {
                val parsed = draft.usablePercentText.trim().toLongOrNull()
                if (parsed == null || parsed !in 1L..100L) {
                    UiText("Usable % must be an integer between 1 and 100.", UiTextRole.Error)
                }
            }
            renderer.TextField(
                token = "rule-auto-${dialog.token}-${dialog.expectedGeneration}",
                label = "Auto-compaction limit (e.g. 200k)",
                value = draft.autoCompactionLimitText,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateRuleDraft(dialog.token) { it.copy(autoCompactionLimitText = value) }
                },
            )
            if (draft.autoCompactionLimitText.isNotBlank()) {
                val parsed = parseHumanTokenCount(draft.autoCompactionLimitText)
                if (parsed != null) {
                    UiText("Parsed auto-compaction limit: ${parsed.groupedDecimal()} tokens", UiTextRole.Supporting)
                } else {
                    UiText("Invalid token count. Use a positive integer or decimal k/m suffix.", UiTextRole.Error)
                }
            }

            // Live match & before -> after preview against baseModels
            if (entry != null) {
                RuleLivePreviewSection(
                    entry = entry,
                    baseRules = dialog.baseRules,
                    ruleIndex = ruleIndex,
                    draft = draft,
                )
            }

            dialog.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

@Composable
private fun RuleLivePreviewSection(
    entry: ProviderCatalogEntry,
    baseRules: List<ProviderModelOverrideRule>,
    ruleIndex: Int?,
    draft: RuleDraft,
) {
    val trimmedPattern = draft.pattern.trim()
    val baseModels = entry.baseModels
    val matchedBase = if (trimmedPattern.isEmpty()) {
        emptyList()
    } else {
        baseModels.filter { matchesModelPattern(trimmedPattern, it.slug.value) }
    }
    UiText("Live preview (${matchedBase.size}/${baseModels.size} matched)", UiTextRole.Title)
    if (trimmedPattern.isEmpty()) {
        UiText("Enter a pattern to preview matching models.", UiTextRole.Supporting)
        return
    }
    if (matchedBase.isEmpty()) {
        UiText("Matches 0 models in this provider's base catalog.", UiTextRole.Supporting)
        return
    }

    val baselineRules = if (ruleIndex != null && ruleIndex in baseRules.indices) {
        baseRules.filterIndexed { idx, _ -> idx != ruleIndex }
    } else {
        baseRules
    }
    val draftRule = tryBuildPreviewRule(draft)
    val previewRules = if (draftRule == null) {
        null
    } else if (ruleIndex != null && ruleIndex in baseRules.indices) {
        baseRules.toMutableList().apply { set(ruleIndex, draftRule) }
    } else {
        baseRules + draftRule
    }

    for (base in matchedBase) {
        key(base.slug.value) {
            if (previewRules == null) {
                UiText(base.slug.value, UiTextRole.Supporting)
            } else {
                val before = projectEffectiveModel(
                    baseModel = base,
                    rules = baselineRules,
                    builtInCatalog = entry.provider.protocol.builtInModels(),
                )
                val after = projectEffectiveModel(
                    baseModel = base,
                    rules = previewRules,
                    builtInCatalog = entry.provider.protocol.builtInModels(),
                )
                UiText("${base.slug.value}: ${formatProjectionDiff(before, after)}")
                for (warning in after.warnings) {
                    UiText(warning.displayText(), UiTextRole.Error)
                }
            }
        }
    }
}

@Composable
private fun EditAcpClientModal(
    dialog: ProvidersDialog.EditAcpClient,
    existingClient: AcpClientConfig?,
    environments: List<EnvironmentDescriptor>,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersFooterDialogFrameSlot,
) {
    val draft = dialog.draft
    val editable = !dialog.saving && !dialog.probing
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }
    val title = if (draft.isNew) {
        "Add ACP client"
    } else {
        "ACP client: ${draft.name.ifBlank { draft.clientId.orEmpty() }}"
    }

    frame(
        title,
        dismiss,
        {
            UiSplitActions(
                leading = {
                    if (existingClient != null) {
                        UiAction(
                            label = "Delete",
                            onClick = { viewModel.requestDeleteAcpClient(existingClient.id) },
                            enabled = editable,
                            role = UiActionRole.Destructive,
                        )
                    }
                },
                trailing = {
                    UiAction("Cancel", onClick = dismiss, enabled = !dialog.saving)
                    UiAction(
                        label = if (dialog.saving) "Saving…" else "Save",
                        onClick = { viewModel.saveAcpClientDraft(dialog.token) },
                        enabled = editable,
                        role = UiActionRole.Primary,
                    )
                },
            )
        },
    ) {
        UiColumn {
            if (existingClient != null) {
                val envLabel = existingClient.environmentName.ifBlank { existingClient.environmentId }
                UiText(
                    "$envLabel (${existingClient.environmentConnectivityLabel()})",
                    UiTextRole.Supporting,
                )
            }
            renderer.TextField(
                token = "acp-name-${dialog.token}",
                label = "Name",
                value = draft.name,
                autoFocus = true,
                onChange = { value ->
                    viewModel.updateAcpClientDraft(dialog.token) { it.copy(name = value) }
                },
            )
            val envOptions = buildList {
                for (env in environments.filter { !draft.isNew || it.status == EnvironmentStatus.Online }) {
                    add(UiChoiceOption(env.environmentId.value, env.settingsDisplayLabel()))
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
                onSelect = { envId ->
                    viewModel.updateAcpClientDraft(dialog.token) { it.copy(environmentId = envId) }
                },
                enabled = editable && draft.isNew && envOptions.isNotEmpty(),
                supportingText = when {
                    !draft.isNew -> "To change the environment, add a new ACP client."
                    envOptions.isEmpty() -> "Connect an execution environment in Settings first."
                    else -> null
                },
            )
            renderer.TextField(
                token = "acp-cmd-${dialog.token}",
                label = "Command",
                value = draft.command,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateAcpClientDraft(dialog.token) { it.copy(command = value) }
                },
            )
            if (!draft.isNew) {
                UiText("Command and argument changes apply on the next connection.", UiTextRole.Supporting)
            }
            renderer.TextField(
                token = "acp-args-${dialog.token}",
                label = "Arguments (space-separated or JSON array)",
                value = draft.argsText,
                autoFocus = false,
                onChange = { value ->
                    viewModel.updateAcpClientDraft(dialog.token) { it.copy(argsText = value) }
                },
            )
            draft.argsError?.let { UiProse(it, UiTextRole.Error) }
            UiText(
                "Use space-separated args, or a JSON string array such as [\"--flag\", \"hello world\"] for spaces, empty strings, or values starting with '['.",
                UiTextRole.Supporting,
            )
            AcpPrivilegeWarning(draft.parsedArgs.orEmpty())

            val launchChanged = draft.hasUnsavedLaunchChanges(existingClient)
            val visibleCachedOptions = draft.visibleCachedConfigOptions(existingClient)
            if (existingClient != null) {
                renderer.SectionHeader("Probed options") {
                    renderer.Action(
                        label = if (dialog.probing) "Probing…" else "Probe options",
                        onClick = { viewModel.probeAcpClientOptions(existingClient.id) },
                        enabled = editable && existingClient.online && !launchChanged,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
                when {
                    launchChanged -> UiText(
                        "Save command and argument changes before probing options.",
                        UiTextRole.Supporting,
                    )
                    !existingClient.online -> UiText(
                        "Environment is offline; connect it to probe live options.",
                        UiTextRole.Supporting,
                    )
                }
                dialog.probeError?.let { UiProse(it, UiTextRole.Error) }
            }

            UiText("Default config options", UiTextRole.Title)
            val cachedIds = visibleCachedOptions.map { it.id }.toSet()
            for (option in visibleCachedOptions) {
                key(option.id) {
                    val savedValue = draft.defaults[option.id]
                    val choiceOptions = buildList {
                        add(UiChoiceOption("", "Agent default"))
                        option.options.forEach { choice ->
                            add(UiChoiceOption("value:${choice.value}", choice.name.ifBlank { choice.value }))
                        }
                        if (savedValue != null && option.options.none { it.value == savedValue }) {
                            add(UiChoiceOption("value:$savedValue", option.displayValue(savedValue)))
                        }
                    }
                    renderer.Choice(
                        fieldKey = "$ProvidersAcpDefaultChoicePrefix${option.id}",
                        label = option.name.ifBlank { option.id },
                        options = choiceOptions,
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

            dialog.error?.let { UiProse(it, UiTextRole.Error) }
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

private fun buildSummaryModelOptions(
    entry: ProviderCatalogEntry,
    selected: OpenAiModelId?,
): List<UiChoiceOption> = buildList {
    add(UiChoiceOption("", "Session model"))
    val seen = LinkedHashSet<String>()
    for (model in entry.models) {
        if (seen.add(model.slug.value)) {
            val usable = entry.provider.protocol != ProviderProtocol.DeepSeekResponses ||
                entry.chooseResponses(model = model.slug) != null
            add(UiChoiceOption(model.slug.value, model.displayName.ifBlank { model.slug.value }, enabled = usable))
        }
    }
    if (selected != null && seen.add(selected.value)) {
        add(UiChoiceOption(selected.value, selected.value, enabled = entry.provider.protocol != ProviderProtocol.DeepSeekResponses))
    }
}

private fun ProviderSummary.overviewIdentity(): String = when (protocol) {
    ProviderProtocol.ChatGptOAuth -> oauthIdentityLabel()
    ProviderProtocol.CodexApi, ProviderProtocol.DeepSeekResponses -> extractUrlHost(baseUrl) ?: protocol.displayLabel()
    ProviderProtocol.GeminiInteractions -> "Official Google API"
}

@Composable
private fun SettingsRenderer.GeminiStorageChoice(store: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Item(label = "Google interaction storage", supportingText = GeminiStorageDisclosure, enabled = enabled) {
        InlineToggle(
            label = "Store interactions at Google",
            contentDescription = "Store interactions at Google",
            checked = store,
            onChange = onChange,
            enabled = enabled,
        )
    }
}

private fun ProviderSummary.overviewBadge(entry: ProviderCatalogEntry): String {
    if (health == ProviderHealth.RefreshFailed) return "Refresh failed"
    if (ProviderCapability.Llm in capabilities && entry.catalogStatus.lastAttempt?.succeeded == false) {
        return "Refresh failed"
    }
    return protocol.displayLabel()
}

private fun ProviderSummary.overviewBadgeTone(entry: ProviderCatalogEntry): UiBadgeTone =
    if (health == ProviderHealth.RefreshFailed ||
        (ProviderCapability.Llm in capabilities && entry.catalogStatus.lastAttempt?.succeeded == false)
    ) {
        UiBadgeTone.Error
    } else {
        UiBadgeTone.Neutral
    }

private fun ProviderSummary.oauthIdentityLabel(): String {
    val identity = email ?: accountId ?: "Signed in"
    return planType?.rawValue?.let { "$identity ($it)" } ?: identity
}

internal fun extractUrlHost(url: String?): String? {
    val trimmed = url?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val afterScheme = trimmed.substringAfter("://", missingDelimiterValue = trimmed)
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val hostPort = authority.substringAfterLast('@')
    if (hostPort.isEmpty()) return null
    return if (hostPort.startsWith('[')) {
        val end = hostPort.indexOf(']')
        if (end >= 0) hostPort.substring(0, end + 1) else hostPort
    } else {
        hostPort.substringBefore(':')
    }.takeIf(String::isNotEmpty)
}

private fun ProviderModelOverrideRule.naturalSummary(): String = buildList {
    contextWindow?.let { add("Context ${it.groupedDecimal()}") }
    effectiveContextWindowPercent?.let { add("usable $it%") }
    autoCompactionTokenLimit?.let { add("auto-compact ${it.groupedDecimal()}") }
}.joinToString("; ")

private fun EffectiveModelProjection.metricsSummary(): String {
    val ctx = contextWindow?.groupedDecimal() ?: "unknown"
    val usable = effectiveContextWindow?.groupedDecimal() ?: "unknown"
    val compact = compactionThreshold?.groupedDecimal() ?: "none"
    return "Context $ctx (${contextWindowSource.displayLabel()}); usable $usable ($effectiveContextWindowPercent%, ${effectiveContextWindowPercentSource.displayLabel()}); auto-compact $compact (${autoCompactionTokenLimitSource.displayLabel()})"
}

private fun formatProjectionDiff(
    before: EffectiveModelProjection,
    after: EffectiveModelProjection,
): String {
    val changes = buildList {
        if (before.contextWindow != after.contextWindow) {
            add("Context ${before.contextWindow.formatTokens()} -> ${after.contextWindow.formatTokens()}")
        }
        if (before.effectiveContextWindowPercent != after.effectiveContextWindowPercent ||
            before.effectiveContextWindow != after.effectiveContextWindow) {
            add(
                "usable ${before.effectiveContextWindow.formatTokens()} (${before.effectiveContextWindowPercent}%) -> ${after.effectiveContextWindow.formatTokens()} (${after.effectiveContextWindowPercent}%)",
            )
        }
        if (before.compactionThreshold != after.compactionThreshold) {
            add("auto-compact ${before.compactionThreshold.formatTokens()} -> ${after.compactionThreshold.formatTokens()}")
        }
    }
    return if (changes.isNotEmpty()) {
        changes.joinToString("; ")
    } else {
        "No effective change (Context ${after.contextWindow.formatTokens()}; usable ${after.effectiveContextWindow.formatTokens()}; auto-compact ${after.compactionThreshold.formatTokens()})"
    }
}

private fun tryBuildPreviewRule(draft: RuleDraft): ProviderModelOverrideRule? {
    val pattern = draft.pattern.trim().takeIf(String::isNotEmpty) ?: return null
    val ctx = if (draft.contextWindowText.isBlank()) null else parseHumanTokenCount(draft.contextWindowText) ?: return null
    val pct = if (draft.usablePercentText.isBlank()) null else {
        draft.usablePercentText.trim().toLongOrNull()?.takeIf { it in 1L..100L } ?: return null
    }
    val auto = if (draft.autoCompactionLimitText.isBlank()) null else parseHumanTokenCount(draft.autoCompactionLimitText) ?: return null
    if (ctx == null && pct == null && auto == null) return null
    return ProviderModelOverrideRule(
        pattern = pattern,
        contextWindow = ctx,
        effectiveContextWindowPercent = pct,
        autoCompactionTokenLimit = auto,
    )
}

private fun ModelFieldSource.displayLabel(): String = when (this) {
    is ModelFieldSource.Rule -> "rule #${index + 1}"
    ModelFieldSource.Base -> "base"
}

private fun ModelOverrideWarning.displayText(): String = when (this) {
    ModelOverrideWarning.RaisedAboveCatalog -> "Warning: Raises above catalog context window."
    ModelOverrideWarning.AutoLimitCappedAtNinetyPercent -> "Warning: Capped at 90% of resolved context window."
    ModelOverrideWarning.UsableWindowBelowAutoLimit -> "Warning: Usable window < auto-compact threshold."
}

private fun Long?.formatTokens(): String = this?.groupedDecimal() ?: "none"

private fun Long.groupedDecimal(): String {
    val raw = toString()
    val sign = raw.takeWhile { it == '-' }
    val digits = raw.removePrefix(sign)
    return sign + digits.reversed().chunked(3).joinToString(",").reversed()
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
