@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.rpc.browser.CloudSessionException
import io.github.stream29.kodex.rpc.browser.fetchCloudSession
import io.github.stream29.kodex.rpc.browser.withCloudBrowserBusinessClient
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import kotlinx.browser.document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.awaitCancellation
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
                    withCloudBrowserBusinessClient { http ->
                        withFrontendApplication(httpFrontendServices(http), backendUrl = status.backendUrl) { app ->
                            application = app
                            awaitCancellation()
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

    val app = application.takeIf { phase == CloudAuthPhase.Authenticated }
    val connectionState = app?.connectionState?.collectAsState()?.value
    val connectionFailure = app?.connectionFailureReason?.collectAsState()?.value
    val isDisconnected = connectionState == BackendConnectionState.Failed || phase == CloudAuthPhase.Unavailable
    val bannerMessage = message ?: connectionFailure?.takeIf { connectionState == BackendConnectionState.Failed }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize()) {
            Surface(color = colors.surfaceContainer) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Kodex", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.weight(1f))
                        if (phase == CloudAuthPhase.Authenticated) {
                            connectionState?.let { state ->
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        Modifier.size(6.dp).background(
                                            when (state) {
                                                BackendConnectionState.Connected -> colors.primary
                                                BackendConnectionState.Failed -> colors.error
                                                else -> colors.outline
                                            },
                                            CircleShape,
                                        ),
                                    )
                                    Text(
                                        tokenLabel?.takeIf { it.isNotBlank() }?.let { "$it · $state" } ?: "$state",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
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
                    HorizontalDivider(color = colors.outlineVariant)
                }
            }
            if (isDisconnected || bannerMessage != null) {
                Surface(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = colors.errorContainer.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(max = viewportHeight / 3)
                            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (isDisconnected) {
                                Text(
                                    "网络已断开，点击刷新",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.onErrorContainer,
                                )
                            }
                            bannerMessage?.let { errorText ->
                                Text(
                                    errorText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onErrorContainer.copy(alpha = 0.85f),
                                )
                            }
                        }
                        UiActions {
                            if (isDisconnected && !hostManagedAuth) {
                                UiAction(
                                    label = "刷新页面",
                                    onClick = { reloadBrowserPage() },
                                    role = UiActionRole.Primary,
                                )
                            }
                            if (hostManagedAuth && phase == CloudAuthPhase.Authenticated && connectionState == BackendConnectionState.Failed) {
                                UiAction(
                                    label = "Reconnect",
                                    onClick = { retry++ },
                                    role = UiActionRole.Primary,
                                )
                            }
                            if (message != null) {
                                UiAction("Dismiss", { message = null })
                            }
                        }
                    }
                }
            }
            val authenticatedApp = app
            when {
                authenticatedApp != null -> {
                    val backendState by authenticatedApp.connectionState.collectAsState()
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ComposeApplicationScreen(
                            authenticatedApp.viewModel, authenticatedApp.newLineKey, authenticatedApp.sidebarSettings,
                            authenticatedApp.reportUnhandledError,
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

@JsFun("() => { globalThis.location.reload(); }")
private external fun reloadBrowserPage()
