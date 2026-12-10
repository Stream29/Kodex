package io.github.stream29.kodex.cli.sessionsettings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.settings.KnownReasoningEfforts
import io.github.stream29.kodex.cli.settings.ProviderChoice
import io.github.stream29.kodex.cli.settings.settingsLabel
import io.github.stream29.kodex.openai.*

@Composable
public actual fun SessionSettingsContent(
    viewModel: SessionSettingsViewModel,
    renderer: SettingsRenderer,
    directoryBrowsingAvailable: Boolean,
) {
    val state = viewModel.state.collectAsState().value
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    key(viewModel) {
        when (val current = state) {
            SessionSettingsState.Unavailable -> UiText("No selected session")
            is SessionSettingsState.Available -> UiColumn {
                val snapshot = current.snapshot
                val settings = snapshot.settings
                val unselected = current.pendingCwd != null
                val runner = settings.runner.providerConfig.takeUnless { unselected }
                val cwd = current.effectiveCwd
                val envLabel = current.environmentOptions
                    .firstOrNull { it.environmentId.value == cwd.environmentId }
                    ?.displayName
                    ?.takeIf(String::isNotBlank)
                    ?: cwd.environmentId
                val activeAcpClient = (runner as? AgentProviderConfig.Acp)?.let { acp ->
                    current.acpClientOptions.firstOrNull { it.id == acp.clientConfigId }
                }
                val workspaceDisplayText = "$envLabel: ${cwd.path}"

                current.reconfigureError?.let { error ->
                    UiText(error, UiTextRole.Error)
                    UiAction("Dismiss", onClick = viewModel::dismissReconfigureError)
                }

                renderer.Section("Identity") {
                    if (snapshot.canRenameSession) {
                        renderer.Item("Session name", snapshot.sessionName, enabled = true) {
                            renderer.Action(
                                label = "Rename",
                                onClick = { viewModel.requestRename(snapshot.revision) },
                                enabled = true,
                                autoFocus = false,
                                role = UiActionRole.Normal,
                            )
                        }
                    }
                    renderer.Item("Working directory", workspaceDisplayText, enabled = snapshot.editable) {
                        renderer.Action(
                            label = "Browse",
                            enabled = snapshot.editable && directoryBrowsingAvailable,
                            onClick = { viewModel.requestWorkingDirectory(snapshot.revision) },
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                }
                renderer.Section("Provider configuration") {
                    renderer.ProviderChoice(
                        fieldKey = SessionChoiceField.Provider.name,
                        providers = current.providerOptions,
                        acpClients = current.acpClientOptions,
                        responsesId = (runner as? AgentProviderConfig.Responses)?.providerId,
                        acpId = (runner as? AgentProviderConfig.Acp)?.clientConfigId,
                        unselected = unselected,
                        boundUnavailable = !unselected && snapshot.unavailableReason != null,
                        enabled = snapshot.editable,
                        selectResponses = { viewModel.updateProvider(snapshot.revision, it) },
                        selectAcp = { viewModel.selectAcpClient(snapshot.revision, it) },
                    )
                }

                when (runner) {
                    is AgentProviderConfig.Responses -> {
                        renderer.Section("Model behavior") {
                            renderer.Choice(
                                fieldKey = SessionChoiceField.Model.name,
                                label = "Model",
                                options = current.modelOptions.map { UiChoiceOption(it.value, it.value) },
                                selectedKey = runner.model.value,
                                onSelect = { selected ->
                                    current.modelOptions.firstOrNull { it.value == selected }?.let {
                                        viewModel.updateModel(snapshot.revision, it)
                                    }
                                },
                                enabled = snapshot.editable,
                                supportingText = null,
                            )
                            renderer.Choice(
                                fieldKey = SessionChoiceField.Reasoning.name,
                                label = "Reasoning",
                                options = KnownReasoningEfforts.map { UiChoiceOption(it.wireName, it.wireName) },
                                selectedKey = runner.reasoningEffort.wireName,
                                onSelect = { selected ->
                                    KnownReasoningEfforts.firstOrNull { it.wireName == selected }?.let {
                                        viewModel.updateReasoningEffort(snapshot.revision, it)
                                    }
                                },
                                enabled = snapshot.editable,
                                supportingText = null,
                            )
                            renderer.Choice(
                                fieldKey = SessionChoiceField.ServiceTier.name,
                                label = "Service tier",
                                options = ServiceTier.entries.map { UiChoiceOption(it.name, it.settingsLabel()) },
                                selectedKey = runner.serviceTier.name,
                                onSelect = { selected ->
                                    ServiceTier.entries.firstOrNull { it.name == selected }?.let {
                                        viewModel.updateServiceTier(snapshot.revision, it)
                                    }
                                },
                                enabled = snapshot.editable,
                                supportingText = null,
                            )
                        }
                    }

                    is AgentProviderConfig.Acp -> {
                        renderer.Section("ACP options") {
                            val clientName = activeAcpClient?.name ?: runner.clientConfigId
                            val clientStatus = activeAcpClient?.let { if (it.online) "Online" else "Offline" } ?: "Unavailable"
                            UiText("Client: $clientName ($clientStatus)", UiTextRole.Supporting)
                            if (current.acpConfigOptions.isEmpty()) {
                                UiText("No cached options for $clientName.", UiTextRole.Supporting)
                            } else {
                                val optionsEnabled = snapshot.editable && activeAcpClient?.online == true &&
                                    snapshot.unavailableReason == null
                                for (option in current.acpConfigOptions) {
                                    key(option.id) {
                                        val effectiveValue = runner.configOverrides[option.id]
                                            ?: activeAcpClient?.defaults?.get(option.id)
                                            ?: option.currentValue
                                        val choiceOptions = buildList {
                                            option.options.forEach { ch ->
                                                add(UiChoiceOption(ch.value, ch.name))
                                            }
                                            if (effectiveValue.isNotBlank() &&
                                                option.options.none { it.value == effectiveValue }
                                            ) {
                                                add(UiChoiceOption(effectiveValue, effectiveValue))
                                            }
                                        }
                                        renderer.Choice(
                                            fieldKey = "$SessionAcpOptionChoicePrefix${option.id}",
                                            label = option.name,
                                            options = choiceOptions,
                                            selectedKey = effectiveValue,
                                            onSelect = { selected ->
                                                viewModel.updateAcpConfigOption(snapshot.revision, option.id, selected)
                                            },
                                            enabled = optionsEnabled,
                                            supportingText = null,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    null -> Unit
                }

                renderer.Section("Session behavior") {
                    renderer.Choice(
                        fieldKey = SessionChoiceField.Questions.name,
                        label = "Questions",
                        options = RequestUserInputMode.entries.map { UiChoiceOption(it.name, it.settingsLabel()) },
                        selectedKey = settings.requestUserInputMode.name,
                        onSelect = { selected ->
                            RequestUserInputMode.entries.firstOrNull { it.name == selected }?.let {
                                viewModel.updateRequestUserInputMode(snapshot.revision, it)
                            }
                        },
                        enabled = snapshot.editable,
                        supportingText = "Controls whether the agent may pause to ask for input.",
                    )

                    val storedLimitText = settings.autoCompactionTokenLimit?.toString().orEmpty()
                    var limitDraft by remember(snapshot.revision, storedLimitText) { mutableStateOf(storedLimitText) }
                    var limitError by remember(snapshot.revision, storedLimitText) { mutableStateOf<String?>(null) }
                    val limitSupport = if (runner is AgentProviderConfig.Acp) {
                        "Optional token threshold for automatic summary compaction. Leave blank to let the ACP client manage context."
                    } else {
                        "Optional token threshold overriding the model default. Leave blank for automatic default."
                    }
                    renderer.TextField(
                        token = "auto-compaction-limit-${snapshot.revision}",
                        label = "Auto-compaction token limit (optional)",
                        value = limitDraft,
                        autoFocus = false,
                        onChange = { next ->
                            limitDraft = next
                            limitError = null
                        },
                    )
                    UiText(limitSupport, UiTextRole.Supporting)
                    limitError?.let { UiText(it, UiTextRole.Error) }
                    UiActions {
                        UiAction(
                            label = "Apply limit",
                            enabled = snapshot.editable && limitDraft.trim() != storedLimitText,
                            onClick = {
                                val trimmed = limitDraft.trim()
                                if (trimmed.isEmpty()) {
                                    limitError = null
                                    viewModel.updateAutoCompactionTokenLimit(snapshot.revision, null)
                                } else {
                                    val parsed = trimmed.toLongOrNull()
                                    if (parsed == null || parsed <= 0L) {
                                        limitError = "Auto-compaction token limit must be a positive integer."
                                    } else {
                                        limitError = null
                                        viewModel.updateAutoCompactionTokenLimit(snapshot.revision, parsed)
                                    }
                                }
                            },
                        )
                        if (settings.autoCompactionTokenLimit != null) {
                            UiAction(
                                label = "Clear limit",
                                enabled = snapshot.editable,
                                onClick = {
                                    limitDraft = ""
                                    limitError = null
                                    viewModel.updateAutoCompactionTokenLimit(snapshot.revision, null)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
public actual fun SessionSettingsChildren(
    viewModel: SessionSettingsViewModel,
    rename: @Composable (handle: SessionSettingsRename, onDismiss: () -> Unit) -> Unit,
    directory: @Composable (handle: SessionWorkingDirectoryPicker, onDismiss: () -> Unit) -> Unit,
) {
    val renameHandle by viewModel.rename.collectAsState()
    val directoryHandle by viewModel.directoryPicker.collectAsState()
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    renameHandle?.let { handle ->
        key(viewModel, handle) { rename(handle) { viewModel.dismissRename(handle) } }
    }
    directoryHandle?.let { handle ->
        key(viewModel, handle) { directory(handle) { viewModel.dismissWorkingDirectoryPicker(handle) } }
    }
}
