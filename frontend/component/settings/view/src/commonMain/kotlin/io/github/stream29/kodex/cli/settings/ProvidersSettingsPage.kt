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
import io.github.stream29.kodex.acp.contract.isAgyCommand
import io.github.stream29.kodex.app.accountusage.AccountUsageState
import io.github.stream29.kodex.app.providerssettings.CompactionStrategyKind
import io.github.stream29.kodex.app.providerssettings.ProviderConnectionTestState
import io.github.stream29.kodex.app.providerssettings.ProviderColumnKey
import io.github.stream29.kodex.app.providerssettings.ProviderColumnStatus
import io.github.stream29.kodex.app.providerssettings.ProviderConfigColumn
import io.github.stream29.kodex.app.providerssettings.ProvidersDialog
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsState
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.ParsedRuleDraft
import io.github.stream29.kodex.app.providerssettings.RuleDraft
import io.github.stream29.kodex.app.providerssettings.parseRuleDraft
import io.github.stream29.kodex.app.providerssettings.compactionKinds
import io.github.stream29.kodex.app.settings.contract.displayLabel
import io.github.stream29.kodex.app.providerssettings.formatAcpClientArgs
import io.github.stream29.kodex.app.runtimeconfiguration.projectAcpClientDefaults
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.GeminiStorageDisclosure
import io.github.stream29.kodex.app.settings.contract.baseCatalogRows
import io.github.stream29.kodex.app.settings.contract.canRefreshCatalog
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.app.settings.contract.webSearchUnavailableReason
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiSplitActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.cli.accountusage.AccountUsageContent
import io.github.stream29.kodex.cli.accountusage.AcpAccountUsageContent
import io.github.stream29.kodex.cli.accountusage.groupedDecimal
import io.github.stream29.kodex.cli.modelcatalog.ModelCatalogStatusContent
import io.github.stream29.kodex.cli.usagereset.UsageResetContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.CompactionBudget
import io.github.stream29.kodex.openai.CompactionConstraint
import io.github.stream29.kodex.openai.CompactionRequestSource
import io.github.stream29.kodex.openai.EffectiveModelProjection
import io.github.stream29.kodex.openai.MaxEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.MinEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelFieldSource
import io.github.stream29.kodex.openai.ModelOverrideClearableField
import io.github.stream29.kodex.openai.ModelOverrideMemberAction
import io.github.stream29.kodex.openai.ModelOverrideWarning
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.projectCatalogModelRow
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.matchesModelPattern

@Composable
public actual fun ProvidersSettingsPage(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
    transferAction: ResourceScopeTransferAction?,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    key(viewModel, state.tab) {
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
                        transferAction = transferAction,
                    )
                }
            }
            is ProvidersRoute.AcpClientDetail -> {
                val client = state.acpClients.firstOrNull { it.id == route.clientId }
                if (client != null) AcpClientDetailContent(client, state, renderer, viewModel, transferAction)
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
    if (state.tab == ResourcesTab.Acp) {
        AcpClientsOverview(state, renderer, viewModel)
        return
    }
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
        renderer.SectionHeader("Providers") {
            if (state.canWrite) renderer.ActionMenu(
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
        if (state.canWrite && !loginAvailable) {
            UiText("ChatGPT OAuth sign-in is unavailable in this host.", UiTextRole.Supporting)
        }
        if (state.providerCatalogs.isEmpty() && state.platformLabels.isEmpty()) {
            UiText("No providers configured.", UiTextRole.Supporting)
        } else {
            for (entry in state.providerCatalogs) {
                val provider = entry.provider
                key(provider.id) {
                    renderer.Entry(
                        label = provider.label,
                        supportingText = if (provider.readOnly) "Read-only" else provider.overviewIdentity(),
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

        if (state.platformLabels.isNotEmpty()) {
            renderer.Section("Platform (Read-only)") {
                for (label in state.platformLabels) {
                    renderer.Item(label = label, supportingText = null, enabled = false) {
                        UiText("Connected", UiTextRole.Supporting)
                    }
                }
            }
        }
    }
}

@Composable
private fun AcpClientsOverview(
    state: ProvidersSettingsState,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
) {
    UiColumn {
        renderer.SectionHeader("ACP clients") {
            if (state.canWrite) renderer.Action(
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
                        supportingText = if (client.readOnly || !state.canWrite) envLabel else "$envLabel: ${client.command}",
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
    }
}

@Composable
private fun AcpClientDetailContent(
    client: AcpClientConfig,
    state: ProvidersSettingsState,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    transferAction: ResourceScopeTransferAction?,
) {
    UiColumn {
        if (client.readOnly || !state.canWrite) {
            UiText(client.environmentName.ifBlank { client.environmentId })
            UiText(if (client.online) "Online" else "Offline", UiTextRole.Supporting)
            return@UiColumn
        }
        renderer.Section("Connection") {
            val environment = client.environmentName.ifBlank { client.environmentId }
            UiProse("Environment: $environment (${if (client.online) "Online" else "Offline"})")
            UiProse("Command: ${client.command}")
            UiProse("Arguments: ${formatAcpClientArgs(client.args).ifEmpty { "none" }}")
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
            val isAgy = isAgyCommand(client.command)
            val projection = remember(client.cachedConfigOptions, client.defaults, isAgy) {
                projectAcpClientDefaults(
                    options = client.cachedConfigOptions,
                    defaults = client.defaults,
                    isAgy = isAgy,
                )
            }
            if (projection.dimensions.isEmpty() && projection.unknownDefaults.isEmpty()) {
                val hint = if (client.cachedConfigOptions.isEmpty()) {
                    "No options cached. Probe options to discover what this client supports."
                } else {
                    "No selectable options cached for this client."
                }
                UiText(hint, UiTextRole.Supporting)
            }
            projection.dimensions.forEach { dimension ->
                val selected = dimension.choices.firstOrNull { it.selected }
                val valueText = selected?.label ?: "Follow client"
                val suffix = if (dimension.outOfTable) " (not in cached options)" else ""
                UiProse("${dimension.fieldLabel}: $valueText$suffix")
            }
            projection.unknownDefaults.forEach { unknown ->
                val detail = if (unknown.disabledForAgy) "disabled for agy" else "not in cached options"
                UiProse("${unknown.label} ($detail)")
            }
        }
        renderer.Section("Danger zone") {
            UiActions {
                transferAction?.labelFor(client.owner)?.let { transferLabel ->
                    UiAction(
                        transferLabel,
                        role = UiActionRole.Secondary,
                        onClick = { transferAction.request(client.name, ResourceRef.AcpClient(client.id), client.owner) },
                    )
                }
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
    transferAction: ResourceScopeTransferAction?,
) {
    val provider = entry.provider
    val gemini = provider.protocol == ProviderProtocol.GeminiInteractions
    val testState = state.testStates[provider.id]
    val refreshState = state.catalogRefreshStates[provider.id]
    val llmEnabled = ProviderCapability.Llm in provider.capabilities
    val searchEnabled = ProviderCapability.WebSearch in provider.capabilities
    val imageEnabled = ProviderCapability.Image in provider.capabilities

    UiColumn {
        if (provider.readOnly || !state.canWrite) {
            renderer.Section("Connection (Read-only)") {
                UiText(provider.protocol.displayLabel())
                UiText(if (provider.health == ProviderHealth.Active) "Connected" else "Refresh failed")
                if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
                    AccountUsageContent(AccountUsageState(usage = state.detailUsage), onRefresh = null, onUseReset = null)
                }
            }
            if (llmEnabled) renderer.Section("Compaction") {
                UiText(provider.compactionStrategy.toKind().settingsLabel())
            }
            return@UiColumn
        }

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
                ProviderProtocol.GeminiInteractions, ProviderProtocol.CodexApi, ProviderProtocol.DeepSeekResponses -> {
                    UiText("Protocol: ${provider.protocol.displayLabel()}", UiTextRole.Supporting)
                    UiText("Base URL: ${provider.baseUrl ?: "(not set)"}")
                    UiText("API key: ${provider.apiKeyMasked ?: "(not set)"}")
                    if (gemini) {
                        UiText("Remote interaction storage: ${if (provider.geminiStore == true) "On" else "Off"}")
                        UiProse(GeminiStorageDisclosure, UiTextRole.Supporting)
                    } else when (testState) {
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
                    if (!gemini) UiText(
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
                        if (!gemini) renderer.Action(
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

        val kinds = if (llmEnabled) provider.protocol.compactionKinds() else emptyList()
        if (kinds.size > 1) {
            renderer.Section("Compaction") {
                renderer.CompactionChoice(
                    kinds = kinds,
                    selected = provider.compactionStrategy.toKind(),
                    enabled = !state.detailUpdating,
                ) { kind -> viewModel.setProviderCompactionKind(provider.id, kind) }
            }
        }

        // 4. The catalog is shared; extras, overrides and generation models are LLM-only.
        if (llmEnabled || searchEnabled) {
            renderer.Section("Models") {
                val baseRows = entry.baseCatalogRows
                val responseProtocol = provider.protocol.responsesProtocol
                val (projections, changedProjections, ruleMatchCounts) = remember(
                    baseRows,
                    provider.modelOverrides,
                    responseProtocol,
                    entry.extraModelMetadata,
                ) {
                    val ruleMatchCounts = IntArray(provider.modelOverrides.size)
                    val projections = ArrayList<EffectiveModelEntry>(baseRows.size)
                    val changedProjections = mutableListOf<EffectiveModelEntry>()
                    for (row in baseRows) {
                        val effortBlocked = row.source == ModelCatalogRowSource.Configured &&
                            entry.extraModelMetadata[row.model.slug]?.effortBlocked == true
                        val projection = projectCatalogModelRow(
                            baseModel = row.model,
                            source = row.source,
                            protocol = responseProtocol,
                            rules = provider.modelOverrides,
                            effortBlocked = effortBlocked,
                        )
                        val item = EffectiveModelEntry(row.source, projection)
                        projections += item
                        for (ruleIndex in projection.matchedRuleIndices) {
                            ruleMatchCounts[ruleIndex]++
                        }
                        if (projection.hasOverrideChange) {
                            changedProjections += item
                        }
                    }
                    Triple(projections, changedProjections, ruleMatchCounts)
                }
                val activeExtraCount = projections.count {
                    it.source == ModelCatalogRowSource.Configured && !it.projection.disabled
                }
                val extraStatus = state.columnStatuses[ProviderColumnKey(provider.id, ProviderConfigColumn.ExtraModelIds)]
                val overridesStatus = state.columnStatuses[ProviderColumnKey(provider.id, ProviderConfigColumn.ModelOverrides)]
                val extraEditable = !state.detailUpdating && extraStatus == null
                val overridesEditable = !state.detailUpdating && overridesStatus == null
                val disabledIds = projections.filter { it.projection.disabled }.mapTo(hashSetOf()) { it.projection.base.slug }
                ModelCatalogStatusContent(
                    status = entry.catalogStatus,
                    refreshState = refreshState,
                    gemini = gemini,
                    connected = entry.canRefreshCatalog,
                    activeExtraModelCount = activeExtraCount,
                    onRefresh = { viewModel.refreshProviderModels(provider.id) },
                )
                if (searchEnabled) {
                    UiText("Web search: ${entry.searchDescription()}", UiTextRole.Supporting)
                }
                if (!llmEnabled) return@Section
                UiProse(
                    "Shared setting: each save replaces the full column (extraModelIds or modelOverrides). " +
                        "Overrides and user-configured IDs are unverified and may fail upstream or incur charges.",
                    UiTextRole.Supporting,
                )
                renderer.SectionHeader("Extra model IDs") {
                    renderer.Action(
                        label = "+ Add model ID",
                        onClick = { viewModel.openAddExtraModel(provider.id) },
                        enabled = extraEditable,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
                extraStatus?.let { status ->
                    ProviderColumnStatusBanner(
                        status = status,
                        visibleExtraModelIds = provider.extraModelIds,
                        visibleModelOverrides = provider.modelOverrides,
                        onAcceptVisible = {
                            viewModel.acceptVisibleProviderColumn(provider.id, ProviderConfigColumn.ExtraModelIds)
                        },
                    )
                }
                if (provider.extraModelIds.isEmpty()) {
                    UiText(
                        if (gemini) {
                            "No extra model IDs configured. Add exact single-segment model slugs not listed by Google."
                        } else {
                            "No extra model IDs configured. Add exact model slugs not returned by /models."
                        },
                        UiTextRole.Supporting,
                    )
                } else {
                    val remoteSlugs = entry.remoteModels.mapTo(hashSetOf()) { it.slug }
                    val effectiveExtras = entry.effectiveExtraModelIds?.toSet()
                    for (modelId in provider.extraModelIds) {
                        key(modelId.value) {
                            val supporting = when {
                                !entry.isLlmCatalogConnected ->
                                    "Inactive: provider catalog is not connected."
                                modelId in remoteSlugs ->
                                    "Suppressed by remote catalog row (remote metadata takes precedence)."
                                effectiveExtras != null && modelId in effectiveExtras && modelId in disabledIds ->
                                    "Disabled by override rule (member=disable)."
                                effectiveExtras != null && modelId in effectiveExtras -> when (provider.protocol) {
                                    ProviderProtocol.GeminiInteractions ->
                                        "Active user-configured model (unverified): server default or a listed thinking level. Requests may fail or incur charges."
                                    ProviderProtocol.DeepSeekResponses ->
                                        "Active user-configured model (unverified): standard routing only; explicit reasoning effort required; requests may fail or incur charges."
                                    else ->
                                        "Active user-configured model (unverified): Medium or a listed effort, standard routing only. Requests may fail or incur charges."
                                }
                                gemini ->
                                    "Suppressed: listed in Google's model catalog without candidate eligibility or occupied as a resource name."
                                else ->
                                    "Suppressed by provider catalog."
                            }
                            renderer.Item(
                                label = modelId.value,
                                supportingText = supporting,
                                enabled = extraEditable,
                            ) {
                                renderer.Action(
                                    label = "Remove",
                                    onClick = { viewModel.removeExtraModelId(provider.id, modelId) },
                                    enabled = extraEditable,
                                    autoFocus = false,
                                    role = UiActionRole.Destructive,
                                )
                            }
                        }
                    }
                }
                // Override rules
                renderer.SectionHeader("Override rules") {
                    renderer.Action(
                        label = "+ Add rule",
                        onClick = { viewModel.openAddRule(provider.id) },
                        enabled = overridesEditable,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
                overridesStatus?.let { status ->
                    ProviderColumnStatusBanner(
                        status = status,
                        visibleExtraModelIds = provider.extraModelIds,
                        visibleModelOverrides = provider.modelOverrides,
                        onAcceptVisible = {
                            viewModel.acceptVisibleProviderColumn(provider.id, ProviderConfigColumn.ModelOverrides)
                        },
                    )
                }
                if (provider.modelOverrides.isEmpty()) {
                    UiText(
                        "No override rules configured. Rules match exact slugs or * wildcards (or literal) in order; later rules win.",
                        UiTextRole.Supporting,
                    )
                } else {
                    UiText(
                        "Rules apply in order (later rules win). Select a rule to edit, reorder, or remove.",
                        UiTextRole.Supporting,
                    )
                    provider.modelOverrides.forEachIndexed { index, rule ->
                        key("${index}:${rule.literal}:${rule.pattern}") {
                            val matchedCount = ruleMatchCounts[index]
                            val label = if (rule.literal) "${rule.pattern} [literal]" else rule.pattern
                            renderer.Entry(
                                label = label,
                                supportingText = rule.naturalSummary(),
                                trailingText = "#${index + 1} ($matchedCount/${baseRows.size})",
                                trailingTone = UiBadgeTone.Neutral,
                                enabled = overridesEditable,
                                autoFocus = false,
                                trailingActions = null,
                            ) {
                                viewModel.openEditRule(provider.id, index)
                            }
                        }
                    }
                }

                // Effective models preview
                val canFilter = changedProjections.isNotEmpty() && changedProjections.size < projections.size
                val visibleProjections = if (canFilter && !state.showAllEffectiveModels) changedProjections else projections

                renderer.SectionHeader("Effective models (${projections.size})") {
                    if (canFilter) {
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
                    UiText(
                        if (!entry.isLlmCatalogConnected) {
                            "Provider catalog is not connected."
                        } else {
                            "No effective models in catalog (remote catalog is empty and no active extra model IDs)."
                        },
                        UiTextRole.Supporting,
                    )
                } else {
                    for (item in visibleProjections) {
                        key(item.projection.effective.slug.value) {
                            EffectiveModelRow(item, provider)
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
                transferAction?.labelFor(provider.owner)?.let { transferLabel ->
                    renderer.Action(
                        label = transferLabel,
                        onClick = { transferAction.request(provider.label, ResourceRef.Provider(provider.id), provider.owner) },
                        enabled = !state.detailUpdating,
                        autoFocus = false,
                        role = UiActionRole.Secondary,
                    )
                }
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

private data class EffectiveModelEntry(
    val source: ModelCatalogRowSource,
    val projection: EffectiveModelProjection,
)

@Composable
private fun ProviderColumnStatusBanner(
    status: ProviderColumnStatus,
    visibleExtraModelIds: List<io.github.stream29.kodex.openai.OpenAiModelId>,
    visibleModelOverrides: List<ProviderModelOverrideRule>,
    onAcceptVisible: () -> Unit,
) {
    UiColumn {
        when (status) {
            is ProviderColumnStatus.ReceiptMismatch -> {
                UiProse(
                    "The last saved receipt differs from the currently visible G95 value " +
                        "(the feed may lag or another writer updated this column).",
                    UiTextRole.Error,
                )
                when (status.column) {
                    ProviderConfigColumn.ExtraModelIds -> {
                        val ack = status.acknowledgedExtraModelIds?.let { ids ->
                            ids.joinToString { it.value }.ifEmpty { "(empty)" }
                        } ?: "(unavailable)"
                        val vis = visibleExtraModelIds.joinToString { it.value }.ifEmpty { "(empty)" }
                        UiProse("Acknowledged: $ack\nVisible: $vis", UiTextRole.Supporting)
                    }
                    ProviderConfigColumn.ModelOverrides -> {
                        UiProse(
                            formatModelOverridesMismatch(
                                acknowledged = status.acknowledgedModelOverrides,
                                visible = visibleModelOverrides,
                            ),
                            UiTextRole.Supporting,
                        )
                    }
                }
            }
            is ProviderColumnStatus.Unconfirmed -> {
                UiProse(status.message, UiTextRole.Error)
            }
        }
        UiActions {
            UiAction(
                label = "Use current visible column",
                onClick = onAcceptVisible,
                enabled = true,
            )
        }
    }
}

private fun formatModelOverridesMismatch(
    acknowledged: List<ProviderModelOverrideRule>?,
    visible: List<ProviderModelOverrideRule>,
): String {
    val ackText = acknowledged?.formatOverridesBlock() ?: " (unavailable)"
    val visText = visible.formatOverridesBlock()
    return "Acknowledged:$ackText\nVisible:$visText"
}

private fun List<ProviderModelOverrideRule>.formatOverridesBlock(): String =
    if (isEmpty()) {
        " (empty)"
    } else {
        buildString {
            this@formatOverridesBlock.forEachIndexed { index, rule ->
                append("\n  #")
                append(index + 1)
                append(' ')
                append(rule.mismatchSummary())
            }
        }
    }

private fun ProviderModelOverrideRule.mismatchSummary(): String {
    val mode = if (literal) "literal" else "glob"
    val escapedPattern = buildString(pattern.length + 2) {
        append('"')
        for (ch in pattern) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
    val summary = naturalSummary()
    return if (summary.isEmpty()) "[$mode] $escapedPattern" else "[$mode] $escapedPattern -> $summary"
}

@Composable
private fun EffectiveModelRow(item: EffectiveModelEntry, provider: ProviderSummary) {
    val projection = item.projection
    val sourceTag = when (item.source) {
        ModelCatalogRowSource.Remote -> if (projection.disabled) "remote, disabled" else "remote"
        ModelCatalogRowSource.Configured ->
            if (projection.disabled) "user-configured, unverified, disabled" else "user-configured, unverified"
    }
    UiColumn {
        UiText("${projection.effective.settingsModelLabel()} [$sourceTag]")
        UiProse(projection.metricsSummary(provider), UiTextRole.Supporting)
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
            val entry = state.providerCatalogs.firstOrNull { it.provider.id == dialog.providerId }
            AddExtraModelModal(
                dialog = dialog,
                entry = entry,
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
    kinds: List<CompactionStrategyKind>,
    selected: CompactionStrategyKind,
    enabled: Boolean,
    onSelect: (CompactionStrategyKind) -> Unit,
) {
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
private fun ProviderDialogActions(
    saving: Boolean,
    label: String,
    busyLabel: String,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    UiAction("Cancel", onClick = onCancel, enabled = !saving)
    UiAction(
        label = if (saving) busyLabel else label,
        onClick = onSave,
        enabled = !saving,
        role = UiActionRole.Primary,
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
    val gemini = draft.protocol == ProviderProtocol.GeminiInteractions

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
            if (gemini) {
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
                readOnly = false,
                isReadOnly = { false },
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
            val kinds = if (ProviderCapability.Llm in draft.capabilities) draft.protocol.compactionKinds() else emptyList()
            if (kinds.size > 1) {
                renderer.CompactionChoice(kinds, draft.compactionKind, editable) { kind ->
                    viewModel.updateAddApiKeyDraft(dialog.token) { it.copy(compactionKind = kind) }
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
                token = "edit-conn-label-${dialog.token}",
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
                    token = "edit-conn-baseurl-${dialog.token}",
                    label = "Base URL",
                    value = draft.baseUrl,
                    autoFocus = false,
                    onChange = { value ->
                        viewModel.updateConnectionDraft(dialog.token) { it.copy(baseUrl = value) }
                    },
                )
                renderer.PasswordField(
                    token = "edit-conn-apikey-${dialog.token}",
                    label = "API key (leave blank to keep current)",
                    value = draft.apiKey,
                    autoFocus = false,
                    readOnly = false,
                    isReadOnly = { false },
                    onChange = { value ->
                        viewModel.updateConnectionDraft(dialog.token) { it.copy(apiKey = value) }
                    },
                )
            }
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                ProviderDialogActions(
                    saving = dialog.saving,
                    label = "Save",
                    busyLabel = "Saving…",
                    onCancel = dismiss,
                    onSave = { viewModel.saveConnectionDraft(dialog.token) },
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
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }

    frame("Edit image model", dismiss) {
        UiColumn {
            renderer.TextField(
                token = "edit-image-model-${dialog.token}",
                label = "Image model (leave blank for default)",
                value = dialog.imageModel,
                autoFocus = true,
                onChange = { value -> viewModel.updateImageModelDraft(dialog.token, value) },
            )
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                ProviderDialogActions(
                    saving = dialog.saving,
                    label = "Save",
                    busyLabel = "Saving…",
                    onCancel = dismiss,
                    onSave = { viewModel.saveImageModel(dialog.token) },
                )
            }
        }
    }
}

@Composable
private fun AddExtraModelModal(
    dialog: ProvidersDialog.AddExtraModel,
    entry: ProviderCatalogEntry?,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersDialogFrameSlot,
) {
    val protocol = entry?.provider?.protocol
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }
    val staleBaseline = entry != null &&
        dialog.baseExtraModelIds != null &&
        entry.provider.extraModelIds != dialog.baseExtraModelIds
    val guidance = if (protocol == ProviderProtocol.GeminiInteractions) {
        "Exact single-segment Gemini model slug (no 'models/', '/', whitespace, or '*'). " +
            "Use server default or a listed thinking level. User-configured IDs are unverified and may fail or incur charges."
    } else {
        "Exact model slug to allow when not returned by /models (wildcards '*' are not allowed). " +
            "User-configured IDs are unverified and may fail or incur charges."
    }

    frame("Add extra model ID", dismiss) {
        UiColumn {
            renderer.TextField(
                token = "add-extra-model-${dialog.token}",
                label = "Model ID",
                value = dialog.modelId,
                autoFocus = true,
                onChange = { value -> viewModel.updateAddExtraModelDraft(dialog.token, value) },
            )
            UiText(guidance, UiTextRole.Supporting)
            if (staleBaseline) {
                UiProse(
                    "Saved extra model IDs changed since this dialog opened. Close and reopen before saving.",
                    UiTextRole.Error,
                )
            }
            dialog.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                ProviderDialogActions(
                    saving = dialog.saving,
                    label = "Add",
                    busyLabel = "Adding…",
                    onCancel = dismiss,
                    onSave = { viewModel.saveAddExtraModel(dialog.token) },
                )
            }
        }
    }
}

private data class RuleFieldRow(
    val key: String,
    val label: String,
    val value: String,
    val autoFocus: Boolean,
    val update: (RuleDraft, String) -> RuleDraft,
    val supporting: String? = null,
    val error: String? = null,
)

@Composable
private fun EditRuleModal(
    dialog: ProvidersDialog.EditRule,
    entry: ProviderCatalogEntry?,
    renderer: SettingsRenderer,
    viewModel: ProvidersSettingsViewModel,
    frame: ProvidersFooterDialogFrameSlot,
) {
    val draft = dialog.draft
    val protocol = entry?.provider?.protocol?.responsesProtocol
    val isCodex = protocol == OpenAiResponsesProtocol.ChatGptOAuth || protocol == OpenAiResponsesProtocol.CodexApi
    val isCodexApi = protocol == OpenAiResponsesProtocol.CodexApi
    val isGemini = entry?.provider?.protocol == ProviderProtocol.GeminiInteractions
    val parsedDraft = if (entry != null) parseRuleDraft(draft, protocol) else parseRuleDraft(draft)
    val editable = !dialog.saving
    val dismiss = { if (!dialog.saving) viewModel.dismissDialog(dialog.token) }
    val ruleIndex = dialog.ruleIndex
    val title = if (ruleIndex == null) "Add override rule" else "Edit override rule #${ruleIndex + 1}"
    val existingRules = dialog.baseRules
    val staleBaseline = entry != null && entry.provider.modelOverrides != existingRules
    val ruleFields = buildList {
        add(
            RuleFieldRow(
                key = "rule-pattern",
                label = "Pattern (exact slug or * wildcard)",
                value = draft.pattern,
                autoFocus = true,
                update = { current, value -> current.copy(pattern = value) },
                error = parsedDraft.literalError,
            ),
        )
        add(
            RuleFieldRow(
                key = "rule-ctx",
                label = "Context window (e.g. 256k, 1m)",
                value = draft.contextWindowText,
                autoFocus = false,
                update = { current, value -> current.copy(contextWindowText = value) },
                supporting = parsedDraft.contextWindow?.let { "Parsed context window: ${it.groupedDecimal()} tokens" },
                error = parsedDraft.contextWindowError,
            ),
        )
        add(
            RuleFieldRow(
                key = "rule-pct",
                label = "Usable % ($MinEffectiveContextWindowPercent-$MaxEffectiveContextWindowPercent)",
                value = draft.usablePercentText,
                autoFocus = false,
                update = { current, value -> current.copy(usablePercentText = value) },
                error = parsedDraft.usablePercentError,
            ),
        )
        add(
            RuleFieldRow(
                key = "rule-auto",
                label = "Auto-compaction limit (e.g. 200k)",
                value = draft.autoCompactionLimitText,
                autoFocus = false,
                update = { current, value -> current.copy(autoCompactionLimitText = value) },
                supporting = parsedDraft.autoCompactionLimit?.let { "Parsed auto-compaction limit: ${it.groupedDecimal()} tokens" },
                error = parsedDraft.autoCompactionLimitError,
            ),
        )
        add(
            RuleFieldRow(
                key = "rule-max-out",
                label = "Max output tokens (metadata only, e.g. 64k)",
                value = draft.maxOutputTokensText,
                autoFocus = false,
                update = { current, value -> current.copy(maxOutputTokensText = value) },
                supporting = parsedDraft.maxOutputTokens?.let { "Parsed max output tokens: ${it.groupedDecimal()} tokens" },
                error = parsedDraft.maxOutputTokensError,
            ),
        )
        add(
            RuleFieldRow(
                key = "rule-default-effort",
                label = "Default reasoning effort (blank = unchanged)",
                value = draft.defaultEffortText,
                autoFocus = false,
                update = { current, value -> current.copy(defaultEffortText = value) },
                error = parsedDraft.defaultEffortError,
            ),
        )
    }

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
                    ProviderDialogActions(
                        saving = dialog.saving,
                        label = "Save",
                        busyLabel = "Saving…",
                        onCancel = dismiss,
                        onSave = { viewModel.saveRuleDraft(dialog.token) },
                    )
                },
            )
        },
    ) {
        UiColumn {
            for (field in ruleFields) {
                renderer.TextField(
                    token = "${field.key}-${dialog.token}",
                    label = field.label,
                    value = field.value,
                    autoFocus = field.autoFocus,
                    onChange = { value ->
                        viewModel.updateRuleDraft(dialog.token) { field.update(it, value) }
                    },
                )
                field.supporting?.let { UiText(it, UiTextRole.Supporting) }
                field.error?.let { UiText(it, UiTextRole.Error) }
            }

            renderer.Toggle(
                label = "Literal selector (match '*' verbatim)",
                checked = draft.literal,
                onChange = { checked ->
                    viewModel.updateRuleDraft(dialog.token) { it.copy(literal = checked) }
                },
                enabled = editable && (draft.literal || '*' in draft.pattern),
                supportingText = "Available only when pattern contains '*'.",
            )

            // Replaceable list fields (null = leave unchanged; "" = explicit empty list [])
            RuleListOverrideControl(
                tokenPrefix = "rule-efforts-${dialog.token}",
                label = "Reasoning efforts (comma-separated canonical order)",
                value = draft.effortsText,
                error = parsedDraft.effortsError,
                enabled = editable,
                renderer = renderer,
                onChange = { next -> viewModel.updateRuleDraft(dialog.token) { it.copy(effortsText = next) } },
            )
            if (isCodex || draft.tiersText != null) {
                RuleListOverrideControl(
                    tokenPrefix = "rule-tiers-${dialog.token}",
                    label = "Special service tiers (priority, flex, ultrafast)",
                    value = draft.tiersText,
                    error = parsedDraft.tiersError,
                    enabled = editable,
                    renderer = renderer,
                    onChange = { next -> viewModel.updateRuleDraft(dialog.token) { it.copy(tiersText = next) } },
                )
            }
            if (isCodex || draft.inputModalitiesText != null) {
                RuleListOverrideControl(
                    tokenPrefix = "rule-modalities-${dialog.token}",
                    label = "Input modalities (text, image)",
                    value = draft.inputModalitiesText,
                    error = parsedDraft.inputModalitiesError,
                    enabled = editable,
                    renderer = renderer,
                    onChange = { next -> viewModel.updateRuleDraft(dialog.token) { it.copy(inputModalitiesText = next) } },
                )
            }
            if (isCodexApi || draft.supportedInApi != null) {
                renderer.Choice(
                    fieldKey = "rule-api-${dialog.token}",
                    label = "Supported in API",
                    options = listOf(
                        UiChoiceOption("unchanged", "Leave unchanged", enabled = true),
                        UiChoiceOption("true", "Supported (true)", enabled = true),
                        UiChoiceOption("false", "Unsupported (false)", enabled = true),
                    ),
                    selectedKey = when (draft.supportedInApi) {
                        null -> "unchanged"
                        true -> "true"
                        false -> "false"
                    },
                    onSelect = { key ->
                        val next = when (key) {
                            "true" -> true
                            "false" -> false
                            else -> null
                        }
                        viewModel.updateRuleDraft(dialog.token) { it.copy(supportedInApi = next) }
                    },
                    enabled = editable,
                    supportingText = "Codex API only.",
                )
            }
            renderer.Choice(
                fieldKey = "rule-member-${dialog.token}",
                label = "Member action",
                options = buildList {
                    add(UiChoiceOption("unchanged", "Leave unchanged", enabled = true))
                    add(UiChoiceOption("disable", "Disable model", enabled = true))
                    if (isGemini || draft.memberAction == ModelOverrideMemberAction.Allow) {
                        add(UiChoiceOption("allow", "Allow filtered Google model", enabled = true))
                    }
                },
                selectedKey = when (draft.memberAction) {
                    null -> "unchanged"
                    ModelOverrideMemberAction.Disable -> "disable"
                    ModelOverrideMemberAction.Allow -> "allow"
                },
                onSelect = { key ->
                    val next = when (key) {
                        "disable" -> ModelOverrideMemberAction.Disable
                        "allow" -> ModelOverrideMemberAction.Allow
                        else -> null
                    }
                    viewModel.updateRuleDraft(dialog.token) { it.copy(memberAction = next) }
                },
                enabled = editable,
                supportingText = "Requires an exact selector (no '*' or literal=true).",
            )
            parsedDraft.memberError?.let { UiText(it, UiTextRole.Error) }

            UiText("Clear fields (cannot be assigned in the same rule)", UiTextRole.Title)
            for (field in ModelOverrideClearableField.entries) {
                val supportedForProtocol = when (field) {
                    ModelOverrideClearableField.ContextWindow,
                    ModelOverrideClearableField.EffectiveContextWindowPercent,
                    ModelOverrideClearableField.AutoCompactionTokenLimit,
                    ModelOverrideClearableField.MaxOutputTokens,
                    ModelOverrideClearableField.DefaultEffort,
                    -> true
                    ModelOverrideClearableField.InputModalities -> isCodex
                    ModelOverrideClearableField.SupportedInApi -> isCodexApi
                }
                val checked = field in draft.clearFields
                if (supportedForProtocol || checked) {
                    renderer.Toggle(
                        label = "Clear ${field.wireName}",
                        checked = checked,
                        onChange = { nextChecked ->
                            viewModel.updateRuleDraft(dialog.token) { current ->
                                val next = if (nextChecked) {
                                    (current.clearFields + field).distinct()
                                } else {
                                    current.clearFields.filterNot { it == field }
                                }
                                current.copy(clearFields = next)
                            }
                        },
                        enabled = editable,
                        supportingText = null,
                    )
                }
            }
            parsedDraft.clearError?.let { UiText(it, UiTextRole.Error) }

            UiProse(
                "Shared setting: saving replaces the entire modelOverrides list. " +
                    "Overrides are unverified and may fail upstream or incur charges.",
                UiTextRole.Supporting,
            )
            if (staleBaseline) {
                UiProse(
                    "Saved override rules changed since this dialog opened. Close and reopen before saving.",
                    UiTextRole.Error,
                )
            }

            // Live match & before -> after preview against shared baseCatalogRows
            if (entry != null) {
                RuleLivePreviewSection(
                    entry = entry,
                    baseRules = dialog.baseRules,
                    ruleIndex = ruleIndex,
                    draft = draft,
                    parsedDraft = parsedDraft,
                )
            }

            dialog.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

@Composable
private fun RuleListOverrideControl(
    tokenPrefix: String,
    label: String,
    value: String?,
    error: String?,
    enabled: Boolean,
    renderer: SettingsRenderer,
    onChange: (String?) -> Unit,
) {
    renderer.Toggle(
        label = "Replace $label",
        checked = value != null,
        onChange = { replace -> onChange(if (replace) "" else null) },
        enabled = enabled,
        supportingText = if (value == null) "Unchanged." else "Leave text blank for explicit empty list [].",
    )
    if (value != null) {
        renderer.TextField(
            token = tokenPrefix,
            label = label,
            value = value,
            autoFocus = false,
            onChange = { onChange(it) },
        )
        error?.let { UiText(it, UiTextRole.Error) }
    }
}

@Composable
private fun RuleLivePreviewSection(
    entry: ProviderCatalogEntry,
    baseRules: List<ProviderModelOverrideRule>,
    ruleIndex: Int?,
    draft: RuleDraft,
    parsedDraft: ParsedRuleDraft,
) {
    val trimmedPattern = parsedDraft.trimmedPattern
    val literal = draft.literal
    val protocol = entry.provider.protocol.responsesProtocol
    val gemini = entry.provider.protocol == ProviderProtocol.GeminiInteractions
    val baseRows = entry.baseCatalogRows
    val matchedBase = if (trimmedPattern.isEmpty()) {
        emptyList()
    } else {
        baseRows.filter { matchesModelPattern(trimmedPattern, it.model.slug.value, literal) }
    }
    UiText("Live preview (${matchedBase.size}/${baseRows.size} matched)", UiTextRole.Title)
    if (trimmedPattern.isEmpty()) {
        UiText("Enter a pattern to preview matching models.", UiTextRole.Supporting)
        return
    }
    val draftRule = parsedDraft.rule
    val previousRule = ruleIndex?.let { baseRules.getOrNull(it) }

    // Gemini allow preview notes (local snapshot cannot prove Google filter membership for additions/overlaps).
    if (gemini) {
        val remoteSlugs = entry.remoteModels.mapTo(hashSetOf()) { it.slug.value }
        val effectiveExtraSlugs = entry.effectiveExtraModelIds?.mapTo(hashSetOf()) { it.value }.orEmpty()
        val configuredExtraSlugs = entry.provider.extraModelIds.mapTo(hashSetOf()) { it.value }
        if (previousRule?.member == ModelOverrideMemberAction.Allow &&
            (draftRule == null || draftRule.member != ModelOverrideMemberAction.Allow ||
                draftRule.pattern != previousRule.pattern || draftRule.literal != previousRule.literal)
        ) {
            val prevSlug = previousRule.pattern
            if (prevSlug in effectiveExtraSlugs && prevSlug !in remoteSlugs) {
                if (prevSlug in configuredExtraSlugs) {
                    UiProse(
                        "Pending server confirmation: '$prevSlug' overlaps with extraModelIds; " +
                            "whether Google filters this slug is only known server-side.",
                        UiTextRole.Supporting,
                    )
                } else {
                    UiProse(
                        "Preview removal: removing allow for '$prevSlug' drops it from the catalog " +
                            "(it is only admitted by this allow rule).",
                        UiTextRole.Error,
                    )
                }
            }
        }
        if (draftRule?.member == ModelOverrideMemberAction.Allow &&
            draftRule.pattern !in remoteSlugs &&
            draftRule.pattern !in effectiveExtraSlugs
        ) {
            UiProse(
                "Pending server confirmation: Google filter evidence is not available locally; " +
                    "allow only admits slugs filtered by Google.",
                UiTextRole.Supporting,
            )
        }
    }

    val affected = if (draftRule != null && previousRule != null &&
        (previousRule.pattern != trimmedPattern || previousRule.literal != literal)
    ) {
        baseRows.filter {
            matchesModelPattern(trimmedPattern, it.model.slug.value, literal) ||
                matchesModelPattern(previousRule.pattern, it.model.slug.value, previousRule.literal)
        }
    } else matchedBase
    if (affected.isEmpty()) {
        UiText("Matches 0 models in this provider's effective base catalog.", UiTextRole.Supporting)
        return
    }

    val previewRules = if (draftRule == null) {
        null
    } else if (ruleIndex != null && ruleIndex in baseRules.indices) {
        baseRules.toMutableList().apply { set(ruleIndex, draftRule) }
    } else {
        baseRules + draftRule
    }

    for (row in affected) {
        val base = row.model
        val effortBlocked = row.source == ModelCatalogRowSource.Configured &&
            entry.extraModelMetadata[base.slug]?.effortBlocked == true
        val sourceSuffix = if (row.source == ModelCatalogRowSource.Configured) " [user-configured]" else ""
        key(base.slug.value) {
            val before = projectCatalogModelRow(
                baseModel = base,
                source = row.source,
                protocol = protocol,
                rules = baseRules,
                effortBlocked = effortBlocked,
            ).metricsSummary(entry.provider)
            if (previewRules == null) {
                UiText("${base.settingsModelLabel()}$sourceSuffix")
                UiProse("Current: $before", UiTextRole.Supporting)
            } else {
                val after = projectCatalogModelRow(
                    baseModel = base,
                    source = row.source,
                    protocol = protocol,
                    rules = previewRules,
                    effortBlocked = effortBlocked,
                )
                val removed = if (matchesModelPattern(trimmedPattern, base.slug.value, literal)) "" else " (no longer matched)"
                UiText("${base.settingsModelLabel()}$sourceSuffix$removed")
                val proposed = after.metricsSummary(entry.provider)
                UiProse(
                    if (before == proposed) "No change: $proposed" else "Before: $before\nAfter: $proposed",
                    UiTextRole.Supporting,
                )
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

            val isAgy = isAgyCommand(draft.command)
            val defaultsProjection = remember(visibleCachedOptions, draft.defaults, isAgy, launchChanged, renderer) {
                projectAcpClientDefaults(
                    options = visibleCachedOptions,
                    defaults = draft.defaults,
                    isAgy = isAgy,
                    launchChanged = launchChanged,
                    choiceButtonText = renderer::choiceTriggerText,
                )
            }
            renderer.SectionHeader("Default config options") {
                if (draft.defaults.size > 1) {
                    renderer.Action(
                        label = "Clear all",
                        onClick = {
                            viewModel.updateAcpClientDraft(dialog.token) { cur ->
                                cur.copy(defaults = emptyMap())
                            }
                        },
                        enabled = editable,
                        autoFocus = false,
                        role = UiActionRole.Destructive,
                    )
                }
            }
            if (defaultsProjection.dimensions.isEmpty() && defaultsProjection.unknownDefaults.isEmpty()) {
                val hint = when {
                    draft.isNew -> "Create the client with empty defaults, then probe options to configure defaults."
                    launchChanged -> "Save command and argument changes, then probe options to configure defaults."
                    visibleCachedOptions.isEmpty() -> "No options cached. Probe options to discover selectable defaults."
                    else -> "No selectable options cached for this client."
                }
                UiText(hint, UiTextRole.Supporting)
            }
            for (dimension in defaultsProjection.dimensions) {
                key(dimension.optionId) {
                    val selectedChoice = dimension.choices.firstOrNull { it.selected }
                    val supportingText = if (dimension.outOfTable) {
                        "Saved default is not listed by the client. Select Follow client or a listed choice to replace it."
                    } else {
                        selectedChoice?.description
                    }
                    renderer.Choice(
                        fieldKey = "$ProvidersAcpDefaultChoicePrefix${dimension.optionId}",
                        label = dimension.fieldLabel,
                        options = dimension.choices.map { UiChoiceOption(it.key, it.label) },
                        selectedKey = dimension.selectedKey,
                        onSelect = { picked ->
                            val chosen = dimension.choices.firstOrNull { it.key == picked } ?: return@Choice
                            val nextValue = chosen.value
                            viewModel.updateAcpClientDraft(dialog.token) { cur ->
                                cur.copy(
                                    defaults = if (nextValue == null) cur.defaults - dimension.optionId
                                    else cur.defaults + (dimension.optionId to nextValue),
                                )
                            }
                        },
                        enabled = editable,
                        supportingText = supportingText,
                    )
                }
            }
            for (unknown in defaultsProjection.unknownDefaults) {
                key("unknown:${unknown.optionId}") {
                    renderer.Item(
                        label = unknown.label,
                        supportingText = unknown.reason,
                        enabled = editable,
                    ) {
                        renderer.Action(
                            label = "Remove",
                            onClick = {
                                viewModel.updateAcpClientDraft(dialog.token) { cur ->
                                    cur.copy(defaults = cur.defaults - unknown.optionId)
                                }
                            },
                            enabled = editable,
                            autoFocus = false,
                            role = UiActionRole.Destructive,
                        )
                    }
                }
            }

            dialog.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

private fun ProviderCatalogEntry.searchDescription(): String {
    if (ProviderCapability.WebSearch !in provider.capabilities) return "Web search is disabled for this provider."
    if (!canRefreshCatalog) return "Provider credentials or catalog connection unavailable."
    val model = webSearchModel ?: return catalogStatus.webSearchUnavailableReason()
    val suffix = if (provider.protocol == ProviderProtocol.ChatGptOAuth) " (OAuth search access unverified)" else ""
    return "Candidate: ${model.value}$suffix"
}

private fun ProviderSummary.overviewIdentity(): String = when (protocol) {
    ProviderProtocol.ChatGptOAuth -> oauthIdentityLabel()
    else -> extractUrlHost(baseUrl) ?: protocol.displayLabel()
}

@Composable
private fun SettingsRenderer.GeminiStorageChoice(store: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    UiText("Fixed Google endpoint: ${ProviderProtocol.GeminiInteractions.defaultBaseUrl}", UiTextRole.Supporting)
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
    if (entry.canRefreshCatalog && entry.catalogStatus.lastAttempt?.succeeded == false) {
        return "Refresh failed"
    }
    return protocol.displayLabel()
}

private fun ProviderSummary.overviewBadgeTone(entry: ProviderCatalogEntry): UiBadgeTone =
    if (health == ProviderHealth.RefreshFailed ||
        (entry.canRefreshCatalog && entry.catalogStatus.lastAttempt?.succeeded == false)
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
    autoCompactionTokenLimit?.let { add("auto-compaction limit ${it.groupedDecimal()}") }
    maxOutputTokens?.let { add("max output ${it.groupedDecimal()}") }
    efforts?.let { add("efforts=[${it.joinToString(", ")}]") }
    defaultEffort?.let { add("default=$it") }
    tiers?.let { add("tiers=[${it.joinToString(", ")}]") }
    inputModalities?.let { add("modalities=[${it.joinToString(", ")}]") }
    supportedInApi?.let { add("api=$it") }
    member?.let { add("member=${it.wireName}") }
    clear?.takeIf { it.isNotEmpty() }?.let { fields ->
        add("clear=[${fields.joinToString(", ") { it.wireName }}]")
    }
}.joinToString("; ")

private fun ModelInfo.settingsModelLabel(): String =
    if (displayName.isBlank() || displayName == slug.value) slug.value else "$displayName (${slug.value})"

private fun EffectiveModelProjection.metricsSummary(provider: ProviderSummary): String {
    val percentSource = effectiveContextWindowPercentSource
    val usable = when {
        effectiveContextWindow != null ->
            "${effectiveContextWindow.formatTokens()} ($effectiveContextWindowPercent%, ${percentSource.displayLabel()})"
        percentSource is ModelFieldSource.Rule ->
            "unknown ($effectiveContextWindowPercent% configured by ${percentSource.displayLabel()})"
        else -> "unknown"
    }
    val extras = buildList {
        maxOutputTokens?.let { add("output ${it.groupedDecimal()} (${maxOutputTokensSource.displayLabel()})") }
        if (effortsSource is ModelFieldSource.Rule || efforts.isEmpty() || effortBlocked) {
            val effortText = efforts.joinToString(", ") { it.wireName }
            val blockedTag = if (effortBlocked) ", blocked" else ""
            add("efforts=[$effortText] (${effortsSource.displayLabel()}$blockedTag)")
        }
        if (defaultEffortSource is ModelFieldSource.Rule || declaredDefaultEffort != defaultEffort) {
            val defText = declaredDefaultEffort?.wireName ?: "none"
            add("default=$defText (${defaultEffortSource.displayLabel()})")
        }
        if (tiersSource is ModelFieldSource.Rule) {
            add("tiers=[${tiers.joinToString(", ") { it.requestValue }}] (${tiersSource.displayLabel()})")
        }
        if (inputModalitiesSource is ModelFieldSource.Rule) {
            val modText = inputModalities?.joinToString(", ") ?: "unknown"
            add("modalities=[$modText] (${inputModalitiesSource.displayLabel()})")
        }
        if (supportedInApiSource is ModelFieldSource.Rule) {
            add("api=${supportedInApi ?: "unknown"} (${supportedInApiSource.displayLabel()})")
        }
        memberAction?.let { add("member=${it.wireName} (${memberSource.displayLabel()})") }
        if (clearedFields.isNotEmpty()) {
            add("cleared=[${clearedFields.joinToString(", ") { it.wireName }}]")
        }
    }
    val extraLine = if (extras.isEmpty()) "" else "\n${extras.joinToString("; ")}"
    return "${compaction.summary(provider)}\n" +
        "Context ${contextWindow.formatTokens()} (${contextWindowSource.displayLabel()}); usable $usable$extraLine"
}

private fun CompactionBudget.summary(provider: ProviderSummary): String {
    val label = when {
        provider.protocol == ProviderProtocol.GeminiInteractions -> "Context budget:"
        provider.compactionStrategy == ProviderCompactionStrategy.Disabled -> "Auto-compaction disabled. Default threshold:"
        threshold == null -> return "Auto-compaction threshold unknown"
        else -> "Auto-compact at"
    }
    val value = threshold?.groupedDecimal() ?: return "$label unknown"
    val bounds = constraints.joinToString {
        when (it) {
            CompactionConstraint.RequestedLimit -> source.limitLabel()
            CompactionConstraint.NinetyPercentOfContext -> "90% of context"
            CompactionConstraint.EffectiveWindow -> "usable window"
        }
    }
    val result = "$label $value tokens ($bounds)"
    val requested = requestedLimit ?: return result
    if (CompactionConstraint.RequestedLimit in constraints) return result
    return "$result; requested ${requested.groupedDecimal()} tokens (${source.limitLabel()})"
}

private fun CompactionRequestSource.limitLabel(): String = when (this) {
    is ModelFieldSource.Rule -> this.displayLabel()
    CompactionRequestSource.Model -> "model limit"
    CompactionRequestSource.Window -> "context window"
    CompactionRequestSource.Unknown -> "unknown"
}

private fun ModelFieldSource.displayLabel(): String = when (this) {
    is ModelFieldSource.Rule -> "rule #${index + 1}"
    ModelFieldSource.Base -> "base"
}

private fun ModelOverrideWarning.displayText(): String = when (this) {
    ModelOverrideWarning.RaisedAboveCatalog -> "Warning: Raises above catalog context window."
    ModelOverrideWarning.AutoLimitCappedAtNinetyPercent -> "The requested limit exceeds 90% of the context window."
    ModelOverrideWarning.UsableWindowBelowAutoLimit -> "The usable window lowers the auto-compaction threshold."
    ModelOverrideWarning.DefaultEffortOutOfRange -> "Warning: Declared default reasoning effort is not in the final candidate list."
}

private fun Long?.formatTokens(): String = this?.groupedDecimal() ?: "unknown"

private fun AcpClientConfig.environmentConnectivityLabel(): String =
    if (online) "Environment online" else "Environment offline"

private fun ProviderCompactionStrategy.toKind(): CompactionStrategyKind = when (this) {
    ProviderCompactionStrategy.RemoteV2 -> CompactionStrategyKind.RemoteV2
    is ProviderCompactionStrategy.LocalSummary -> CompactionStrategyKind.LocalSummary
    ProviderCompactionStrategy.Disabled -> CompactionStrategyKind.Disabled
}
