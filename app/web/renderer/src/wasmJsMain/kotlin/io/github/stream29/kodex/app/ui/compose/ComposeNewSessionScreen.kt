@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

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
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.app.ApplicationDraftStatusContent
import io.github.stream29.kodex.cli.app.NewSessionDraft
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun ComposeNewSessionScreen(
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (Long) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectEnvironment: (String) -> Unit,
) {
    val environments by viewModel.environments.collectAsState()
    Box(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = BiasAlignment(0f, -0.38f),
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
                val settings by viewModel.settings.collectAsState()
                val composerState by viewModel.composer.state.collectAsState()
                val selectedOnline = environments.any {
                    it.status == EnvironmentStatus.Online && it.environmentId.value == selectedId
                }
                fun submitRevision(revision: Long) {
                    if (viewModel.environmentId.value == selectedId &&
                        viewModel.environments.value.any {
                            it.status == EnvironmentStatus.Online && it.environmentId.value == selectedId
                        }
                    ) onSubmit(revision)
                }
                Text(
                    if (selectedOnline) "Describe a task to work on together." else "Select an online daemon to continue.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                ComposeComposerCard(
                    variant = ComposerCardVariant.Hero,
                    showEditor = selectedOnline,
                    editor = {
                        NewSessionDraft(viewModel.composer, newLineKey, onSubmit = ::submitRevision)
                    },
                    footer = {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f)) {
                                CompositionLocalProvider(LocalFlatStatusControls provides true) {
                                    ApplicationDraftStatusContent(
                                        if (workspace == null) settings else settings.copy(cwd = workspace.directory),
                                        viewModel.runtimeConfiguration, rememberComposeAgentStatusRenderer(),
                                        onBrowseWorkingDirectory, onOpenSettings,
                                        selectedEnvironmentId = selectedId,
                                        environments = environments,
                                        onSelectEnvironment = { id ->
                                            if (viewModel.environments.value.any {
                                                it.status == EnvironmentStatus.Online && it.environmentId.value == id
                                            }) onSelectEnvironment(id)
                                        },
                                    )
                                }
                            }
                            if (selectedOnline) {
                                UiAction(
                                    label = "Send",
                                    enabled = composerState.text.isNotBlank(),
                                    role = UiActionRole.Primary,
                                    onClick = { submitRevision(composerState.revision) },
                                )
                            }
                        }
                    },
                )
            }
        }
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
    CompactTextButton(onClick = onOpenSettings) { Text("Settings") }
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
