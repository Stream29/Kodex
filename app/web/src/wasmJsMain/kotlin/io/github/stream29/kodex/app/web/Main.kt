@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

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
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.application.contract.SidebarLocalSeed
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.WorkspaceLocalSeed
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.isRetryableFrontendReadFailure
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.rpc.browser.CloudSessionException
import io.github.stream29.kodex.rpc.browser.CloudSessionStatus
import io.github.stream29.kodex.rpc.browser.withCloudBrowserBusinessClient
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreLocation
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toJsString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private enum class CloudAuthPhase {
    CheckingSession,
    Authenticated,
    BrowserSignIn,
    Unavailable,
    ReloadRequired,
}

private sealed interface WorkspaceExitReason {
    data object SignedOut : WorkspaceExitReason
    data class Expired(val diagnostic: String) : WorkspaceExitReason
}

private class ActiveWorkspaceSession(
    val workspace: CloudWorkspace,
    val barrier: BrowserLocalPersistenceBarrier,
    val exitSignal: CompletableDeferred<WorkspaceExitReason>,
    var signOutConfirmed: Boolean = false,
)

/** Workspace descendants opt in to client-local preferences without coupling them to auth or RPC. */
internal val LocalClientLocalStore = staticCompositionLocalOf<ClientLocalStore> {
    error("Client local storage requires an authenticated Web workspace.")
}

internal fun openWebClientLocalStore(): ClientLocalStore = openClientLocalStore(ClientLocalStoreLocation.Default)

public actual fun main(args: Array<String>) {
    val protocolVersion = GeneratedKodexApplicationVersion
    registerBrowserProtocol(protocolVersion)
    markBrowserAppAwaitingReady()
    observeSkikoReadiness(
        promise = awaitSkiko,
        onReady = {
            var mounted = false
            val mount: () -> Unit = {
                if (!mounted && isBrowserAuthAdmitted() && !isBrowserRendererUnrecoverable()) {
                    mounted = true
                    val app = document.getElementById("kodex-app") as HTMLElement
                    ensureBrowserRendererFailureListener()
                    markBootAppMounted()
                    ComposeViewport(app) {
                        val host = remember { BrowserCloudHost(protocolVersion) }
                        WithBrowserViewportFocusHost("kodex-app") {
                            WithBrowserComponentRenderers { UiTheme { CloudBrowserApplication(host, protocolVersion) } }
                        }
                    }
                }
            }
            if (!registerBrowserAppMount(mount)) {
                mount()
            }
        },
        onError = { error ->
            reportBrowserSkikoFailure(error)
        },
    )
}

internal interface CloudBrowserHost {
    suspend fun fetchSession(): CloudSessionStatus
    suspend fun withWorkspace(
        initialSidebarSeed: SidebarLocalSeed? = null,
        initialWorkspaceSeed: WorkspaceLocalSeed? = null,
        clearLocalBrowserData: (suspend () -> Unit)? = null,
        onUpgradeRequired: (Throwable) -> Boolean = { false },
        show: suspend (CloudWorkspace) -> Unit,
    )
    suspend fun signOut()
    suspend fun waitForSignIn(reason: String? = null)
    val onlineWakeups: Flow<Unit> get() = browserOnlineWakeups()
    fun currentSessionGeneration(): Int = 0
    fun isSessionGenerationCurrent(generation: Int): Boolean = true
    fun onSignOutStarted() {}
    fun onSignOutAborted() {}
    fun onSessionRevoked() {}
    fun requestUpdateCheck(conflict: Boolean) {}
    fun acceptWorkspaceUpgrade(): Boolean = false
    fun reloadForUpdateNow() { window.location.reload() }
    fun onWorkspaceActive(
        active: Boolean,
        onBfCacheExpire: ((String) -> Unit)? = null,
        onFlushPersistence: ((Boolean) -> Promise<JsString>)? = null,
    ) {}
    fun isRendererUnrecoverable(): Boolean = false
    fun setKotlinResumeHook(onResume: (() -> Unit)?) {}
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
    val viewModel: ApplicationViewModel? = null,
    val sidebarSettings: SidebarSettingsViewModel? = null,
    val toastHost: FrontendToastHost? = null,
    val content: @Composable (SettingsHostCapabilities, BrowserSessionDisplay) -> Unit,
)

internal class TemporaryBrowserSessionFailure(message: String) : CloudSessionException(message)
internal class ReleaseMismatchSessionFailure(message: String) : CloudSessionException(message)
internal class ProtocolConflictSessionFailure(message: String) : CloudSessionException(message)

// Busy operations and business deadlines can be retryable without a connection outage.
private fun Throwable.isConnectionOutage(): Boolean = when ((this as? BusinessCallException)?.reportedError?.code) {
    null -> isRetryableFrontendReadFailure()
    BusinessErrorCode.UNAVAILABLE -> true
    else -> false
}

private fun Throwable.hasBusinessErrorCode(code: BusinessErrorCode): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if ((current as? BusinessCallException)?.reportedError?.code == code) return true
        current = current.cause
    }
    return false
}

private class BrowserCloudHost(private val protocolVersion: String) : CloudBrowserHost {
    private var lastSessionGeneration: Int = 0

    override suspend fun fetchSession(): CloudSessionStatus {
        val result = takeBrowserHandoffSession() ?: fetchBrowserSession().await()
        lastSessionGeneration = result.generation
        if (result.releaseMismatch) {
            throw ReleaseMismatchSessionFailure(
                result.failure ?: "A newer Kodex Web release is active on the server. Reload to continue.",
            )
        }
        if (result.protocolMismatch || result.httpStatus == 426) {
            throw ProtocolConflictSessionFailure(
                result.failure ?: "Cloud backend protocol requires reloading Kodex Web.",
            )
        }
        result.failure?.let {
            if (result.transientUnavailable) throw TemporaryBrowserSessionFailure(it)
            throw CloudSessionException(it)
        }
        return CloudSessionStatus(
            authenticated = result.authenticated,
            businessProtocol = result.protocol,
            tokenLabel = result.tokenLabel,
            backendInstanceId = result.backendInstanceId,
        )
    }

    override fun currentSessionGeneration(): Int = lastSessionGeneration

    override fun isSessionGenerationCurrent(generation: Int): Boolean =
        generation == 0 || isBrowserSessionGenerationCurrent(generation)

    override fun onSignOutStarted() {
        notifyBrowserSignOutStarted()
    }

    override fun onSignOutAborted() {
        notifyBrowserSignOutAborted()
    }

    override fun onSessionRevoked() {
        revokeBrowserSessionUi()
    }

    override fun requestUpdateCheck(conflict: Boolean) {
        requestBrowserUpdateCheck(conflict)
    }

    override fun acceptWorkspaceUpgrade(): Boolean = acceptBrowserWorkspaceUpgrade()

    override fun reloadForUpdateNow() {
        reloadBrowserForUpdateNow()
    }

    override fun onWorkspaceActive(
        active: Boolean,
        onBfCacheExpire: ((String) -> Unit)?,
        onFlushPersistence: ((Boolean) -> Promise<JsString>)?,
    ) {
        if (active && onBfCacheExpire != null) {
            activateBrowserWorkspaceLifecycle(onBfCacheExpire, onFlushPersistence)
        } else {
            deactivateBrowserWorkspaceLifecycle()
        }
    }

    override fun isRendererUnrecoverable(): Boolean = isBrowserRendererUnrecoverable()

    override fun setKotlinResumeHook(onResume: (() -> Unit)?) {
        if (onResume != null) {
            setBrowserKotlinResumeHook(onResume)
        } else {
            clearBrowserKotlinResumeHook()
        }
    }

    override suspend fun withWorkspace(
        initialSidebarSeed: SidebarLocalSeed?,
        initialWorkspaceSeed: WorkspaceLocalSeed?,
        clearLocalBrowserData: (suspend () -> Unit)?,
        onUpgradeRequired: (Throwable) -> Boolean,
        show: suspend (CloudWorkspace) -> Unit,
    ) {
        withCloudBrowserBusinessClient(protocolVersion) { http ->
            // Subscriptions can reconnect without ever unwinding withWorkspace.
            val observed = http.withFailureObserver { failure ->
                if (failure.isConnectionOutage()) requestUpdateCheck(conflict = false)
            }
            withFrontendApplication(
                httpFrontendServices(observed, onlineWakeups, environmentFiles = { global, observer ->
                    val content = BrowserEnvironmentFileContent(protocolVersion, observer = { failure ->
                        if (failure.isConnectionOutage()) requestUpdateCheck(conflict = false)
                        observer(failure)
                    })
                    BrowserEnvironmentFilesPort(global, content)
                }),
                initialSidebarSeed = initialSidebarSeed,
                initialWorkspaceSeed = initialWorkspaceSeed,
                clearLocalBrowserData = clearLocalBrowserData,
                onUpgradeRequired = onUpgradeRequired,
            ) { app ->
                show(CloudWorkspace(
                    app.authenticationExpired,
                    app.toasts,
                    app::dismissToast,
                    app.viewModel,
                    app.sidebarSettings,
                    app.toastHost,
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

    override suspend fun waitForSignIn(reason: String?) {
        waitForBrowserSignIn(reason).await()
    }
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
internal fun CloudBrowserApplication(
    host: CloudBrowserHost,
    protocolVersion: String,
    openLocalStore: () -> ClientLocalStore = ::openWebClientLocalStore,
    registerPageFlush: ((() -> Unit) -> AutoCloseable)? = ::registerBrowserPageFlush,
) {
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(CloudAuthPhase.CheckingSession) }
    var retry by remember { mutableStateOf(0) }
    var tokenLabel by remember { mutableStateOf<String?>(null) }
    var signingOut by remember { mutableStateOf(false) }
    var checkingSignOutDrafts by remember { mutableStateOf(false) }
    var pendingSignOutConfirmation by remember { mutableStateOf<ActiveWorkspaceSession?>(null) }
    var signOutFailure by remember { mutableStateOf<String?>(null) }
    var activeWorkspace by remember { mutableStateOf<ActiveWorkspaceSession?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var transientUnavailable by remember { mutableStateOf(false) }
    var retryDelay by remember { mutableStateOf(1_000L) }

    DisposableEffect(host) {
        host.setKotlinResumeHook {
            if (phase == CloudAuthPhase.Unavailable) {
                retryDelay = 1_000L
                retry++
            }
        }
        onDispose {
            host.setKotlinResumeHook(null)
        }
    }

    LaunchedEffect(retry, phase, transientUnavailable) {
        if (phase == CloudAuthPhase.Unavailable && transientUnavailable) {
            withTimeoutOrNull(retryDelay) { host.onlineWakeups.first() }
            retryDelay = (retryDelay * 2).coerceAtMost(15_000L)
            retry++
        }
    }

    LaunchedEffect(retry) {
        message = null
        transientUnavailable = false
        phase = CloudAuthPhase.CheckingSession
        var workspaceFailure: String? = null
        try {
            var status = host.fetchSession()
            var sessionGeneration = host.currentSessionGeneration()
            while (true) {
                if (!host.isSessionGenerationCurrent(sessionGeneration)) {
                    status = host.fetchSession()
                    sessionGeneration = host.currentSessionGeneration()
                    continue
                }
                if (!status.authenticated) {
                    tokenLabel = null
                    host.onSessionRevoked()
                    phase = CloudAuthPhase.BrowserSignIn
                    host.waitForSignIn(workspaceFailure)
                    workspaceFailure = null
                    if (host.isRendererUnrecoverable()) break
                    phase = CloudAuthPhase.CheckingSession
                    status = host.fetchSession()
                    sessionGeneration = host.currentSessionGeneration()
                    continue
                }
                if (status.businessProtocol != protocolVersion) {
                    tokenLabel = null
                    host.onSessionRevoked()
                    host.requestUpdateCheck(conflict = true)
                    message = protectBrowserDiagnostic(
                        "Cloud backend business protocol (${status.businessProtocol}) is incompatible with this Web client ($protocolVersion).",
                    )
                    phase = CloudAuthPhase.ReloadRequired
                    break
                }
                if (!host.isSessionGenerationCurrent(sessionGeneration)) {
                    status = host.fetchSession()
                    sessionGeneration = host.currentSessionGeneration()
                    continue
                }
                if (host.isRendererUnrecoverable()) {
                    tokenLabel = null
                    host.onWorkspaceActive(false, null, null)
                    break
                }

                signingOut = false
                checkingSignOutDrafts = false
                pendingSignOutConfirmation = null
                signOutFailure = null
                tokenLabel = status.tokenLabel
                phase = CloudAuthPhase.Authenticated
                var exitReason: WorkspaceExitReason? = null
                val sessionBackendInstanceId = status.backendInstanceId
                val sessionBackendScope = validBackendStorageScope(sessionBackendInstanceId)
                workspaceFailure = try {
                    val localStore = openLocalStore()
                    var barrierOwnsStore = false
                    var activeBarrier: BrowserLocalPersistenceBarrier? = null
                    var outerPrimaryFailure: Throwable? = null
                    try {
                        val (preloadedSidebarSeed, preloadedWorkspaceSeed) = withTimeoutOrNull(150L) {
                            coroutineScope {
                                val sidebarDeferred = async { preloadLocalSidebarSeed(localStore) }
                                val workspaceDeferred = async {
                                    sessionBackendScope?.let { preloadLocalWorkspaceSeed(localStore, it) }
                                }
                                sidebarDeferred.await() to workspaceDeferred.await()
                            }
                        } ?: (null to null)
                        val clearLocalBrowserDataAction: suspend () -> Unit = {
                            val barrier = activeBarrier
                            if (barrier != null) {
                                barrier.clearAllLocalBrowserData()
                            } else {
                                clearAllBrowserLocalStorage(localStore, sessionBackendScope)
                            }
                        }
                        var currentSession: ActiveWorkspaceSession? = null
                        host.withWorkspace(
                            initialSidebarSeed = preloadedSidebarSeed,
                            initialWorkspaceSeed = preloadedWorkspaceSeed,
                            clearLocalBrowserData = clearLocalBrowserDataAction,
                            onUpgradeRequired = {
                                val session = currentSession
                                if (session != null && activeWorkspace === session) {
                                    host.acceptWorkspaceUpgrade()
                                } else {
                                    false
                                }
                            },
                        ) { app ->
                            if (host.isRendererUnrecoverable()) {
                                return@withWorkspace
                            }
                            val exitSignal = CompletableDeferred<WorkspaceExitReason>()
                            val persistenceController = app.viewModel?.let { viewModel ->
                                BrowserLocalPersistenceController(
                                    scope = scope,
                                    viewModel = viewModel,
                                    store = localStore,
                                    backendInstanceId = sessionBackendInstanceId,
                                    sidebarSettings = app.sidebarSettings,
                                    preloadedSidebarSeed = preloadedSidebarSeed,
                                    preloadedWorkspaceSeed = preloadedWorkspaceSeed,
                                    toastHost = app.toastHost ?: viewModel.toastHost,
                                    registerPageFlush = registerPageFlush,
                                )
                            }
                            val barrier = BrowserLocalPersistenceBarrier(
                                store = localStore,
                                controller = persistenceController,
                                backendScope = sessionBackendScope,
                            )
                            val session = ActiveWorkspaceSession(
                                workspace = app,
                                barrier = barrier,
                                exitSignal = exitSignal,
                            )
                            barrierOwnsStore = true
                            activeBarrier = barrier
                            var barrierStarted = false
                            var primaryFailure: Throwable? = null
                            try {
                                // Start imperatively (frameless): never depend on Compose recomposition or DisposableEffect.
                                barrier.start()
                                barrierStarted = true
                                retryDelay = 1_000L
                                val flushBridge: (Boolean) -> Promise<JsString> = { forceVerify ->
                                    createFlushReceiptPromise { resolveJson ->
                                        val deferred = barrier.launchFlushForRecovery(forceVerify)
                                        if (deferred == null) {
                                            resolveJson(
                                                encodeFlushReceiptJson(
                                                    BrowserPersistenceFlushResult(
                                                        confirmed = false,
                                                        reason = "persistence-unregistered",
                                                    ),
                                                ).toJsString(),
                                            )
                                        } else {
                                            deferred.invokeOnCompletion { error ->
                                                val result = if (error != null || deferred.isCancelled) {
                                                    BrowserPersistenceFlushResult(confirmed = false, reason = "flush-cancelled")
                                                } else {
                                                    try {
                                                        deferred.getCompleted()
                                                    } catch (_: Throwable) {
                                                        BrowserPersistenceFlushResult(confirmed = false, reason = "flush-failed")
                                                    }
                                                }
                                                resolveJson(encodeFlushReceiptJson(result).toJsString())
                                            }
                                        }
                                    }
                                }
                                host.onWorkspaceActive(
                                    active = true,
                                    onBfCacheExpire = { diagnostic ->
                                        if (!session.signOutConfirmed) {
                                            exitSignal.complete(WorkspaceExitReason.Expired(diagnostic))
                                        }
                                    },
                                    onFlushPersistence = flushBridge,
                                )
                                currentSession = session
                                activeWorkspace = session
                                exitReason = coroutineScope {
                                    val expiryWatcher = launch {
                                        val diagnostic = app.authenticationExpired.first { it != null }
                                        if (diagnostic != null && !session.signOutConfirmed) {
                                            exitSignal.complete(WorkspaceExitReason.Expired(diagnostic))
                                        }
                                    }
                                    try {
                                        exitSignal.await()
                                    } finally {
                                        expiryWatcher.cancel()
                                    }
                                }
                            } catch (failure: Throwable) {
                                primaryFailure = failure
                                throw failure
                            } finally {
                                var cleanupFailure: Throwable? = null
                                fun recordCleanupFailure(failure: Throwable) {
                                    val existing = primaryFailure ?: cleanupFailure
                                    if (existing != null) {
                                        if (existing !== failure) {
                                            existing.addSuppressed(failure)
                                        }
                                    } else {
                                        cleanupFailure = failure
                                    }
                                }
                                if (barrierStarted && exitReason == null && !session.signOutConfirmed) {
                                    try {
                                        withContext(NonCancellable) {
                                            withTimeoutOrNull(1_500L) {
                                                barrier.flushWithReceipt(forceVerify = false)
                                            }
                                        }
                                    } catch (failure: Throwable) {
                                        recordCleanupFailure(failure)
                                    }
                                }
                                try {
                                    if (currentSession === session) currentSession = null
                                    host.onWorkspaceActive(false, null, null)
                                } catch (failure: Throwable) {
                                    recordCleanupFailure(failure)
                                } finally {
                                    if (currentSession === session) currentSession = null
                                    if (activeWorkspace === session) activeWorkspace = null
                                    if (pendingSignOutConfirmation === session) pendingSignOutConfirmation = null
                                    tokenLabel = null
                                }
                                try {
                                    barrier.closeAndAwait()
                                } catch (failure: Throwable) {
                                    recordCleanupFailure(failure)
                                }
                                if (primaryFailure == null) {
                                    cleanupFailure?.let { throw it }
                                }
                            }
                        }
                    } catch (failure: Throwable) {
                        outerPrimaryFailure = failure
                        throw failure
                    } finally {
                        if (!barrierOwnsStore) {
                            withContext(NonCancellable) {
                                try {
                                    localStore.closeAsync()
                                } catch (closeFailure: Throwable) {
                                    val existing = outerPrimaryFailure
                                    if (existing != null) {
                                        if (existing !== closeFailure) {
                                            existing.addSuppressed(closeFailure)
                                        }
                                    } else {
                                        throw closeFailure
                                    }
                                }
                            }
                        }
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    when {
                        failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) -> throw failure
                        failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) -> {
                            exitReason = WorkspaceExitReason.Expired(failure.browserDiagnostic())
                            null
                        }
                        else -> {
                            transientUnavailable = failure is TemporaryBrowserSessionFailure || failure.isRetryableFrontendReadFailure()
                            if (failure.isConnectionOutage()) host.requestUpdateCheck(conflict = false)
                            failure.browserDiagnostic()
                        }
                    }
                } finally {
                    activeWorkspace = null
                    checkingSignOutDrafts = false
                    pendingSignOutConfirmation = null
                    tokenLabel = null
                }

                if (host.isRendererUnrecoverable() && exitReason == null) {
                    break
                }

                when (val reason = exitReason) {
                    is WorkspaceExitReason.SignedOut -> {
                        host.onSessionRevoked()
                        signingOut = false
                        signOutFailure = null
                        phase = CloudAuthPhase.BrowserSignIn
                        host.waitForSignIn(workspaceFailure)
                        workspaceFailure = null
                        if (host.isRendererUnrecoverable()) break
                        phase = CloudAuthPhase.CheckingSession
                        status = host.fetchSession()
                        sessionGeneration = host.currentSessionGeneration()
                        continue
                    }
                    is WorkspaceExitReason.Expired -> {
                        host.onSessionRevoked()
                        signingOut = false
                        signOutFailure = null
                        message = listOfNotNull(
                            "Authentication expired. Sign in again.",
                            protectBrowserDiagnostic(reason.diagnostic),
                            workspaceFailure,
                        ).joinToString("\n")
                        workspaceFailure = null
                        phase = CloudAuthPhase.BrowserSignIn
                        host.waitForSignIn(message)
                        message = null
                        if (host.isRendererUnrecoverable()) break
                        phase = CloudAuthPhase.CheckingSession
                        status = host.fetchSession()
                        sessionGeneration = host.currentSessionGeneration()
                        continue
                    }
                    null -> Unit
                }

                // Distinguish expiry/revocation from a protocol mismatch or failed transport.
                // The failed client/application scopes and persistence barrier have closed before handing back to the DOM.
                if (!transientUnavailable) {
                    status = host.fetchSession()
                    sessionGeneration = host.currentSessionGeneration()
                    if (!status.authenticated) continue
                }
                if (workspaceFailure != null && !transientUnavailable) {
                    host.onSessionRevoked()
                }
                message = workspaceFailure ?: "The cloud connection closed before establishing a workspace."
                phase = CloudAuthPhase.Unavailable
                break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            tokenLabel = null
            val reload = failure is ReleaseMismatchSessionFailure || failure is ProtocolConflictSessionFailure ||
                failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)
            if (reload) {
                host.onSessionRevoked()
            }
            // Session conflicts and TemporaryBrowserSessionFailure already signalled in workspaceSession().
            if (failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
                host.requestUpdateCheck(conflict = true)
            } else if (failure.isConnectionOutage()) {
                host.requestUpdateCheck(conflict = false)
            }
            transientUnavailable = failure is TemporaryBrowserSessionFailure || failure.isRetryableFrontendReadFailure()
            message = listOfNotNull(workspaceFailure, failure.browserDiagnostic()).joinToString("\n")
            phase = if (reload) CloudAuthPhase.ReloadRequired else CloudAuthPhase.Unavailable
        }
    }

    fun performSignOut(target: ActiveWorkspaceSession) {
        if (signingOut || phase != CloudAuthPhase.Authenticated || activeWorkspace !== target) return
        pendingSignOutConfirmation = null
        signingOut = true
        signOutFailure = null
        tokenLabel = null
        target.signOutConfirmed = true
        host.onSignOutStarted()
        scope.launch {
            try {
                // Stop persistence write loops before clearing Backend(b) business namespaces; preserve Device UI preferences.
                withContext(NonCancellable) {
                    try {
                        target.barrier.stopControllerAndClearBackendData()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        logBrowserPersistenceWarning(
                            "Failed to clear backend local storage during sign-out: ${failure.message ?: failure::class.simpleName}",
                        )
                    }
                }
                host.signOut()
                // Discard late logout receipts if the workspace has already switched generation.
                if (activeWorkspace === target) {
                    target.exitSignal.complete(WorkspaceExitReason.SignedOut)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (activeWorkspace === target) {
                    if (target.workspace.authenticationExpired.value != null) {
                        target.exitSignal.complete(WorkspaceExitReason.SignedOut)
                    } else {
                        target.signOutConfirmed = false
                        signOutFailure = failure.browserDiagnostic()
                        signingOut = false
                        host.onSignOutAborted()
                    }
                }
            }
        }
    }

    fun requestSignOut() {
        val target = activeWorkspace
        if (signingOut || checkingSignOutDrafts || phase != CloudAuthPhase.Authenticated || target == null) return
        signOutFailure = null
        checkingSignOutDrafts = true
        scope.launch {
            val hasDrafts = try {
                target.barrier.hasUnsentDrafts()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            } finally {
                checkingSignOutDrafts = false
            }
            if (activeWorkspace !== target || signingOut || phase != CloudAuthPhase.Authenticated) return@launch
            if (hasDrafts) {
                pendingSignOutConfirmation = target
            } else {
                performSignOut(target)
            }
        }
    }

    if (phase == CloudAuthPhase.BrowserSignIn) return

    val active = activeWorkspace.takeIf { phase == CloudAuthPhase.Authenticated }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize()) {
            if (active == null) {
                Text(
                    "Kodex",
                    Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 12.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.titleSmall,
                )
                HorizontalDivider(color = colors.outlineVariant)
            }
            val authenticatedSession = active
            when {
                authenticatedSession != null -> {
                    val authenticatedApp = authenticatedSession.workspace
                    val localStore = authenticatedSession.barrier.store
                    CompositionLocalProvider(LocalClientLocalStore provides localStore) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            authenticatedApp.content(
                                webWorkspaceCapabilities,
                                BrowserSessionDisplay(
                                    label = tokenLabel,
                                    signOut = BrowserSignOutAction(
                                        pending = signingOut || checkingSignOutDrafts,
                                        failure = signOutFailure,
                                        request = ::requestSignOut,
                                        confirmationMessage = if (pendingSignOutConfirmation === authenticatedSession) {
                                            "You have unsent drafts. Signing out will clear your unsent drafts and open workspace tabs stored in this browser for this backend."
                                        } else {
                                            null
                                        },
                                        confirm = { performSignOut(authenticatedSession) },
                                        dismissConfirmation = {
                                            if (pendingSignOutConfirmation === authenticatedSession) {
                                                pendingSignOutConfirmation = null
                                            }
                                        },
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
                    val title = "Cloud Connection Unavailable"
                    Box(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)
                            .semantics { paneTitle = title },
                    ) {
                        Box(Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
                            UiColumn {
                                UiText(title, UiTextRole.Title)
                                message?.let { UiProse(it, UiTextRole.Error) }
                                UiActions {
                                    if (phase == CloudAuthPhase.ReloadRequired) {
                                        UiAction("Reload Kodex Web", onClick = { host.reloadForUpdateNow() },
                                            autoFocus = true, role = UiActionRole.Primary)
                                    } else {
                                        UiAction("Retry", onClick = { retryDelay = 1_000L; retry++ },
                                            autoFocus = true, role = UiActionRole.Primary)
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
    val backendInstanceId: String?
    val generation: Int
    val httpStatus: Int
    val releaseMismatch: Boolean
    val protocolMismatch: Boolean
    val failure: String?
    val transientUnavailable: Boolean
}

@JsFun("""(promise, onReady, onError) => {
    Promise.resolve(promise).then(
        () => { onReady(); },
        (error) => { onError(error); }
    );
}""")
private external fun observeSkikoReadiness(
    promise: Promise<JsAny?>,
    onReady: () -> Unit,
    onError: (JsAny?) -> Unit,
)

@JsFun("(protocol) => { globalThis.kodexBrowserAuth?.registerProtocol?.(protocol); }")
private external fun registerBrowserProtocol(protocol: String)

@JsFun("(conflict) => { globalThis.kodexBrowserAuth?.requestUpdateCheck?.(conflict); }")
private external fun requestBrowserUpdateCheck(conflict: Boolean)

@JsFun("""() => {
    try {
        const accept = globalThis.kodexBrowserAuth?.acceptWorkspaceUpgrade;
        if (typeof accept !== "function") return false;
        return accept() === true;
    } catch {
        return false;
    }
}""")
private external fun acceptBrowserWorkspaceUpgrade(): Boolean

@JsFun("() => { if (typeof globalThis.kodexBrowserAuth?.reloadForUpdateNow === 'function') { globalThis.kodexBrowserAuth.reloadForUpdateNow(); } else { location.reload(); } }")
private external fun reloadBrowserForUpdateNow()

@JsFun("() => { globalThis.kodexBrowserAuth?.markAppAwaitingReady?.(); }")
private external fun markBrowserAppAwaitingReady()

@JsFun("() => globalThis.kodexBrowserAuth?.isAuthAdmitted?.() ?? true")
private external fun isBrowserAuthAdmitted(): Boolean

@JsFun("""(mount) => {
    const register = globalThis.kodexBrowserAuth?.registerAppMount;
    if (typeof register !== "function") return false;
    return Boolean(register(mount));
}""")
private external fun registerBrowserAppMount(mount: () -> Unit): Boolean

@JsFun("""(error) => {
    const auth = globalThis.kodexBrowserAuth;
    if (typeof auth?.reportModuleFailure === "function") {
        auth.reportModuleFailure(error);
    } else {
        globalThis.__kodexBootGuard?.markModuleFailure?.(String(error ?? "Skiko runtime failed."));
    }
}""")
private external fun reportBrowserSkikoFailure(error: JsAny?)

@JsFun("() => { globalThis.__kodexBootGuard?.markAppMounted?.(); }")
private external fun markBootAppMounted()

@JsFun("() => globalThis.kodexBrowserAuth?.takeHandoffSession?.() ?? null")
private external fun takeBrowserHandoffSession(): BrowserSessionResult?

@JsFun("() => globalThis.kodexBrowserAuth.workspaceSession()")
private external fun fetchBrowserSession(): Promise<BrowserSessionResult>

@JsFun("(generation) => globalThis.kodexBrowserAuth?.isCurrentGeneration?.(generation) ?? true")
private external fun isBrowserSessionGenerationCurrent(generation: Int): Boolean

@JsFun("() => { globalThis.kodexBrowserAuth?.onSignOutStarted?.(); }")
private external fun notifyBrowserSignOutStarted()

@JsFun("() => { globalThis.kodexBrowserAuth?.onSignOutAborted?.(); }")
private external fun notifyBrowserSignOutAborted()

@JsFun("() => { globalThis.kodexBrowserAuth?.onSessionRevoked?.(); }")
private external fun revokeBrowserSessionUi()

@JsFun("""(onBfCacheExpire, onFlushPersistence) => {
    globalThis.kodexBrowserAuth?.setWorkspaceLifecycle?.(true, {
        onBfCacheExpire: (diagnostic) => onBfCacheExpire(String(diagnostic ?? "Session expired.")),
        flushPersistence: typeof onFlushPersistence === "function"
            ? (forceVerify) => Promise.resolve(onFlushPersistence(Boolean(forceVerify))).then((raw) => {
                try {
                    return JSON.parse(String(raw ?? "{}"));
                } catch {
                    return { confirmed: false, reason: "invalid-flush-receipt" };
                }
            })
            : null,
    });
}""")
private external fun activateBrowserWorkspaceLifecycle(
    onBfCacheExpire: (String) -> Unit,
    onFlushPersistence: ((Boolean) -> Promise<JsString>)?,
)

@JsFun("() => { globalThis.kodexBrowserAuth?.setWorkspaceLifecycle?.(false, null); }")
private external fun deactivateBrowserWorkspaceLifecycle()

@JsFun("() => Boolean(globalThis.kodexBrowserAuth?.isRendererUnrecoverable?.())")
private external fun isBrowserRendererUnrecoverable(): Boolean

@JsFun("() => { globalThis.kodexBrowserAuth?.ensureRendererFailureListener?.(); }")
private external fun ensureBrowserRendererFailureListener()

@JsFun("(executor) => new Promise((resolve) => { executor(resolve); })")
private external fun createFlushReceiptPromise(executor: ((JsString) -> Unit) -> Unit): Promise<JsString>

private fun encodeFlushReceiptJson(result: BrowserPersistenceFlushResult): String = buildJsonObject {
    put("confirmed", result.confirmed)
    put("reason", result.reason)
}.toString()

@JsFun("(onResume) => { globalThis.kodexBrowserAuth?.setKotlinResumeHook?.(onResume); }")
private external fun setBrowserKotlinResumeHook(onResume: () -> Unit)

@JsFun("() => { globalThis.kodexBrowserAuth?.setKotlinResumeHook?.(null); }")
private external fun clearBrowserKotlinResumeHook()

@JsFun("(text) => globalThis.kodexBrowserAuth?.diagnosticText(text) ?? text")
private external fun protectBrowserDiagnostic(text: String): String

@JsFun("() => globalThis.kodexBrowserAuth.signOutDiagnostic()")
private external fun signOutBrowserSession(): Promise<JsString?>

@JsFun("(reason) => globalThis.kodexBrowserAuth.waitForSignIn(reason)")
private external fun waitForBrowserSignIn(reason: String?): Promise<JsAny?>
