package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.acp.NewAcpSessionState
import io.github.stream29.kodex.app.acp.NewAcpSessionViewModel
import io.github.stream29.kodex.app.acp.view.NewAcpSessionContent
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun ComposeNewAcpSession(
    viewModel: NewAcpSessionViewModel,
    newLineKey: NewLineKey,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    NewAcpSessionContent(viewModel) { state, model, submit ->
        Box(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = BiasAlignment(0f, -0.38f),
        ) {
            Column(
                Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Start a new ACP session", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Describe a task to work on together.", style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                ComposeComposerCard(
                    variant = ComposerCardVariant.Hero,
                    showEditor = true,
                    editor = {
                        var cursor by remember { mutableIntStateOf(state.initialPrompt.length) }
                        UiEditor(
                            text = state.initialPrompt, cursorOffset = cursor.coerceIn(0, state.initialPrompt.length),
                            revision = state.revision, autoFocus = true,
                            readOnly = state.submitting, submitKey = newLineKey.submitKey,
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
                    },
                    footer = {
                        NewAcpSessionFooter(state, model, onBrowseWorkingDirectory, onOpenSettings, submit)
                    },
                )
                (state.actionError ?: state.loadError)?.let { UiText(it, UiTextRole.Error) }
                state.probeError?.let { UiText(it, UiTextRole.Error) }
                if (state.loading) UiText("Loading ACP clients…", UiTextRole.Supporting)
                val noLegacyEnvironments = state.clients.isEmpty() && state.environments.isEmpty()
                val targetOnline = if (state.clients.isEmpty()) state.environment in state.environments
                    else state.selectedClient?.online == true
                if (!state.loading && (!targetOnline || state.loadError != null || state.probeError != null)) {
                    if (state.loadError == null && noLegacyEnvironments) {
                        UiText("No online daemons currently expose agy on PATH.", UiTextRole.Supporting)
                    }
                    UiAction("Refresh", model::refresh)
                }
            }
        }
    }
}

@Composable
private fun NewAcpSessionFooter(
    state: NewAcpSessionState,
    model: NewAcpSessionViewModel,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    onSubmit: () -> Unit,
) {
    val selected = state.selectedClient
    val choosing = !state.loading && !state.submitting
    val status = rememberComposeAgentStatusRenderer()
    val modelOption = state.configOptions.firstOrNull { it.id == "model" && it.isSelectable() }
    val thought = state.configOptions.firstOrNull { it.id == "thought_level" && it.isSelectable() }
        ?.takeIf { modelOption != null }
    fun setOverrides(vararg choices: Pair<AcpConfigOption, String>) {
        val current = model.state.value
        if (!current.loading && !current.submitting && current.selectedClient?.id == selected?.id &&
            choices.all { (option, _) -> option in current.configOptions }
        ) choices.forEach { (option, value) -> model.setConfigOverride(option.id, value) }
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            CompositionLocalProvider(LocalFlatStatusControls provides true) {
                status.Frame(
                    regular = {
                        if (modelOption != null && thought != null) key(selected?.id, modelOption.id, thought.id) {
                            val modelValue = model.effectiveOptionValue(modelOption)
                            val thoughtValue = model.effectiveOptionValue(thought)
                            RuntimeMenuButton(
                                modelOption.name, "${modelOption.label(modelValue)} ${thought.label(thoughtValue)}",
                                modelOption.options.map { choice ->
                                    RuntimeMenuEntry.Branch(
                                        choice.value, choice.name, choice.value == modelValue,
                                        thought.options.firstOrNull { it.value == thoughtValue }?.value
                                            ?: thought.options.first().value,
                                    ) {
                                        thought.options.map { level ->
                                            RuntimeMenuEntry.Command(
                                                level.value, level.name, choice.value == modelValue && level.value == thoughtValue,
                                            ) { setOverrides(modelOption to choice.value, thought to level.value) }
                                        }
                                    }
                                },
                                choosing, Modifier.layoutId(StatusBarRuntimePairStart),
                            )
                        }
                        for (option in state.configOptions) {
                            if (thought != null && (option == modelOption || option == thought)) continue
                            key(selected?.id, option.id) {
                                val value = model.effectiveOptionValue(option)
                                RuntimeMenuButton(
                                    option.name, option.label(value),
                                    option.options.map { choice ->
                                        RuntimeMenuEntry.Command(choice.value, choice.name, choice.value == value) {
                                            setOverrides(option to choice.value)
                                        }
                                    },
                                    choosing && option.isSelectable(), Modifier,
                                )
                            }
                        }
                        if (state.clients.isNotEmpty() || state.environments.isNotEmpty()) {
                            val name = selected?.name ?: state.environment?.environmentName
                            status.Workspace(
                                name,
                                if (name == null) "" else state.cwd.ifBlank { "~" },
                                when {
                                    selected != null -> if (selected.online) EnvironmentStatus.Online else EnvironmentStatus.Offline
                                    state.environment != null -> if (state.environment in state.environments)
                                        EnvironmentStatus.Online else EnvironmentStatus.Offline
                                    else -> null
                                },
                            ) {
                                if (choosing) onBrowseWorkingDirectory()
                            }
                        } else if (!state.loading) {
                            CompactTextButton(onClick = onOpenSettings) {
                                Text("Configure ACP in Settings", maxLines = 1)
                            }
                        }
                        if (state.probingOptions) {
                            status.Text("Loading options…")
                        }
                    },
                    settings = { status.Settings(onOpenSettings) },
                )
            }
        }
        UiAction("Send", onSubmit, enabled = state.canSend, role = UiActionRole.Primary)
    }
}

private fun AcpConfigOption.isSelectable() = type == "select" && options.isNotEmpty()

private fun AcpConfigOption.label(value: String) =
    options.firstOrNull { it.value == value }?.name ?: value.ifBlank { name }
