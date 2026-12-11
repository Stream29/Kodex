@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import io.github.stream29.kodex.app.ui.compose.BrowserSessionDisplay
import io.github.stream29.kodex.app.ui.compose.BrowserSignOutAction
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.FrontendToastOverlay
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.rpc.browser.CloudSessionException
import io.github.stream29.kodex.rpc.browser.CloudSessionStatus
import io.github.stream29.kodex.rpc.browser.withCloudBrowserBusinessClient
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreLocation
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import kotlinx.browser.document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.w3c.dom.HTMLElement
import kotlin.js.Promise

private enum class CloudAuthPhase {
    CheckingSession,
    Authenticated,
    BrowserSignIn,
    Unavailable,
}

/** Workspace descendants opt in to client-local preferences without coupling them to auth or RPC. */
internal val LocalClientLocalStore = staticCompositionLocalOf<ClientLocalStore> {
    error("Client local storage requires an authenticated Web workspace.")
}

internal fun openWebClientLocalStore(hostManagedAuth: Boolean): ClientLocalStore = openClientLocalStore(
    if (hostManagedAuth) ClientLocalStoreLocation.Loopback else ClientLocalStoreLocation.Default,
)

public actual fun main(args: Array<String>) {
    val app = document.getElementById("kodex-app") as HTMLElement
    ComposeViewport(app) {
        val host = remember { BrowserCloudHost() }
        WithBrowserComponentRenderers { UiTheme { CloudBrowserApplication(host) } }
    }
}

internal interface CloudBrowserHost {
    fun isHostManaged(): Boolean
    suspend fun fetchSession(): CloudSessionStatus
    suspend fun withWorkspace(status: CloudSessionStatus, show: suspend (CloudWorkspace) -> Unit)
    suspend fun signOut()
    suspend fun waitForSignIn(reason: String? = null)
    fun reloadPage()
}

internal class CloudWorkspace(
    val connectionState: StateFlow<BackendConnectionState>,
    val connectionFailureReason: StateFlow<String?>,
    val authenticationExpired: StateFlow<String?>,
    val toasts: StateFlow<List<FrontendToast>>,
    val dismissToast: (Long) -> Unit,
    val content: @Composable (SettingsHostCapabilities, BrowserSessionDisplay) -> Unit,
)

private class BrowserCloudHost : CloudBrowserHost {
    override fun isHostManaged() = isBrowserHostManaged()
    override suspend fun fetchSession(): CloudSessionStatus {
        val result = fetchBrowserSession().await()
        result.failure?.let { throw CloudSessionException(it, hostManagedAuth = result.hostManaged) }
        return CloudSessionStatus(result.authenticated, result.protocol, result.tokenLabel, result.hostManaged, result.backendUrl)
    }
    override suspend fun withWorkspace(status: CloudSessionStatus, show: suspend (CloudWorkspace) -> Unit) {
        withCloudBrowserBusinessClient { http ->
            withFrontendApplication(httpFrontendServices(http), backendUrl = status.backendUrl) { app ->
                show(CloudWorkspace(
                    app.connectionState, app.connectionFailureReason, app.authenticationExpired, app.toasts, app::dismissToast,
                ) { capabilities, session ->
                    ComposeApplicationScreen(
                        app.viewModel, app.newLineKey, app.sidebarSettings, app.reportUnhandledError,
                        // OAuth already belongs to the backend; the dialog presents the exact URL.
                        openExternalUrl = { false },
                        capabilities = capabilities,
                        browserSession = session,
                    )
                })
            }
        }
    }
    override suspend fun signOut() {
        signOutBrowserSession().await()?.let { throw IllegalStateException(it.toString()) }
    }
    override suspend fun waitForSignIn(reason: String?) { waitForBrowserSignIn(reason).await() }
    override fun reloadPage() = reloadBrowserPage()
}

private fun Throwable.browserDiagnostic(): String = buildString {
    val visited = mutableSetOf<Throwable>()
    fun appendFailure(failure: Throwable, prefix: String) {
        if (!visited.add(failure)) return
        if (isNotEmpty()) append('\n')
        append(prefix).append(failure::class.simpleName ?: "Error")
        failure.message?.takeIf(String::isNotBlank)?.let { append(": ").append(protectBrowserDiagnostic(it)) }
        failure.cause?.let { appendFailure(it, "Caused by: ") }
        failure.suppressedExceptions.forEach { appendFailure(it, "Suppressed: ") }
    }
    appendFailure(this@browserDiagnostic, "")
}

@Composable
internal fun CloudBrowserApplication(host: CloudBrowserHost) {
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(CloudAuthPhase.CheckingSession) }
    var retry by remember { mutableStateOf(0) }
    var tokenLabel by remember { mutableStateOf<String?>(null) }
    var hostManagedAuth by remember { mutableStateOf(host.isHostManaged()) }
    var signingOut by remember { mutableStateOf(false) }
    var signOutFailure by remember { mutableStateOf<String?>(null) }
    var application by remember { mutableStateOf<CloudWorkspace?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(retry) {
        message = null
        phase = CloudAuthPhase.CheckingSession
        var workspaceFailure: String? = null
        try {
            var status = host.fetchSession()
            while (true) {
                hostManagedAuth = hostManagedAuth || status.hostManagedAuth || host.isHostManaged()
                if (!status.authenticated) {
                    if (hostManagedAuth) {
                        message = "The desktop host did not confirm an authenticated session."
                        phase = CloudAuthPhase.Unavailable
                        break
                    }
                    phase = CloudAuthPhase.BrowserSignIn
                    host.waitForSignIn(workspaceFailure)
                    workspaceFailure = null
                    phase = CloudAuthPhase.CheckingSession
                    status = host.fetchSession()
                    continue
                }
                if (status.businessProtocol != BackendBusinessProtocol) {
                    message = protectBrowserDiagnostic(
                        "Cloud backend business protocol (${status.businessProtocol}) is incompatible with this Web client ($BackendBusinessProtocol).",
                    )
                    phase = CloudAuthPhase.Unavailable
                    break
                }

                signingOut = false
                signOutFailure = null
                tokenLabel = status.tokenLabel
                phase = CloudAuthPhase.Authenticated
                var expired: String? = null
                workspaceFailure = try {
                    host.withWorkspace(status) { app ->
                        application = app
                        try {
                            expired = app.authenticationExpired.first { it != null }
                        } finally {
                            application = null
                        }
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (failure is CloudSessionException && failure.hostManagedAuth) {
                        hostManagedAuth = true
                    }
                    failure.browserDiagnostic()
                } finally {
                    application = null
                    tokenLabel = null
                }

                expired?.let { diagnostic ->
                    message = "Authentication expired. Sign in again.\n${protectBrowserDiagnostic(diagnostic)}"
                    phase = if (hostManagedAuth) CloudAuthPhase.Unavailable else CloudAuthPhase.BrowserSignIn
                }
                if (expired != null) {
                    if (hostManagedAuth) break
                    host.waitForSignIn(message)
                    message = null
                    phase = CloudAuthPhase.CheckingSession
                    status = host.fetchSession()
                    continue
                }

                // Distinguish expiry/revocation from a protocol mismatch or failed transport.
                // The failed client/application scopes have closed before handing back to the DOM.
                if (!hostManagedAuth) {
                    status = host.fetchSession()
                    if (!status.authenticated) continue
                }
                message = workspaceFailure ?: "The cloud connection closed before establishing a workspace."
                phase = CloudAuthPhase.Unavailable
                break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            if (failure is CloudSessionException && failure.hostManagedAuth) {
                hostManagedAuth = true
            }
            message = listOfNotNull(workspaceFailure, failure.browserDiagnostic()).joinToString("\n")
            phase = CloudAuthPhase.Unavailable
        }
    }

    fun signOut() {
        if (hostManagedAuth || signingOut || phase != CloudAuthPhase.Authenticated || application == null) return
        signingOut = true
        signOutFailure = null
        scope.launch {
            try {
                host.signOut()
                // Keep the action disabled until the workspace unmounts and hands back to sign-in.
                retry++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                signOutFailure = failure.browserDiagnostic()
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
        ?.let(::protectBrowserDiagnostic)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize()) {
            if (app == null) {
                Text(
                    "Kodex",
                    Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 12.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.titleSmall,
                )
                HorizontalDivider(color = colors.outlineVariant)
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
                                    onClick = host::reloadPage,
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
                    val localStore = remember(hostManagedAuth) { openWebClientLocalStore(hostManagedAuth) }
                    DisposableEffect(localStore) { onDispose { localStore.close() } }
                    CompositionLocalProvider(LocalClientLocalStore provides localStore) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            authenticatedApp.content(
                                checkNotNull(connectionState).settingsCapabilities(),
                                BrowserSessionDisplay(
                                    label = tokenLabel,
                                    signOut = if (hostManagedAuth) null else BrowserSignOutAction(
                                        signingOut, signOutFailure, ::signOut,
                                    ),
                                ),
                            )
                            val toasts by authenticatedApp.toasts.collectAsState()
                            FrontendToastOverlay(
                                toasts, authenticatedApp.dismissToast,
                                Modifier.align(Alignment.TopEnd)
                                    .padding(top = 52.dp, end = 52.dp, start = 12.dp, bottom = 12.dp)
                                    .heightIn(max = viewportHeight / 2),
                            )
                        }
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

private external interface BrowserSessionResult : JsAny {
    val authenticated: Boolean
    val protocol: String
    val tokenLabel: String?
    val hostManaged: Boolean
    val backendUrl: String?
    val failure: String?
}

@JsFun("() => globalThis.kodexBrowserAuth.workspaceSession()")
private external fun fetchBrowserSession(): Promise<BrowserSessionResult>

@JsFun("() => globalThis.kodexBrowserAuth.isHostManaged()")
private external fun isBrowserHostManaged(): Boolean

@JsFun("(text) => globalThis.kodexBrowserAuth?.diagnosticText(text) ?? text")
private external fun protectBrowserDiagnostic(text: String): String

@JsFun("() => globalThis.kodexBrowserAuth.signOutDiagnostic()")
private external fun signOutBrowserSession(): Promise<JsString?>

@JsFun("(reason) => globalThis.kodexBrowserAuth.waitForSignIn(reason)")
private external fun waitForBrowserSignIn(reason: String?): Promise<JsAny?>

@JsFun("() => { globalThis.location.reload(); }")
private external fun reloadBrowserPage()
