@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.session.contract.AcpNewSessionConfiguration
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.app.AgentStatusRenderer
import io.github.stream29.kodex.cli.app.NewSessionStatusContent
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.cli.app.NewSessionDraft
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun ComposeNewSessionScreen(
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (Long) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    isConfigurationCurrent: () -> Boolean,
) {
    val environments by viewModel.environments.collectAsState()
    Box(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = BiasAlignment(0f, -0.32f),
    ) {
        Column(
            Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Start a new session", style = MaterialTheme.typography.headlineMedium)
            if (environments.none { it.status == EnvironmentStatus.Online }) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ComposeDaemonOnboarding(viewModel.daemonRegistrationCommand, onOpenSettings)
                }
            } else {
                val workspace = viewModel.workspace?.collectAsState()?.value
                val selectedId = workspace?.environmentId ?: viewModel.environmentId.collectAsState().value
                val composerState by viewModel.composer.state.collectAsState()
                val targets by viewModel.workspaceTargets.collectAsState()
                val target = workspace?.selectedTarget ?: WorkspaceTarget.BuiltIn(selectedId)
                val selectedOnline = targets.firstOrNull { it.target == target }?.online ?: (target is WorkspaceTarget.BuiltIn && environments.any {
                    it.status == EnvironmentStatus.Online && it.environmentId.value == selectedId
                })
                fun submitRevision(revision: Long) {
                    if (selectedOnline && (viewModel.workspace?.value?.selectedTarget ?: WorkspaceTarget.BuiltIn(viewModel.environmentId.value)) ==
                        target) onSubmit(revision)
                }
                Text(
                    if (selectedOnline) "Describe a task to work on together." else "Select an online workspace to send.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                ComposeComposerCard(
                    variant = ComposerCardVariant.Hero,
                    showEditor = selectedOnline,
                    editor = {
                        NewSessionDraft(viewModel.composer, newLineKey, onSubmit = ::submitRevision)
                    },
                    footer = {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                newSessionShortcutHint(newLineKey),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                            UiAction(
                                label = "Send",
                                enabled = selectedOnline && composerState.text.isNotEmpty(),
                                role = UiActionRole.Primary,
                                onClick = { submitRevision(composerState.revision) },
                            )
                        }
                    },
                )
                val baseStatus = rememberComposeAgentStatusRenderer(
                    heroComposer = true,
                    onOperationFailure = onOperationFailure,
                    isConfigurationCurrent = isConfigurationCurrent,
                )
                val flowStatus = remember(baseStatus) {
                    object : AgentStatusRenderer by baseStatus {
                        @Composable
                        override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
                            FlowRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                                    .semantics { contentDescription = "New session configuration" },
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                regular()
                                settings()
                            }
                        }

                        @Composable
                        override fun Settings(onOpen: () -> Unit) {
                            SettingsEntry(
                                onOpen = onOpen,
                                modifier = Modifier.semantics { contentDescription = "Session settings" },
                                label = "Settings",
                            )
                        }
                    }
                }
                CompositionLocalProvider(LocalFlatStatusControls provides false) {
                    NewSessionStatusContent(
                        viewModel, flowStatus,
                        onBrowseWorkingDirectory, onOpenSettings,
                    ) { configuration, onOverride -> NewSessionAcpOptions(configuration, onOverride) }
                }
            }
        }
    }
}

private fun newSessionShortcutHint(newLineKey: NewLineKey): String = when (newLineKey) {
    NewLineKey.ShiftEnter -> "Enter to send, Shift+Enter for newline"
    NewLineKey.Enter -> "Ctrl+Enter to send, Enter for newline"
}

@Composable
private fun NewSessionAcpOptions(
    configuration: AcpNewSessionConfiguration,
    onOverride: (String, String?) -> Unit,
) {
    val error = configuration.probeError
    when {
        !configuration.online -> UiText("Offline", UiTextRole.Supporting)
        configuration.probingOptions -> UiText("Loading client options…", UiTextRole.Supporting)
        error != null -> UiText(error, UiTextRole.Error)
    }
    for (option in configuration.configOptions) key(configuration.target, option.id) {
        val value = configuration.effectiveValue(option)
        val label = option.options.firstOrNull { it.value == value }?.name ?: value
        RuntimeMenuButton(
            field = option.name, label = label,
            roots = option.options.map { choice ->
                RuntimeMenuEntry.Command(choice.value, choice.name, choice.value == value) {
                    onOverride(option.id, choice.value)
                }
            },
            enabled = configuration.online && !configuration.probingOptions && option.type == "select",
            modifier = Modifier,
        )
    }
}

@Composable
internal fun ComposeDaemonOnboarding(
    registrationCommand: String,
    onOpenSettings: () -> Unit,
    copyCommand: (String, (Boolean) -> Unit) -> Unit = ::copyDaemonRegistrationCommand,
) {
    val result = remember(registrationCommand) { mutableStateOf<Boolean?>(null) }
    Text("No execution daemons are online", style = MaterialTheme.typography.titleMedium)
    Text("Use the environment ID and daemon token from your administrator. Register on the execution machine:")
    val mono = browserMonospaceFontFamily()
    SelectionContainer {
        Text(registrationCommand, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = mono))
    }
    CompactTextButton(onClick = { copyCommand(registrationCommand) { result.value = it } }) {
        Text("Copy registration command")
    }
    when (result.value) {
        true -> Text("Command copied.", style = MaterialTheme.typography.bodySmall)
        false -> Text("Clipboard unavailable. Select and copy the command above.", style = MaterialTheme.typography.bodySmall)
        null -> Unit
    }
    Text("Then run `kodex daemon run` on that machine and keep it running. The session editor will appear once a daemon is online.")
    SettingsEntry(onOpenSettings)
}

@JsFun(
    """(command, done) => {
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                navigator.clipboard.writeText(command).then(() => done(true), () => done(false));
                return;
            }
            const field = document.createElement('textarea');
            field.value = command;
            field.style.cssText = 'position: fixed; opacity: 0;';
            const focus = document.activeElement;
            document.body.appendChild(field);
            try {
                field.select();
                done(document.execCommand('copy'));
            } finally {
                field.remove();
                if (focus instanceof HTMLElement) focus.focus({preventScroll: true});
            }
        } catch (_) {
            done(false);
        }
    }""",
)
private external fun copyDaemonRegistrationCommand(command: String, done: (Boolean) -> Unit)
