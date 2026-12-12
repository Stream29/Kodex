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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.ui.LocalBrowserEditorSendHint
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.app.AgentStatusRenderer
import io.github.stream29.kodex.cli.app.NewSessionStatusContent
import io.github.stream29.kodex.cli.app.NewSessionDraft
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun ComposeNewSessionScreen(
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (Long) -> Unit,
    submissionPending: StateFlow<Boolean>,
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
                    val cwd = viewModel.settings.collectAsState().value.cwd
                    if (cwd != null) {
                        val name = environments.firstOrNull { it.environmentId.value == cwd.environmentId }?.displayName
                        Text("Selected workspace: ${formatWorkspaceDirectory(name ?: UnknownEnvironmentLabel, cwd.path)}")
                    }
                    ComposeDaemonOnboarding(viewModel.daemonRegistrationCommand)
                }
            } else {
                val block by viewModel.submissionBlock.collectAsState()
                val submitting by submissionPending.collectAsState()
                val composer = viewModel.composer
                val draft by composer.state.collectAsState()
                val submitRevision: (Long) -> Unit = { revision ->
                    val current = composer.state.value
                    if (!submissionPending.value && viewModel.submissionBlock.value == null &&
                        current.revision == revision && current.text.isNotEmpty()
                    ) onSubmit(revision)
                }
                block?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                ComposeComposerCard(
                    variant = ComposerCardVariant.Hero,
                    editor = {
                        CompositionLocalProvider(LocalBrowserEditorSendHint provides true) {
                            NewSessionDraft(composer, newLineKey, onSubmit = submitRevision, readOnly = submitting)
                        }
                    },
                    trailingAction = {
                        ComposerPrimaryActionButton(
                            label = "Send",
                            enabled = !submitting && block == null && draft.text.isNotEmpty(),
                            onClick = { submitRevision(composer.state.value.revision) },
                        )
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
                    )
                }
            }
        }
    }
}

@Composable
internal fun ComposeDaemonOnboarding(
    registrationCommand: String,
    copyCommand: (String, (Boolean) -> Unit) -> Unit = ::copyDaemonRegistrationCommand,
) {
    val latestCopy = remember(registrationCommand) { mutableStateOf<Any?>(null) }
    var result by remember(registrationCommand) { mutableStateOf<Boolean?>(null) }
    val copy = latestCopy.value
    DisposableEffect(latestCopy) { onDispose { latestCopy.value = null } }
    LaunchedEffect(copy, result) {
        if (result == true) {
            delay(2_000)
            if (latestCopy.value === copy) result = null
        }
    }
    Text("No execution daemons are online", style = MaterialTheme.typography.titleMedium)
    Text("Use the environment ID and daemon token from your administrator. Register on the execution machine:")
    val mono = browserMonospaceFontFamily()
    SelectionContainer {
        Text(registrationCommand, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = mono))
    }
    CompactTextButton(onClick = {
        val request = Any()
        latestCopy.value = request
        result = null
        copyCommand(registrationCommand) { if (latestCopy.value === request) result = it }
    }) {
        Text("Copy registration command")
    }
    when (result) {
        true -> Text(
            "Command copied.",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
        )
        false -> Text("Clipboard unavailable. Select and copy the command above.", style = MaterialTheme.typography.bodySmall)
        null -> Unit
    }
    Text("Then run kodex daemon run on the execution machine.")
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
