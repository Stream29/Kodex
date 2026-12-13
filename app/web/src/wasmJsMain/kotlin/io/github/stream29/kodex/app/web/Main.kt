@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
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
import io.github.stream29.kodex.app.ui.compose.BrowserSessionDisplay
import io.github.stream29.kodex.app.ui.compose.BrowserSignOutAction
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.FrontendToastOverlay
import io.github.stream29.kodex.app.ui.compose.openBrowserExternalUrl
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.isRetryableFrontendReadFailure
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.rpc.browser.CloudSessionException
import io.github.stream29.kodex.rpc.browser.CloudSessionStatus
import io.github.stream29.kodex.rpc.browser.withCloudBrowserBusinessClient
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreLocation
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import kotlinx.browser.document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.browser.window
import org.w3c.dom.events.Event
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
        val host = remember { BrowserCloudHost(GeneratedKodexApplicationVersion) }
        WithBrowserComponentRenderers { UiTheme { CloudBrowserApplication(host, GeneratedKodexApplicationVersion) } }
    }
}

internal interface CloudBrowserHost {
    fun isHostManaged(): Boolean
    suspend fun fetchSession(): CloudSessionStatus
    suspend fun withWorkspace(status: CloudSessionStatus, show: suspend (CloudWorkspace) -> Unit)
    suspend fun signOut()
    suspend fun waitForSignIn(reason: String? = null)
    val onlineWakeups: Flow<Unit> get() = browserOnlineWakeups()
}

private fun browserOnlineWakeups(): Flow<Unit> = callbackFlow {
    val listener: (Event) -> Unit = { trySend(Unit) }
    window.addEventListener("online", listener)
    awaitClose { window.removeEventListener("online", listener) }
}

internal class CloudWorkspace(
    val authenticationExpired: StateFlow<String?>,
    val toasts: StateFlow<List<FrontendToast>>,
    val dismissToast: (Long) -> Unit,
    val content: @Composable (SettingsHostCapabilities, BrowserSessionDisplay) -> Unit,
)

private class DesktopAuthenticationRejected(message: String) : CloudSessionException(message, hostManagedAuth = true)
internal class TemporaryBrowserSessionFailure(message: String, hostManagedAuth: Boolean) :
    CloudSessionException(message, hostManagedAuth = hostManagedAuth)

private class BrowserCloudHost(private val protocolVersion: String) : CloudBrowserHost {
    override fun isHostManaged() = isBrowserHostManaged()
    override suspend fun fetchSession(): CloudSessionStatus {
        val result = fetchBrowserSession().await()
        if (result.hostAuthenticationRejected) {
            throw DesktopAuthenticationRejected(result.failure ?: "Desktop host session is not authenticated.")
        }
        result.failure?.let {
            if (result.transientUnavailable) throw TemporaryBrowserSessionFailure(it, result.hostManaged)
            throw CloudSessionException(it, hostManagedAuth = result.hostManaged)
        }
        return CloudSessionStatus(result.authenticated, result.protocol, result.tokenLabel, result.hostManaged, result.backendUrl)
    }
    override suspend fun withWorkspace(status: CloudSessionStatus, show: suspend (CloudWorkspace) -> Unit) {
        withCloudBrowserBusinessClient(protocolVersion) { http ->
            withFrontendApplication(
                httpFrontendServices(http, onlineWakeups, workspaceFiles = ::BrowserWorkspaceFilesPort),
                backendUrl = status.backendUrl,
            ) { app ->
                show(CloudWorkspace(
                    app.authenticationExpired, app.toasts, app::dismissToast,
                ) { capabilities, session ->
                    ComposeApplicationScreen(
                        app.viewModel, app.newLineKey, app.sidebarSettings, app.reportUnhandledError,
                        openExternalUrl = ::openBrowserExternalUrl,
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
internal fun CloudBrowserApplication(host: CloudBrowserHost, protocolVersion: String) {
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(CloudAuthPhase.CheckingSession) }
    var retry by remember { mutableStateOf(0) }
    var tokenLabel by remember { mutableStateOf<String?>(null) }
    var hostManagedAuth by remember { mutableStateOf(host.isHostManaged()) }
    var signingOut by remember { mutableStateOf(false) }
    var signOutFailure by remember { mutableStateOf<String?>(null) }
    var application by remember { mutableStateOf<CloudWorkspace?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var desktopSignInRequired by remember { mutableStateOf(false) }
    var transientUnavailable by remember { mutableStateOf(false) }
    var retryDelay by remember { mutableStateOf(1_000L) }

    LaunchedEffect(retry, phase, transientUnavailable) {
        if (phase == CloudAuthPhase.Unavailable && transientUnavailable) {
            withTimeoutOrNull(retryDelay) { host.onlineWakeups.first() }
            retryDelay = (retryDelay * 2).coerceAtMost(15_000L)
            retry++
        }
    }

    LaunchedEffect(retry) {
        message = null
        desktopSignInRequired = false
        transientUnavailable = false
        phase = CloudAuthPhase.CheckingSession
        var workspaceFailure: String? = null
        try {
            var status = host.fetchSession()
            while (true) {
                hostManagedAuth = hostManagedAuth || status.hostManagedAuth || host.isHostManaged()
                if (!status.authenticated) {
                    if (hostManagedAuth) {
                        message = "The desktop host did not confirm an authenticated session."
                        desktopSignInRequired = true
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
                if (status.businessProtocol != protocolVersion) {
                    message = protectBrowserDiagnostic(
                        "Cloud backend business protocol (${status.businessProtocol}) is incompatible with this Web client ($protocolVersion).",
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
                        retryDelay = 1_000L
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
                    transientUnavailable = failure is TemporaryBrowserSessionFailure || failure.isRetryableFrontendReadFailure()
                    failure.browserDiagnostic()
                } finally {
                    application = null
                    tokenLabel = null
                }

                expired?.let { diagnostic ->
                    message = listOfNotNull(
                        "Authentication expired. Sign in again.", protectBrowserDiagnostic(diagnostic), workspaceFailure,
                    ).joinToString("\n")
                    desktopSignInRequired = hostManagedAuth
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
                if (!hostManagedAuth && !transientUnavailable) {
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
            desktopSignInRequired = failure is DesktopAuthenticationRejected
            transientUnavailable = failure is TemporaryBrowserSessionFailure || failure.isRetryableFrontendReadFailure()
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
            val authenticatedApp = app
            when {
                authenticatedApp != null -> {
                    val localStore = remember(hostManagedAuth) { openWebClientLocalStore(hostManagedAuth) }
                    DisposableEffect(localStore) { onDispose { localStore.close() } }
                    CompositionLocalProvider(LocalClientLocalStore provides localStore) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            authenticatedApp.content(
                                webWorkspaceCapabilities,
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
                                message?.let { UiProse(it, UiTextRole.Error) }
                                if (desktopSignInRequired) {
                                    UiText(
                                        "Close this window and run `kodex app` again to sign in through Desktop Connect.",
                                        UiTextRole.Supporting,
                                    )
                                } else {
                                    UiActions {
                                        UiAction("Retry", onClick = { retryDelay = 1_000L; retry++ }, role = UiActionRole.Primary)
                                    }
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
    val hostAuthenticationRejected: Boolean
    val backendUrl: String?
    val failure: String?
    val transientUnavailable: Boolean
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
