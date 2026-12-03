@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.rpc.browser.CloudSessionException
import io.github.stream29.kodex.rpc.browser.fetchCloudSession
import io.github.stream29.kodex.rpc.browser.withCloudBrowserClient
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import kotlinx.browser.document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.w3c.dom.HTMLElement
import kotlin.js.Promise

private enum class CloudAuthPhase {
    CheckingSession,
    Authenticated,
    BrowserSignIn,
    Unavailable,
}

public actual fun main(args: Array<String>) {
    val app = document.getElementById("kodex-app") as HTMLElement
    ComposeViewport(app) { WithBrowserComponentRenderers { UiTheme { CloudBrowserApplication() } } }
}

@Composable
private fun CloudBrowserApplication() {
    val baseUrl = remember { browserBaseUrl() }
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(CloudAuthPhase.CheckingSession) }
    var retry by remember { mutableStateOf(0) }
    var tokenLabel by remember { mutableStateOf<String?>(null) }
    var hostManagedAuth by remember { mutableStateOf(isBrowserHostManaged()) }
    var signingOut by remember { mutableStateOf(false) }
    var application by remember { mutableStateOf<KodexApplication?>(null) }
    var connection by remember { mutableStateOf<FrontendRpcConnection?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(retry) {
        message = null
        phase = CloudAuthPhase.CheckingSession
        try {
            var status = fetchCloudSession(baseUrl)
            while (true) {
                hostManagedAuth = hostManagedAuth || status.hostManagedAuth || isBrowserHostManaged()
                if (!status.authenticated) {
                    if (hostManagedAuth) {
                        phase = CloudAuthPhase.Unavailable
                        break
                    }
                    phase = CloudAuthPhase.BrowserSignIn
                    waitForBrowserSignIn().await()
                    phase = CloudAuthPhase.CheckingSession
                    status = fetchCloudSession(baseUrl)
                    continue
                }
                if (status.businessProtocol != BackendBusinessProtocol) {
                    message = "Cloud backend business protocol (${status.businessProtocol}) is incompatible with this Web client ($BackendBusinessProtocol)."
                    phase = CloudAuthPhase.Unavailable
                    break
                }

                tokenLabel = status.tokenLabel
                phase = CloudAuthPhase.Authenticated
                val connectionFailure = try {
                    withCloudBrowserClient(baseUrl) { backendUrl, connected ->
                        connection = connected
                        withFrontendApplication(connected, backendUrl = backendUrl) { app ->
                            application = app
                            // The host owns authentication and preserves its existing manual reconnect path.
                            if (hostManagedAuth) awaitCancellation()
                            connected.state.first { it == BackendConnectionState.Failed }
                            connected.failureReason.value
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is CloudSessionException && failure.hostManagedAuth) {
                        hostManagedAuth = true
                    }
                    failure.message
                } finally {
                    connection = null
                    application = null
                    tokenLabel = null
                }

                // Distinguish expiry/revocation from a protocol mismatch or failed transport.
                // The failed client/application scopes have closed before handing back to the DOM.
                if (!hostManagedAuth) {
                    status = fetchCloudSession(baseUrl)
                    if (!status.authenticated) continue
                }
                message = connectionFailure ?: "Could not connect to the cloud backend."
                phase = CloudAuthPhase.Unavailable
                break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is CloudSessionException && failure.hostManagedAuth) {
                hostManagedAuth = true
            }
            message = failure.message ?: "Unable to reach the cloud backend."
            phase = CloudAuthPhase.Unavailable
        }
    }

    fun signOut() {
        if (hostManagedAuth || signingOut) return
        signingOut = true
        scope.launch {
            try {
                signOutBrowserSession().await()
                // Restart the application lifetime to close RPC before displaying browser sign-in.
                retry++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                message = "Sign-out request failed."
            } finally {
                signingOut = false
            }
        }
    }

    if (phase == CloudAuthPhase.BrowserSignIn) return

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
                        UiText(if (hostManagedAuth) "Host: $it" else "Token: $it", UiTextRole.Supporting)
                    }
                    connectionState?.let {
                        UiText("Backend: $it", UiTextRole.Supporting)
                    }
                    if (!hostManagedAuth) {
                        UiAction(
                            label = if (signingOut) "Signing out…" else "Sign out",
                            onClick = { signOut() },
                            enabled = !signingOut,
                        )
                    }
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
                        if (hostManagedAuth && phase == CloudAuthPhase.Authenticated && connectionState == BackendConnectionState.Failed) {
                            UiAction(
                                label = "Reconnect",
                                onClick = { retry++ },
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
                phase == CloudAuthPhase.Authenticated -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                        UiText("Connecting to the cloud backend…")
                    }
                }
                else -> {
                    val title = if (hostManagedAuth) "Desktop Host Connection Unavailable" else "Cloud Connection Unavailable"
                    Box(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)
                            .semantics { paneTitle = title },
                    ) {
                        Box(Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
                            UiColumn {
                                UiText(title, UiTextRole.Title)
                                if (hostManagedAuth) {
                                    UiText(
                                        "Authentication and backend connectivity are managed by the Kodex desktop host.",
                                        UiTextRole.Supporting,
                                    )
                                }
                                UiActions {
                                    UiAction(
                                        label = "Retry",
                                        onClick = { retry++ },
                                        role = UiActionRole.Primary,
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

@JsFun("() => globalThis.kodexBrowserAuth.baseUrl")
private external fun browserBaseUrl(): String

@JsFun("() => globalThis.kodexBrowserAuth.isHostManaged()")
private external fun isBrowserHostManaged(): Boolean

@JsFun("() => globalThis.kodexBrowserAuth.signOut()")
private external fun signOutBrowserSession(): Promise<JsAny?>

@JsFun("() => globalThis.kodexBrowserAuth.waitForSignIn()")
private external fun waitForBrowserSignIn(): Promise<JsAny?>
