@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderConflict
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderSelection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.web.renderer.ui.deepActiveElement
import io.github.stream29.kodex.app.web.renderer.ui.focusWithoutScroll
import io.github.stream29.kodex.cli.app.AgentStatusRenderer
import io.github.stream29.kodex.cli.app.NewSessionStatusContent
import io.github.stream29.kodex.cli.app.NewSessionDraft
import io.github.stream29.kodex.cli.app.forwardDraftSubmitIfEligible
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import kotlinx.browser.document
import kotlinx.coroutines.delay
import org.w3c.dom.HTMLTextAreaElement
import kotlin.js.js

private fun List<EnvironmentDescriptor>.hasOnlineEnvironment(): Boolean =
    any { it.status == EnvironmentStatus.Online }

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
            val online = environments.hasOnlineEnvironment()
            val draftSettings by viewModel.settings.collectAsState()
            val block by viewModel.submissionBlock.collectAsState()
            val mismatch = (draftSettings.providerSelection as? DraftProviderSelection.Unavailable)?.conflict
                as? DraftProviderConflict.AcpEnvironmentMismatch
            if (!online) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val cwd = draftSettings.cwd
                    if (cwd != null) {
                        val name = environments.firstOrNull { it.environmentId.value == cwd.environmentId }
                            ?.displayName?.takeIf(String::isNotBlank)
                        Text("Selected workspace: ${formatEnvironmentDirectory(name ?: UnknownEnvironmentLabel, cwd.path)}")
                    }
                    ComposeDaemonOnboarding(viewModel.daemonRegistrationCommand)
                }
            } else {
                block?.let { message ->
                    if (mismatch != null) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(message, color = MaterialTheme.colorScheme.error)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CompactTextButton(onClick = onBrowseWorkingDirectory) {
                                    Text("Change workspace")
                                }
                                CompactTextButton(onClick = onOpenSettings) {
                                    Text("Open settings")
                                }
                            }
                        }
                    } else {
                        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            val submitting by viewModel.submitting.collectAsState()
            val composer = viewModel.composer
            val draft by composer.state.collectAsState()
            val submitRevision: (Long) -> Unit = { revision ->
                if (online && viewModel.environments.value.hasOnlineEnvironment()) {
                    viewModel.forwardDraftSubmitIfEligible(revision, onSubmit)
                }
            }
            ComposeComposerCard(
                variant = ComposerCardVariant.Hero,
                editor = {
                    NewSessionDraft(viewModel, newLineKey, onSubmit = submitRevision)
                },
                trailingAction = {
                    ComposerPrimaryActionButton(
                        label = "Send",
                        enabled = online && !submitting && block == null && draft.text.isNotBlank(),
                        onClick = { submitRevision(composer.state.value.revision) },
                    )
                },
            )
            if (online) {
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
    KodexSelectionContainer {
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

private fun copyDaemonRegistrationCommand(command: String, done: (Boolean) -> Unit) {
    copyWebClipboard(command, done) { copyRegistrationFallback(command) }
}

internal fun copyRegistrationFallback(
    command: String,
    copy: () -> Boolean = ::copySelection,
): Boolean {
    val previous = deepActiveElement()
    val field = document.createElement("textarea") as HTMLTextAreaElement
    field.value = command
    field.style.cssText = "position: fixed; opacity: 0;"
    checkNotNull(document.body).appendChild(field)
    try {
        focusWithoutScroll(field)
        if (deepActiveElement() !== field) return false
        field.select()
        return copy()
    } finally {
        // A copy handler can move focus itself. Check before remove() drops it to body.
        val restore = deepActiveElement() === field
        field.remove()
        if (restore && previous != null && previous.isConnected && document.hasFocus()) {
            focusWithoutScroll(previous)
        }
    }
}

private fun copySelection(): Boolean = js("document.execCommand('copy')")
