@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.rpc.browser.fetchCloudSession
import io.github.stream29.kodex.rpc.browser.loginCloudSession
import io.github.stream29.kodex.rpc.browser.logoutCloudSession
import io.github.stream29.kodex.rpc.browser.withCloudBrowserClient
import io.github.stream29.kodex.rpc.browser.withLocalFrontendClient
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.io.files.Path

private val LocalWebPathPattern = Regex("/web/[0-9a-f]{64}/")

private enum class CloudAuthPhase {
    CheckingSession,
    Unauthenticated,
    Authenticated,
}

public actual fun main(args: Array<String>) {
    ComposeViewport { WithBrowserComponentRenderers { UiTheme { BrowserApplication() } } }
}

@Composable
private fun BrowserApplication() {
    val launchPath = remember { currentPath().takeIf { it.matches(LocalWebPathPattern) } }
    if (launchPath != null) {
        LocalBrowserApplication(launchPath)
    } else {
        CloudBrowserApplication()
    }
}

@Composable
private fun LocalBrowserApplication(launchPath: String) {
    val launchTicket = remember { arrayOf(takeLaunchTicket()) }
    var connectedPage by remember { mutableStateOf(true) }
    var connecting by remember { mutableStateOf(false) }
    var application by remember { mutableStateOf<KodexApplication?>(null) }
    var connection by remember { mutableStateOf<FrontendRpcConnection?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(connectedPage) {
        if (!connectedPage) return@LaunchedEffect
        connecting = true
        try {
            val ticket = launchTicket[0].also { launchTicket[0] = null }
            withLocalFrontendClient(currentOrigin(), launchPath, ticket) { directory, connected ->
                connection = connected
                withFrontendApplication(connected, Path(directory)) { app ->
                    application = app
                    awaitCancellation()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "Could not connect to this local session. Run kodex web or kodex app again."
            connectedPage = false
        } finally {
            connection = null
            application = null
            connecting = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        Column(Modifier.fillMaxSize()) {
            FlowRow(
                Modifier.fillMaxWidth().heightIn(max = viewportHeight / 3)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Kodex", style = MaterialTheme.typography.titleMedium)
                connection?.takeIf { connectedPage }?.let { connected ->
                    val state by connected.state.collectAsState()
                    UiText("Backend: $state", UiTextRole.Supporting)
                }
                if (connectedPage) UiAction("Disconnect", { connectedPage = false; message = null })
            }
            message?.let {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = viewportHeight / 3)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    UiText(it, UiTextRole.Error)
                    UiAction("Dismiss message", { message = null })
                }
            }
            val app = application.takeIf { connectedPage }
            when {
                app != null -> {
                    val backendState by app.connectionState.collectAsState()
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ComposeApplicationScreen(
                            app.viewModel, app.newLineKey, app.sidebarSettings, app.reportUnhandledError,
                            // OAuth already belongs to the backend; the dialog presents the exact URL.
                            openExternalUrl = { false },
                            capabilities = backendState.settingsCapabilities(),
                        )
                    }
                }
                connectedPage || connecting -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                        UiText(if (connectedPage) "Connecting to the selected local backend…" else "Disconnecting…")
                    }
                }
                else -> {
                    val title = "Local Kodex session disconnected"
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)
                            .semantics { paneTitle = title },
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        UiText(title, UiTextRole.Title)
                        UiText("Run kodex web or kodex app to open a local session.")
                        UiText(
                            "Reload can reconnect while the host and its grant remain active. Disconnecting this page does not stop backend work.",
                            UiTextRole.Supporting,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudBrowserApplication() {
    val origin = remember { currentOrigin() }
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(CloudAuthPhase.CheckingSession) }
    var probeAttempt by remember { mutableStateOf(0) }
    var tokenInput by remember { mutableStateOf("") }
    var tokenLabel by remember { mutableStateOf<String?>(null) }
    var signingIn by remember { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var application by remember { mutableStateOf<KodexApplication?>(null) }
    var connection by remember { mutableStateOf<FrontendRpcConnection?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(phase, probeAttempt) {
        when (phase) {
            CloudAuthPhase.CheckingSession -> {
                try {
                    val status = fetchCloudSession(origin)
                    if (status.authenticated) {
                        if (status.businessProtocol != BackendBusinessProtocol) {
                            message = "Cloud backend business protocol (${status.businessProtocol}) is incompatible with this Web client ($BackendBusinessProtocol)."
                            tokenLabel = null
                            phase = CloudAuthPhase.Unauthenticated
                        } else {
                            tokenLabel = status.tokenLabel
                            message = null
                            phase = CloudAuthPhase.Authenticated
                        }
                    } else {
                        tokenLabel = null
                        phase = CloudAuthPhase.Unauthenticated
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    message = failure.message ?: "Unable to reach the cloud backend."
                    tokenLabel = null
                    phase = CloudAuthPhase.Unauthenticated
                }
            }
            CloudAuthPhase.Authenticated -> {
                connecting = true
                try {
                    withCloudBrowserClient(origin) { directory, connected ->
                        connection = connected
                        withFrontendApplication(connected, Path(directory)) { app ->
                            application = app
                            awaitCancellation()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    message = failure.message ?: "Could not connect to the cloud backend."
                    tokenLabel = null
                    phase = CloudAuthPhase.Unauthenticated
                } finally {
                    connection = null
                    application = null
                    connecting = false
                }
            }
            CloudAuthPhase.Unauthenticated -> Unit
        }
    }

    fun submitSignIn() {
        val candidate = tokenInput.trim()
        if (signingIn || candidate.isEmpty()) return
        signingIn = true
        message = null
        scope.launch {
            try {
                val status = loginCloudSession(origin, candidate)
                if (status.businessProtocol != BackendBusinessProtocol) {
                    message = "Cloud backend business protocol (${status.businessProtocol}) is incompatible with this Web client ($BackendBusinessProtocol)."
                } else {
                    tokenInput = ""
                    tokenLabel = status.tokenLabel
                    phase = CloudAuthPhase.Authenticated
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "Sign-in failed."
            } finally {
                signingIn = false
            }
        }
    }

    fun signOut() {
        if (signingOut) return
        signingOut = true
        scope.launch {
            try {
                logoutCloudSession(origin)
                message = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "Sign-out request failed."
            } finally {
                tokenLabel = null
                tokenInput = ""
                signingOut = false
                phase = CloudAuthPhase.Unauthenticated
            }
        }
    }

    val activeConnection = connection.takeIf { phase == CloudAuthPhase.Authenticated }
    val connectionState = activeConnection?.state?.collectAsState()?.value
    val connectionFailure = activeConnection?.failureReason?.collectAsState()?.value
    val bannerMessage = message ?: connectionFailure?.takeIf { connectionState == BackendConnectionState.Failed }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        Column(Modifier.fillMaxSize()) {
            FlowRow(
                Modifier.fillMaxWidth().heightIn(max = viewportHeight / 3)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Kodex", style = MaterialTheme.typography.titleMedium)
                if (phase == CloudAuthPhase.Authenticated) {
                    tokenLabel?.takeIf { it.isNotBlank() }?.let {
                        UiText("Token: $it", UiTextRole.Supporting)
                    }
                    connectionState?.let {
                        UiText("Backend: $it", UiTextRole.Supporting)
                    }
                    UiAction(
                        label = if (signingOut) "Signing out…" else "Sign out",
                        onClick = { signOut() },
                        enabled = !signingOut,
                    )
                }
            }
            bannerMessage?.let { errorText ->
                Column(
                    Modifier.fillMaxWidth().heightIn(max = viewportHeight / 3)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    UiText(errorText, UiTextRole.Error)
                    UiActions {
                        if (message != null) {
                            UiAction("Dismiss message", { message = null })
                        }
                        if (phase == CloudAuthPhase.Authenticated && connectionState == BackendConnectionState.Failed) {
                            UiAction(
                                label = "Sign in again",
                                onClick = {
                                    message = connectionFailure
                                    tokenLabel = null
                                    phase = CloudAuthPhase.Unauthenticated
                                },
                                role = UiActionRole.Primary,
                            )
                        }
                    }
                }
            }
            val app = application.takeIf { phase == CloudAuthPhase.Authenticated }
            when {
                app != null -> {
                    val backendState by app.connectionState.collectAsState()
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ComposeApplicationScreen(
                            app.viewModel, app.newLineKey, app.sidebarSettings, app.reportUnhandledError,
                            // OAuth already belongs to the backend; the dialog presents the exact URL.
                            openExternalUrl = { false },
                            capabilities = backendState.settingsCapabilities(),
                        )
                    }
                }
                phase == CloudAuthPhase.CheckingSession -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                        UiText("Checking cloud session…")
                    }
                }
                phase == CloudAuthPhase.Authenticated || connecting -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                        UiText(if (phase == CloudAuthPhase.Authenticated) "Connecting to the cloud backend…" else "Disconnecting…")
                    }
                }
                else -> {
                    val title = "Sign in to Kodex Cloud"
                    Box(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)
                            .semantics { paneTitle = title },
                    ) {
                        Box(Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
                            UiColumn {
                                UiText(title, UiTextRole.Title)
                                UiText(
                                    "Enter a device token to authenticate this browser with the cloud backend.",
                                    UiTextRole.Supporting,
                                )
                                OutlinedTextField(
                                    value = tokenInput,
                                    onValueChange = { tokenInput = it },
                                    label = { Text("Device token") },
                                    enabled = !signingIn,
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        imeAction = ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(onDone = { submitSignIn() }),
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Device token" },
                                )
                                UiActions {
                                    UiAction(
                                        label = if (signingIn) "Signing in…" else "Sign in",
                                        onClick = { submitSignIn() },
                                        enabled = !signingIn && tokenInput.isNotBlank(),
                                        role = UiActionRole.Primary,
                                    )
                                    UiAction(
                                        label = "Check session",
                                        onClick = {
                                            message = null
                                            phase = CloudAuthPhase.CheckingSession
                                            probeAttempt++
                                        },
                                        enabled = !signingIn,
                                        role = UiActionRole.Secondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@JsFun("() => location.origin")
private external fun currentOrigin(): String

@JsFun("() => location.pathname")
private external fun currentPath(): String

@JsFun("() => window.kodexTakeLaunchTicket?.() ?? null")
private external fun takeLaunchTicket(): String?
