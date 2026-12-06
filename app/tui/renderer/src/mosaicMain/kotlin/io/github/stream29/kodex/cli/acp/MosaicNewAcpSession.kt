package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Alignment
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.acp.NewAcpSessionViewModel
import io.github.stream29.kodex.app.acp.view.NewAcpSessionContent
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.cli.app.newSessionComposerBorder
import io.github.stream29.kodex.cli.app.MosaicAgentStatusRenderer
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeNodes
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
public actual fun MosaicNewAcpSession(
    viewModel: NewAcpSessionViewModel,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (columns <= 0 || rows <= 0) return
    NewAcpSessionContent(viewModel) { state, model, submit ->
        val environments = state.environments
        val client = state.selectedClient
        val choosing = !state.loading && !state.submitting
        val modelOption = state.configOptions.firstOrNull { it.id == "model" && it.isSelectable() }
        val thought = state.configOptions.firstOrNull { it.id == "thought_level" && it.isSelectable() }
            ?.takeIf { modelOption != null }
        val options = if (thought == null) state.configOptions else
            listOf(checkNotNull(modelOption)) + state.configOptions.filterNot { it == modelOption || it == thought }
        val configDropdowns = key(client?.id) {
            options.associate { option -> option.id to key(option.id) { rememberTuiDropdownState() } }
        }
        val workspaceName = client?.name ?: state.environment?.environmentName
        val hasTargets = state.clients.isNotEmpty() || environments.isNotEmpty()
        val width = minOf(columns, 80)
        val bordered = width >= 5 && rows >= 4
        val editorRows = (rows - if (bordered) 5 else 3).coerceIn(1, 6)
        val footerColumns = (width - if (bordered) 2 else 0).coerceAtLeast(1)
        val labelWidth = (statusBarWidth(footerColumns) - buttonWidth("")).coerceIn(1, 30)
        val status = MosaicAgentStatusRenderer(footerColumns, RuntimeConfigurationDropdowns.remember(model))
        fun setOverrides(vararg choices: Pair<AcpConfigOption, String?>) {
            val current = model.state.value
            if (current.selectedClient?.id == client?.id && !current.loading && !current.submitting &&
                choices.all { (option, _) -> option in current.configOptions }
            ) choices.forEach { (option, value) -> model.setConfigOverride(option.id, value) }
        }
        TuiPopupHost(Modifier.width(columns).height(rows)) {
            Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
                Column(Modifier.width(width).verticalScroll(rememberScrollState())) {
                    if (rows >= 3) WrappedHistoryText("Start a new ACP session", textStyle = TuiTheme.typography.title)
                    if (rows >= 5) WrappedHistoryText("Describe a task to work on together.", textStyle = TuiTheme.typography.supporting)
                    Column(Modifier.width(width).newSessionComposerBorder(bordered, TuiTheme.colorScheme.onSurfaceVariant)) {
                        var cursor by remember { mutableIntStateOf(state.initialPrompt.length) }
                        UiEditor(
                            text = state.initialPrompt, cursorOffset = cursor.coerceIn(0, state.initialPrompt.length),
                            revision = state.revision, autoFocus = true,
                            readOnly = state.submitting, submitKey = newLineKey.submitKey, maximumLines = editorRows,
                            onChange = { text, offset ->
                                cursor = offset
                                model.setInitialPrompt(text)
                                model.state.value.revision
                            },
                            onSubmit = { text, _ ->
                                val current = model.state.value
                                if (current.canSend && current.initialPrompt == text) model.submit(current.revision)
                            },
                        )
                        status.Frame(
                            regular = {
                                for (option in options) {
                                    key(client?.id, option.id) {
                                        val name = option.label(model.effectiveOptionValue(option))
                                        val label = if (option == modelOption && thought != null)
                                            "$name ${thought.label(model.effectiveOptionValue(thought))}" else name
                                        TuiDropdownTrigger(
                                            configDropdowns.getValue(option.id),
                                            label.ellipsizeToTerminalWidth(labelWidth),
                                            modifier = Modifier.background(TuiTheme.colorScheme.primaryContainer),
                                            color = TuiTheme.colorScheme.onPrimaryContainer,
                                            enabled = choosing && option.isSelectable(),
                                        )
                                    }
                                }
                                if (hasTargets) {
                                    status.Workspace(
                                        workspaceName,
                                        if (workspaceName == null) "Select directory".ellipsizeToTerminalWidth(labelWidth)
                                        else state.cwd.ifBlank { "~" },
                                        when {
                                            client != null -> if (client.online) EnvironmentStatus.Online else EnvironmentStatus.Offline
                                            state.environment != null -> if (state.environment in environments)
                                                EnvironmentStatus.Online else EnvironmentStatus.Offline
                                            else -> null
                                        },
                                    ) { if (choosing) onBrowseWorkingDirectory() }
                                } else if (!state.loading) {
                                    TuiButton(
                                        "Configure ACP in Settings".ellipsizeToTerminalWidth(labelWidth),
                                        onClick = onOpenSettings,
                                    )
                                }
                            },
                            settings = {
                                Row {
                                    status.Settings(onOpenSettings)
                                    TuiButton("Send", enabled = state.canSend, color = TuiTheme.colorScheme.primary, onClick = submit)
                                }
                            },
                        )
                    }
                    (state.actionError ?: state.loadError ?: state.probeError)?.let {
                        WrappedHistoryText(it, color = TuiTheme.colorScheme.error)
                    }
                    if (state.loading) Text("Loading ACP clients…")
                    if (state.probingOptions) Text("Probing ACP options…")
                    if (!state.loading && (workspaceName == null || client?.online == false ||
                            state.loadError != null || state.probeError != null)
                    ) {
                        if (state.loadError == null && state.clients.isEmpty() && environments.isEmpty()) {
                            WrappedHistoryText("No online daemons currently expose agy on PATH.")
                        }
                        TuiButton("Refresh", enabled = !state.submitting, onClick = model::refresh)
                    }
                }
            }
            for (option in options) {
                key(client?.id, option.id) {
                    val override = state.configOverrides[option.id]
                    val paired = thought?.takeIf { option == modelOption }
                    val background = TuiTheme.colorScheme.surfaceContainer
                    TuiDropdownMenu(configDropdowns.getValue(option.id), backgroundColor = background) {
                        if (paired != null) {
                            val modelValue = model.effectiveOptionValue(option)
                            val thoughtValue = model.effectiveOptionValue(paired)
                            RuntimeNodes(option.options.map { choice ->
                                RuntimeMenuEntry.Branch(
                                    choice.value, choice.name, choice.value == modelValue,
                                    paired.options.firstOrNull { it.value == thoughtValue }?.value ?: paired.options.first().value,
                                ) {
                                    paired.options.map { level ->
                                        RuntimeMenuEntry.Command(
                                            level.value, level.name, choice.value == modelValue && level.value == thoughtValue,
                                        ) { setOverrides(option to choice.value, paired to level.value) }
                                    }
                                }
                            }, background, choosing)
                            TuiPopupMenuItem(
                                "default", { setOverrides(option to null, paired to null) },
                                selected = override == null && paired.id !in state.configOverrides,
                            ) { Text("Use defaults") }
                        } else {
                            TuiPopupMenuItem("default", { setOverrides(option to null) }, selected = override == null) {
                                Text("Use default")
                            }
                            option.options.forEach { choice ->
                                TuiPopupMenuItem(choice, { setOverrides(option to choice.value) }, selected = override == choice.value) {
                                    Text(choice.name)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun AcpConfigOption.isSelectable() = type == "select" && options.isNotEmpty()

private fun AcpConfigOption.label(value: String) =
    options.firstOrNull { it.value == value }?.name ?: value.ifBlank { name }
