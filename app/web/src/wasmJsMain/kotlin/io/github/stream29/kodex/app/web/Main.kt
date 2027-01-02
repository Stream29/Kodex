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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.cli.settings.opfsUserPartitionKey
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.web.renderer.ui.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.app.ui.compose.BrowserSessionDisplay
import io.github.stream29.kodex.app.ui.compose.BrowserSignOutAction
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.FrontendToastOverlay
import io.github.stream29.kodex.app.ui.compose.openBrowserExternalUrl
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentOpenLocalState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentPreviewState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SessionOpenResult
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarLocalSeed
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerSubmissionState
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputState
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputSubmissionState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.WorkspaceLocalSeed
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.isRetryableFrontendReadFailure
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.cli.settings.BrowserDataClearAction
import io.github.stream29.kodex.cli.settings.BrowserDataClearUi
import io.github.stream29.kodex.cli.settings.LocalBrowserDataClear
import io.github.stream29.kodex.cli.settings.LocalBrowserPushSettings
import io.github.stream29.kodex.cli.rpc.BrowserPushCheck
import io.github.stream29.kodex.cli.rpc.browserPush
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheAccountScope
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheClearOutcome
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheStore
import io.github.stream29.kodex.frontend.rpc.cache.FrontendWorkspaceCache
import io.github.stream29.kodex.rpc.browser.browserWebPushClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.WebPushRegistration
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import io.github.stream29.kodex.rpc.browser.CloudSessionException
import io.github.stream29.kodex.rpc.browser.CloudSessionStatus
import io.github.stream29.kodex.rpc.browser.withCloudBrowserBusinessClient
import io.github.stream29.kodex.rpc.browser.resolveBrowserBackendUrl
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.utils.browser.addBrowserEventListener
import io.github.stream29.kodex.utils.browser.isBrowserDocumentHidden
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreLocation
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.HTMLElement
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.unsafeCast
import kotlinx.serialization.json.Json

private enum class CloudAuthPhase {
    CheckingSession,
    Authenticated,
    BrowserSignIn,
    Unavailable,
    ReloadRequired,
}

private const val PasswordChangedMessage = "Password changed. Sign in again."
private const val PasswordChangePendingMessage = "Session ended. Checking password change result…"
private const val AutoReloadEditQuietWindowMs: Double = 5_000.0

/**
 * Tracks in-flight non-replayable writes, finite transfers, and latched unknown-outcome writes
 * independently of popup or dialog lifetimes so unconfirmed mutations never allow auto-reload.
 */
private class WorkspaceMutationTracker {
    var inFlightBusinessWrites: Int = 0
    var inFlightPushWrites: Int = 0
    var unknownOutcomeCount: Int = 0
    var fileContent: BrowserEnvironmentFileContent? = null

    val unconfirmedWritePending: Boolean
        get() = unknownOutcomeCount > 0

    fun recordUnknownOutcome() {
        unknownOutcomeCount++
    }

    fun hasActiveOperation(): Boolean =
        inFlightBusinessWrites > 0 || inFlightPushWrites > 0 || fileContent?.hasActiveTransfers == true
}

private class TrackingBusinessHttpClient(
    private val delegate: BusinessHttpClient,
    private val tracker: WorkspaceMutationTracker,
) : BusinessHttpClient {
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>,
        parameters: P,
        body: B,
        mayRetry: () -> Boolean,
    ): R {
        val track = (route.recovery == BusinessRecovery.NeverReplay || route.recovery == BusinessRecovery.TurnControl) &&
            route.id != GlobalBusinessRoutes.reportFrontendError.id
        if (!track) return delegate.unary(route, parameters, body, mayRetry)
        tracker.inFlightBusinessWrites++
        return try {
            delegate.unary(route, parameters, body, mayRetry)
        } catch (failure: Throwable) {
            if (!failure.isDefiniteNonAppliedBusinessFailure()) {
                tracker.recordUnknownOutcome()
            }
            throw failure
        } finally {
            tracker.inFlightBusinessWrites--
        }
    }

    override fun <P, B, R> snapshots(
        route: BusinessHttpRoute<P, B, R>,
        parameters: P,
        body: B,
    ): Flow<R> = delegate.snapshots(route, parameters, body)

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> =
        delegate.oauthAttemptStates(ref)

    override suspend fun listUserNotificationHooks(kind: UserNotificationHookKind): List<UserNotificationHook> {
        tracker.inFlightBusinessWrites++
        return try {
            delegate.listUserNotificationHooks(kind)
        } finally {
            tracker.inFlightBusinessWrites--
        }
    }
}

private class TrackingWebPushClient(
    private val delegate: WebPushClient,
    private val tracker: WorkspaceMutationTracker,
) : WebPushClient {
    override suspend fun current(root: Int?): WebPushStatus = delegate.current(root)

    override suspend fun change(update: WebPushUpdate): WebPushStatus {
        tracker.inFlightPushWrites++
        return try {
            delegate.change(update)
        } catch (failure: Throwable) {
            if (!failure.isDefiniteNonAppliedPushFailure()) {
                tracker.recordUnknownOutcome()
            }
            throw failure
        } finally {
            tracker.inFlightPushWrites--
        }
    }
}

private sealed interface WorkspaceExitReason {
    data object SignedOut : WorkspaceExitReason
    data object PasswordChanged : WorkspaceExitReason
    data object RoleChanged : WorkspaceExitReason
    data class Expired(val diagnostic: String?, val knownRoleChanged: Boolean = false) : WorkspaceExitReason
}

private val WorkspaceExitReason.clearsBusinessData: Boolean
    get() = this != WorkspaceExitReason.RoleChanged

private val WorkspaceExitReason.clearsClientCache: Boolean
    get() = when (this) {
        WorkspaceExitReason.SignedOut,
        WorkspaceExitReason.PasswordChanged,
        WorkspaceExitReason.RoleChanged,
        is WorkspaceExitReason.Expired,
        -> true
    }

private val WorkspaceExitReason.clientCacheClearLabel: String
    get() = when (this) {
        WorkspaceExitReason.SignedOut -> "Sign-out"
        WorkspaceExitReason.PasswordChanged -> "Password change"
        WorkspaceExitReason.RoleChanged -> "Role change"
        is WorkspaceExitReason.Expired -> "Authentication expiry"
    }

// The workspace VM is already bound to the backend checked at admission.
private fun UserContext.identityChange(userId: UserId?, tenantId: TenantId?, role: TenantRole?): WorkspaceExitReason? =
    when {
        userId != this.userId || tenantId != this.tenantId || role == null ->
            WorkspaceExitReason.Expired("Workspace account changed.")
        role != this.role -> WorkspaceExitReason.RoleChanged
        else -> null
    }

private fun resolveWorkspaceExit(
    trigger: WorkspaceExitReason?,
    identityChange: WorkspaceExitReason?,
    authenticationExpired: String? = null,
    staleHandoff: Boolean = false,
    passwordChangePendingOrConfirmed: Boolean = false,
): WorkspaceExitReason? {
    if (trigger == WorkspaceExitReason.SignedOut || trigger == WorkspaceExitReason.PasswordChanged) return trigger
    val changed = trigger == WorkspaceExitReason.RoleChanged || identityChange == WorkspaceExitReason.RoleChanged
    val diagnostic = authenticationExpired
        ?: (trigger as? WorkspaceExitReason.Expired)?.diagnostic
        ?: (identityChange as? WorkspaceExitReason.Expired)?.diagnostic
        ?: "Session changed while opening the workspace.".takeIf { staleHandoff }
    return when {
        diagnostic != null -> WorkspaceExitReason.Expired(diagnostic, knownRoleChanged = changed)
        !changed -> null
        passwordChangePendingOrConfirmed -> WorkspaceExitReason.Expired(null, knownRoleChanged = true)
        else -> WorkspaceExitReason.RoleChanged
    }
}

private class InFlightPasswordChange(
    val caller: UserContext,
    val result: Deferred<Boolean>,
)

internal interface PasswordChangeSession {
    fun canSubmit(caller: UserContext): Boolean
    fun matchesCurrentCaller(caller: UserContext): Boolean
    fun isAcceptingCommands(): Boolean
    fun currentIdentity(): UserContext?
    fun onPasswordChanged()
}

/**
 * Runs at most one already-admitted browser G06 call on the outer app scope so closing the
 * workspace and canceling frontendJob (SSE and other RPCs) does not abort it before its own
 * HttpBusinessClient deadline expires. Unsent calls are rejected once the session stops accepting.
 */
internal class PasswordChangeRunner(
    private val outerScope: CoroutineScope,
) {
    private var boundSession: PasswordChangeSession? = null
    private var readIdentity: (() -> UserContext?)? = null
    private var activeAttempt: InFlightPasswordChange? = null
    private var unconfirmedOutcome: Boolean = false

    fun bind(session: PasswordChangeSession): AutoCloseable {
        boundSession = session
        readIdentity = session::currentIdentity
        return AutoCloseable {
            if (boundSession === session) {
                boundSession = null
            }
        }
    }

    fun hasDispatchedInFlight(caller: UserContext): Boolean =
        activeAttempt?.let { it.caller == caller && it.result.isActive } == true

    fun hasActiveAttempt(): Boolean =
        activeAttempt?.let { !it.result.isCompleted || it.result.getCompleted() } == true

    fun hasUnconfirmedOutcome(): Boolean = unconfirmedOutcome

    fun pendingOrConfirmed(caller: UserContext): Boolean =
        activeAttempt?.let { it.caller == caller && (!it.result.isCompleted || it.result.getCompleted()) } == true

    suspend fun awaitConfirmedForExit(sessionCaller: UserContext): Boolean {
        val attempt = activeAttempt ?: return false
        activeAttempt = null
        if (attempt.caller != sessionCaller) return false
        val currentIdentity = readIdentity?.invoke()
        if (currentIdentity != null && currentIdentity != sessionCaller) return false
        return try {
            attempt.result.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    fun clear() {
        boundSession = null
        readIdentity = null
        activeAttempt = null
        unconfirmedOutcome = false
    }

    suspend fun run(
        caller: UserContext,
        call: suspend () -> AccessPasswordChangeResult,
    ): AccessPasswordChangeResult {
        val session = boundSession
        if (session == null || !session.canSubmit(caller)) {
            throw CancellationException("Session is no longer active; password change was not sent.")
        }
        if (activeAttempt?.result?.isActive == true) {
            throw IllegalStateException("A password change request is already in progress.")
        }
        val outcome = CompletableDeferred<Boolean>()
        val attempt = InFlightPasswordChange(caller, outcome)
        var callDispatched = false
        var acceptedAttempt = false
        val job = outerScope.async<Result<AccessPasswordChangeResult>>(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Re-check synchronously before entering call(), which dispatches fetch() before suspending.
                if (!session.canSubmit(caller)) {
                    outcome.complete(false)
                    throw CancellationException("Session closed before password change was sent.")
                }
                callDispatched = true
                acceptedAttempt = true
                activeAttempt = attempt
                val reply = call()
                val changed = reply == AccessPasswordChangeResult.Changed
                outcome.complete(changed)
                if (changed && session.matchesCurrentCaller(caller) && session.isAcceptingCommands()) {
                    session.onPasswordChanged()
                }
                Result.success(reply)
            } catch (cancelled: CancellationException) {
                if (callDispatched) {
                    unconfirmedOutcome = true
                }
                outcome.complete(false)
                throw cancelled
            } catch (failure: Throwable) {
                // Latch unknown outcomes so closing Settings after an unconfirmed G06 write never allows auto-reload.
                if (callDispatched && !failure.isDefiniteNonAppliedBusinessFailure()) {
                    unconfirmedOutcome = true
                }
                // Return non-cancellation failures in Result so outerScope (rememberCoroutineScope) is never canceled.
                outcome.complete(false)
                Result.failure(failure)
            } finally {
                if (!outcome.isCompleted) outcome.complete(false)
            }
        }
        job.invokeOnCompletion {
            if (!outcome.isCompleted) outcome.complete(false)
        }
        try {
            return job.await().getOrThrow()
        } catch (cancelled: CancellationException) {
            if (!callDispatched) {
                outcome.complete(false)
                job.cancel(cancelled)
                if (acceptedAttempt && activeAttempt === attempt) activeAttempt = null
            }
            throw cancelled
        }
    }
}

private fun clearPageVisible(): Boolean =
    !isBrowserDocumentHidden() && (WebReflect.get(document, "visibilityState") as? JsString)?.toString() == "visible"

private fun onPushPageHidden(onHidden: () -> Unit): AutoCloseable {
    val hideSub = addBrowserEventListener(window, "pagehide") { onHidden() }
    val visibilitySub = try {
        addBrowserEventListener(document, "visibilitychange") { if (!clearPageVisible()) onHidden() }
    } catch (failure: Throwable) {
        hideSub.dispose()
        throw failure
    }
    if (!clearPageVisible()) onHidden()
    return AutoCloseable {
        hideSub.dispose()
        visibilitySub.dispose()
    }
}

private external interface QuestionTarget : JsAny {
    val root: Int
    val binding: String
    val version: String
}

private fun pushAdmitted(): Boolean {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return false
    return hasWebFn(auth, "pushAdmitted") && auth.pushAdmitted()
}

private fun registerQuestionWindowAction(read: () -> String): (() -> Unit)? {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return null
    return if (hasWebFn(auth, "registerQuestionWindowAction")) auth.registerQuestionWindowAction(read) else null
}

private fun inspectBrowserPush(key: String, fingerprint: String?): Promise<JsString> =
    requireBrowserAuth().inspectBrowserPush(key, fingerprint)

private fun subscribeBrowserPush(key: String): Promise<JsString> =
    requireBrowserAuth().subscribeBrowserPush(key)

private fun sameQuestionTarget(a: QuestionTarget, b: QuestionTarget): Boolean =
    WebObjectStatics.isSame(a, b)

private fun watchBrowserPush(
    open: (QuestionTarget, () -> Boolean, () -> Boolean) -> Unit,
    refresh: () -> Unit,
): (() -> Unit)? {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return null
    return if (hasWebFn(auth, "watchBrowserPush")) auth.watchBrowserPush(open, refresh) else null
}

@Composable
private fun BrowserPushEffect(session: ActiveWorkspaceSession) {
    val push = session.push
    DisposableEffect(session, push) {
        push.refreshWorkspace()
        var attempt: Job? = null
        val unregister = watchBrowserPush({ target, current, clear ->
            attempt?.cancel()
            attempt = session.openQuestion(target, current, clear)
        }, push::refreshWorkspace)
        onDispose {
            unregister?.invoke()
            attempt?.cancel()
        }
    }
}

private class SignOutRequest(val target: ActiveWorkspaceSession) {
    var checking by mutableStateOf(true)
}

private class ActiveWorkspaceSession(
    val workspace: CloudWorkspace,
    val barrier: BrowserLocalPersistenceBarrier,
    val exitSignal: CompletableDeferred<WorkspaceExitReason>,
    val scope: CoroutineScope,
    protocolVersion: String,
    private val caller: UserContext,
    private val passwordChange: PasswordChangeRunner,
    private val clearAccountCache: suspend () -> ClientCacheClearOutcome,
    private val detachClientCache: () -> Unit,
    private val revoke: (ActiveWorkspaceSession, Boolean, String?) -> Unit,
    private val isPublished: (ActiveWorkspaceSession) -> Boolean,
) {
    private val pushTracker = WorkspaceMutationTracker()

    val push = browserPush(
        scope, TrackingWebPushClient(browserWebPushClient(protocolVersion), pushTracker),
        acceptsCommands = { acceptsCommands() && pushAdmitted() },
        pageVisible = { clearPageVisible() },
        onPageHidden = ::onPushPageHidden,
        inspect = { key, fingerprint -> BrowserPushCheck.valueOf(inspectBrowserPush(key, fingerprint).await().toString()) },
        subscribe = { key ->
            Json.decodeFromString(WebPushRegistration.serializer(), subscribeBrowserPush(key).await().toString())
        },
    )

    // The selection intent belongs to the click, not to any one listener or session check.
    private var question: Question? = null

    private inner class Question(val target: QuestionTarget, private val clear: () -> Boolean) {
        val request = scope.async {
            try {
                requireNotNull(workspace.viewModel).beginSessionOpen(AgentId(target.root))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                finish()
                null
            }
        }

        fun finish() {
            if (clear() && question === this) question = null
        }
    }

    fun openQuestion(target: QuestionTarget, current: () -> Boolean, clear: () -> Boolean): Job? {
        if (!current() || !acceptsCommands() || !pushAdmitted()) return null
        val click = question?.takeIf { sameQuestionTarget(it.target, target) }
            ?: Question(target, clear).also { question = it }
        return scope.launch {
            fun admitted() = isActive && current() && acceptsCommands() && pushAdmitted()
            val intent = click.request.await() ?: return@launch
            if (!admitted() || barrier.controller?.awaitTabsRestored() == false) return@launch
            while (admitted()) {
                val pending = push.pendingChange()
                if (pending != null) {
                    pending()
                    continue
                }
                val valid = try {
                    push.checkOpen(target.root, target.binding, target.version)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    if (failure.isRetryableFrontendReadFailure()) return@launch
                    null
                }
                if (!admitted()) return@launch
                if (valid == null) return@launch click.finish()
                var blocked = push.pendingChange()
                if (blocked == null) {
                    val result = try {
                        intent.tryOpen {
                            if (!admitted()) return@tryOpen false
                            blocked = push.pendingChange()
                            blocked == null && valid()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        // Selection may already have been published. Never replay it.
                        return@launch click.finish()
                    }
                    if (result != SessionOpenResult.Recheck) return@launch click.finish()
                    if (!admitted()) return@launch
                    if (blocked == null) {
                        if (!valid()) click.finish()
                        return@launch
                    }
                }
                // Remember the exact write even if it finished during tab cleanup.
                blocked?.invoke()
            }
        }
    }

    private var exiting = false
    private var clearJob: Job? = null
    private val clearUi = MutableStateFlow<BrowserDataClearUi>(BrowserDataClearUi.Idle)
    private val readOnlyUi = clearUi.asStateFlow()
    private val targets = "Only this account on this backend: drafts, saved workspace tabs, sidebar and preview preferences, " +
        "new-session overrides, recent folders, expanded items in catalogs and file trees, and cached history summaries."
    private val clearNotice = "$targets\n\nOther accounts, cloud data and credentials are not affected.\n\n" +
        "This doesn’t sign you out. It doesn’t close workspace tabs or erase text from open editors. " +
        "Pending saves may be canceled, and drafts may not be available after a reload. Open workspaces may save data again.\n\n" +
        "Closing Settings won’t stop clearing. This isn’t a snapshot: local data added or changed after you confirm " +
        "and before clearing finishes may also be affected."

    private fun isLive(): Boolean = !exiting && scope.isActive && !exitSignal.isCompleted && isPublished(this)

    fun acceptsCommands(): Boolean = isLive() && workspace.authenticationExpired.value == null && matchesCurrentCaller(caller)

    fun expire(diagnostic: String) = exit(WorkspaceExitReason.Expired(diagnostic))

    fun matchesCurrentCaller(submittedCaller: UserContext): Boolean {
        if (submittedCaller != caller) return false
        val currentIdentity = workspace.viewModel?.identity?.value?.let {
            UserContext(it.userId, it.tenantId, it.role)
        }
        return currentIdentity == null || currentIdentity == caller
    }

    fun canSubmitPasswordChange(submittedCaller: UserContext): Boolean =
        acceptsCommands() && matchesCurrentCaller(submittedCaller)

    fun isClearingBrowserData(): Boolean =
        clearJob != null || clearUi.value == BrowserDataClearUi.Running

    /**
     * Synchronous safety query for automatic update reload. Returns a structured report carrying
     * static blocker reason and whether prior background local persistence failed (`saveFailure` /
     * `retrySaveRequired`); never collects editor text, secrets, or user content.
     */
    fun evaluateAutoReloadSafety(signOutPending: Boolean): AutoReloadSafetyReport {
        if (!isLive() || workspace.authenticationExpired.value != null) {
            return AutoReloadSafetyReport(safe = false, reason = "workspace-inactive")
        }
        if (signOutPending) {
            return AutoReloadSafetyReport(safe = false, reason = "sign-out-pending")
        }
        if (isClearingBrowserData()) {
            return AutoReloadSafetyReport(safe = false, reason = "browser-data-clear-running")
        }

        val persistenceBlock = barrier.inspectAutoReloadBlock()
        val saveFailure = persistenceBlock?.retrySaveRequired == true
        fun blocked(reason: String) = AutoReloadSafetyReport(
            safe = false,
            reason = reason,
            saveFailure = saveFailure,
            retrySaveRequired = saveFailure,
        )

        if (passwordChange.hasActiveAttempt()) return blocked("password-change-in-flight")
        if (passwordChange.hasUnconfirmedOutcome()) return blocked("password-change-unconfirmed")
        if (push.pendingChange() != null || pushTracker.hasActiveOperation()) return blocked("browser-push-updating")
        if (pushTracker.unconfirmedWritePending) return blocked("browser-push-unconfirmed")
        if (workspace.hasActiveMutations()) return blocked("in-flight-write-or-transfer")
        if (workspace.hasUnconfirmedWrites()) return blocked("unconfirmed-write-pending")

        val interaction = readBrowserWorkspaceInteractionSnapshot()
        if (interaction.hasActiveImeComposition) return blocked("ime-composing")
        if (interaction.hasActiveModalOverlay) return blocked("modal-overlay-open")
        val elapsedSinceEdit = interaction.msSinceLastEditActivity
        if (elapsedSinceEdit != null && elapsedSinceEdit < AutoReloadEditQuietWindowMs) {
            return blocked("editing-recently-active")
        }

        val viewModel = workspace.viewModel ?: return blocked("viewmodel-missing")
        if (viewModel.popup.value != ApplicationPopupState.Closed) return blocked("application-popup-open")

        viewModel.environmentPreview?.let { preview ->
            if (preview.pendingReplacement.value) return blocked("file-pending-replacement")
            val previewFile = preview.state.value as? EnvironmentPreviewState.File
            if (previewFile != null) {
                if (previewFile.editSession != null) return blocked("file-edit-session")
                if (previewFile.openLocalState is EnvironmentOpenLocalState.Opening) {
                    return blocked("file-open-local-in-flight")
                }
            }
        }

        val newSession = viewModel.newSession
        if (newSession.submitting.value) return blocked("new-session-submitting")
        if (newSession.hasPendingFirstSubmit) return blocked("new-session-pending-retry")
        when (val submission = newSession.composer.state.value.submission) {
            is ComposerSubmissionState.Submitting -> return blocked("composer-submitting")
            is ComposerSubmissionState.Failed -> if (submission.failure.cause.isUnconfirmedWrite()) {
                return blocked("composer-submit-unknown")
            }
            ComposerSubmissionState.Editing -> Unit
        }

        for (tab in viewModel.navigation.value.tabs) {
            val agent = tab.agent.value ?: continue
            if (agent.timelineCommandInProgress.value) return blocked("timeline-command-in-progress")
            when (val submission = agent.composer.state.value.submission) {
                is ComposerSubmissionState.Submitting -> return blocked("composer-submitting")
                is ComposerSubmissionState.Failed -> if (submission.failure.cause.isUnconfirmedWrite()) {
                    return blocked("composer-submit-unknown")
                }
                ComposerSubmissionState.Editing -> Unit
            }
            val ask = agent.requestUserInput.state.value as? RequestUserInputState.Pending
            if (ask != null) {
                when (ask.submission) {
                    RequestUserInputSubmissionState.Submitting -> return blocked("ask-submitting")
                    RequestUserInputSubmissionState.Accepted -> return blocked("ask-settling")
                    is RequestUserInputSubmissionState.Failed -> return blocked("ask-failed-unpersisted")
                    RequestUserInputSubmissionState.Editing -> if (ask.answers.isNotEmpty()) {
                        return blocked("ask-unpersisted-draft")
                    }
                }
            }
        }

        if (persistenceBlock != null) {
            return AutoReloadSafetyReport(
                safe = false,
                reason = persistenceBlock.reason,
                saveFailure = persistenceBlock.retrySaveRequired,
                retrySaveRequired = persistenceBlock.retrySaveRequired,
            )
        }
        return AutoReloadSafetyReport(safe = true)
    }

    fun exit(trigger: WorkspaceExitReason? = null, staleHandoff: Boolean = false) {
        if (exiting || exitSignal.isCompleted) return
        // Either collector can run first. Snapshot both sources before revoking the workspace.
        val identityChange = workspace.viewModel?.identity?.value?.let {
            caller.identityChange(it.userId, it.tenantId, it.role)
        }
        val expired = workspace.authenticationExpired.value
        val reason = resolveWorkspaceExit(
            trigger, identityChange, expired, staleHandoff, passwordChange.pendingOrConfirmed(caller),
        ) ?: return
        exiting = true
        try {
            when (reason) {
                is WorkspaceExitReason.Expired -> revoke(
                    this,
                    staleHandoff && identityChange == null && expired == null && trigger == null,
                    PasswordChangePendingMessage.takeIf { passwordChange.hasDispatchedInFlight(caller) },
                )
                WorkspaceExitReason.RoleChanged -> revoke(this, false, null)
                WorkspaceExitReason.PasswordChanged -> revoke(this, false, PasswordChangedMessage)
                WorkspaceExitReason.SignedOut -> Unit
            }
        } finally {
            try {
                detachClientCache()
            } finally {
                exitSignal.complete(reason)
                workspace.cancelRequests()
            }
        }
    }

    fun beginExit() {
        try {
            // Cancellation can beat either collector after its state flow has changed.
            if (!scope.isActive && !exitSignal.isCompleted) exit()
        } finally {
            exiting = true
            try {
                detachClientCache()
            } finally {
                scope.coroutineContext.cancelChildren()
            }
        }
    }

    // Only the confirmation capability rotates on focus loss. Accepted work belongs to the session.
    var action by mutableStateOf<BrowserDataClearAction?>(null)
        private set

    fun attachClearAction(): AutoCloseable {
        fun rotate() { action = ClearAction() }
        val blurSub = addBrowserEventListener(window, "blur") { rotate() }
        val pageHideSub = try {
            addBrowserEventListener(window, "pagehide") { rotate() }
        } catch (failure: Throwable) {
            blurSub.dispose()
            throw failure
        }
        val visibilitySub = try {
            addBrowserEventListener(document, "visibilitychange") { if (!clearPageVisible()) rotate() }
        } catch (failure: Throwable) {
            blurSub.dispose()
            pageHideSub.dispose()
            throw failure
        }
        rotate()
        return AutoCloseable {
            action = null
            blurSub.dispose()
            pageHideSub.dispose()
            visibilitySub.dispose()
        }
    }

    private inner class ClearAction : BrowserDataClearAction {
        override val notice get() = clearNotice
        override val state get() = readOnlyUi
        override fun confirm(owner: SettingsViewModel) {
            if (action !== this || !clearPageVisible() || !document.hasFocus() || !acceptsCommands()) return
            val popup = workspace.viewModel?.popup?.value as? ApplicationPopupState.Settings ?: return
            if (popup.viewModel !== owner || owner.navigation.value.section != SettingsSectionId.Profile ||
                owner.global.applicationPreferences.state.value.closed) return
            if (clearJob != null) return
            startClear()
        }
    }

    private fun startClear() {
        var enteredBarrier = false
        var feedback: BrowserDataClearUi.Feedback? = null
        fun unconfirmed(failure: Throwable) = BrowserDataClearUi.Feedback(
            "Kodex couldn’t confirm the result of the clear request. The request may already have taken effect " +
                "or may still run.\n${failure.browserDiagnostic()}\n\n$targets",
            UiTextRole.Error,
        )
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (clearJob !== coroutineContext.job || !acceptsCommands()) return@launch
            try {
                enteredBarrier = true
                val (localOutcome, cacheOutcome) = coroutineScope {
                    val localDeferred = async {
                        try {
                            LocalBrowserDataClearOutcome.Cleared(barrier.clearAllLocalBrowserData())
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            LocalBrowserDataClearOutcome.Failed(cancelled.browserDiagnostic())
                        } catch (failure: Throwable) {
                            LocalBrowserDataClearOutcome.Failed(failure.browserDiagnostic())
                        }
                    }
                    val cacheDeferred = async {
                        try {
                            clearAccountCache()
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            ClientCacheClearOutcome.Unconfirmed(cancelled.browserDiagnostic())
                        } catch (failure: Throwable) {
                            ClientCacheClearOutcome.Unconfirmed(failure.browserDiagnostic())
                        }
                    }
                    localDeferred.await() to cacheDeferred.await()
                }
                feedback = formatBrowserDataClearFeedback(localOutcome, cacheOutcome, targets)
            } catch (cancelled: CancellationException) {
                feedback = unconfirmed(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                feedback = unconfirmed(failure)
            }
        }
        clearJob = job
        job.invokeOnCompletion { cause ->
            if (clearJob !== job) return@invokeOnCompletion
            val result = feedback ?: if (enteredBarrier && cause != null) unconfirmed(cause) else {
                val detail = cause?.let { "\n${it.browserDiagnostic()}" }.orEmpty()
                BrowserDataClearUi.Feedback("Clearing was canceled before it started.$detail\n\n$targets", UiTextRole.Error)
            }
            clearJob = null
            clearUi.value = result
        }
        if (clearJob === job) {
            clearUi.value = BrowserDataClearUi.Running
            job.start()
        }
    }
}

/** Workspace descendants opt in to client-local preferences without coupling them to auth or RPC. */
internal val LocalClientLocalStore = staticCompositionLocalOf<ClientLocalStore> {
    error("Client local storage requires an authenticated Web workspace.")
}

internal fun openWebClientLocalStore(): ClientLocalStore = openClientLocalStore(ClientLocalStoreLocation.Default)

public actual fun main(args: Array<String>) {
    val protocolVersion = GeneratedKodexApplicationVersion
    registerBrowserRuntime(protocolVersion)
    observeSkikoReadiness(
        promise = awaitSkiko,
        onReady = {
            var mounted = false
            val mount: () -> Unit = {
                if (!mounted && !isBrowserRendererUnrecoverable()) {
                    mounted = true
                    val app = document.getElementById("kodex-app") as HTMLElement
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
    fun resolveBackendAddress(): String? = null
    suspend fun withWorkspace(
        validateSession: (io.github.stream29.kodex.rpc.models.AuthSession) -> Unit,
        initialSidebarSeed: SidebarLocalSeed? = null,
        initialWorkspaceSeed: WorkspaceLocalSeed? = null,
        onUpgradeRequired: (Throwable) -> Boolean = { false },
        passwordChange: PasswordChangeRunner? = null,
        workspaceCache: FrontendWorkspaceCache? = null,
        show: suspend (CloudWorkspace) -> Unit,
    )
    suspend fun signOut()
    suspend fun waitForSignIn(
        reason: String? = null,
        isError: Boolean = !reason.isNullOrEmpty(),
        clearNoticeIfAuthenticated: Boolean = false,
        announceIfUnauthenticated: Boolean = false,
        workspaceExit: JsAny? = null,
    )
    val onlineWakeups: Flow<Unit> get() = browserOnlineWakeups()
    fun currentSessionGeneration(): Int = 0
    fun isSessionGenerationCurrent(generation: Int): Boolean = true
    fun onSignOutStarted() {}
    fun onSessionRevoked(interruptedBeforeMount: Boolean = false, message: String? = null) {}
    fun requestUpdateCheck(conflict: Boolean) {}
    fun acceptWorkspaceUpgrade(): Boolean = false
    fun reloadForUpdateNow() { window.location.reload() }
    fun bindWorkspace(
        onSessionRevoked: (String, String) -> Unit,
        onFlushPersistence: (String, () -> Boolean) -> Promise<BrowserFlushReceiptJs>,
        onQueryReloadSafety: () -> AutoReloadSafetyReport,
        onWorkspaceUpgrade: () -> Unit,
    ): AutoCloseable = AutoCloseable {}
    fun isRendererUnrecoverable(): Boolean = false
    fun subscribeResume(onResume: () -> Unit): AutoCloseable = AutoCloseable {}
}

private fun browserOnlineWakeups(): Flow<Unit> = callbackFlow {
    val subscription = addBrowserEventListener(window, "online") { trySend(Unit) }
    awaitClose { subscription.dispose() }
}

internal data class AutoReloadSafetyReport(
    val safe: Boolean,
    val reason: String? = null,
    val saveFailure: Boolean = false,
    val retrySaveRequired: Boolean = false,
)

internal class CloudWorkspace(
    val authenticationExpired: StateFlow<String?>,
    val toastHost: FrontendToastHost,
    val viewModel: ApplicationViewModel? = null,
    val sidebarSettings: SidebarSettingsViewModel? = null,
    val cancelRequests: () -> Unit = {},
    val hasActiveMutations: () -> Boolean = { false },
    val hasUnconfirmedWrites: () -> Boolean = { false },
    val quiesceForUpgrade: () -> Unit = {},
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

private fun Throwable.isDefiniteNonAppliedBusinessFailure(): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        val call = current as? BusinessCallException
        if (call != null) {
            return when (val failure = call.failure) {
                BusinessCallFailure.NotSent -> true
                is BusinessCallFailure.Reported -> {
                    val err = failure.error
                    when {
                        err.effect == BusinessEffect.NotApplied -> true
                        err.effect == BusinessEffect.Unknown || err.effect == BusinessEffect.Partial -> false
                        err.code == BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED -> false
                        err.code.status in 400..499 -> true
                        else -> false
                    }
                }
                BusinessCallFailure.Unconfirmed,
                BusinessCallFailure.Transient,
                -> false
            }
        }
        current = current.cause
    }
    return false
}

private fun Throwable.isDefiniteNonAppliedPushFailure(): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        val pushError = current as? WebPushRequestException
        if (pushError != null) {
            val status = pushError.httpStatus
            return pushError.reason == WebPushRequestException.Reason.Http &&
                status != null && status in 400..499 && status != 408
        }
        current = current.cause
    }
    return false
}

private fun Throwable?.isUnconfirmedWrite(): Boolean =
    this != null && !isDefiniteNonAppliedBusinessFailure()

private class BrowserCloudHost(private val protocolVersion: String) : CloudBrowserHost {
    private var lastSessionGeneration: Int = 0

    override suspend fun fetchSession(): CloudSessionStatus {
        val result = acquireBrowserSession().await()
        lastSessionGeneration = result.generation
        if (result.releaseMismatch) {
            throw ReleaseMismatchSessionFailure(
                result.failure ?: "A newer Kodex release is active on the server. Reload to continue.",
            )
        }
        if (result.protocolMismatch || result.httpStatus == 426) {
            throw ProtocolConflictSessionFailure(
                result.failure ?: "Cloud backend protocol requires reloading Kodex.",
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
            userId = result.userId?.let(::UserId),
            username = result.username,
            email = result.email,
            displayName = result.displayName,
            tenantId = result.tenantId?.let(::TenantId),
            tenantName = result.tenantName,
            role = when (result.role) {
                "owner" -> TenantRole.Owner
                "admin" -> TenantRole.Admin
                "member" -> TenantRole.Member
                else -> null
            },
        )
    }

    override fun currentSessionGeneration(): Int = lastSessionGeneration

    override fun isSessionGenerationCurrent(generation: Int): Boolean =
        generation == 0 || isBrowserSessionGenerationCurrent(generation)

    override fun onSignOutStarted() {
        notifyBrowserSignOutStarted()
    }

    override fun onSessionRevoked(interruptedBeforeMount: Boolean, message: String?) {
        revokeBrowserSessionUi(interruptedBeforeMount, message)
    }

    override fun requestUpdateCheck(conflict: Boolean) {
        requestBrowserUpdateCheck(conflict)
    }

    override fun acceptWorkspaceUpgrade(): Boolean = acceptBrowserWorkspaceUpgrade()

    override fun reloadForUpdateNow() {
        reloadBrowserForUpdateNow()
    }

    override fun bindWorkspace(
        onSessionRevoked: (String, String) -> Unit,
        onFlushPersistence: (String, () -> Boolean) -> Promise<BrowserFlushReceiptJs>,
        onQueryReloadSafety: () -> AutoReloadSafetyReport,
        onWorkspaceUpgrade: () -> Unit,
    ): AutoCloseable {
        val unbind = bindBrowserWorkspace(
            onSessionRevoked = onSessionRevoked,
            onFlushPersistence = onFlushPersistence,
            onQueryReloadSafety = onQueryReloadSafety,
            onWorkspaceUpgrade = onWorkspaceUpgrade,
        )
        return AutoCloseable { unbind?.invoke() }
    }

    override fun isRendererUnrecoverable(): Boolean = isBrowserRendererUnrecoverable()

    override fun subscribeResume(onResume: () -> Unit): AutoCloseable {
        val unregister = subscribeBrowserResume(onResume)
        return AutoCloseable { unregister?.invoke() }
    }

    override fun resolveBackendAddress(): String? = try {
        ClientCacheAccountScope.normalizeBackendAddress(resolveBrowserBackendUrl("/").trimEnd('/'))
    } catch (failure: Throwable) {
        logBrowserPersistenceWarning(
            "Could not resolve canonical browser backend address for cache: ${failure.browserDiagnostic()}",
        )
        null
    }

    override suspend fun withWorkspace(
        validateSession: (io.github.stream29.kodex.rpc.models.AuthSession) -> Unit,
        initialSidebarSeed: SidebarLocalSeed?,
        initialWorkspaceSeed: WorkspaceLocalSeed?,
        onUpgradeRequired: (Throwable) -> Boolean,
        passwordChange: PasswordChangeRunner?,
        workspaceCache: FrontendWorkspaceCache?,
        show: suspend (CloudWorkspace) -> Unit,
    ) {
        withCloudBrowserBusinessClient(protocolVersion) { http ->
            val backendUrl = resolveBrowserBackendUrl("/").trimEnd('/')
            val mutationTracker = WorkspaceMutationTracker()
            // Subscriptions can reconnect without ever unwinding withWorkspace.
            val observed = TrackingBusinessHttpClient(
                delegate = http.withFailureObserver { failure ->
                    if (failure.isConnectionOutage()) requestUpdateCheck(conflict = false)
                },
                tracker = mutationTracker,
            )
            withFrontendApplication(
                httpFrontendServices(
                    observed,
                    onlineWakeups,
                    validateSession = validateSession,
                    runPasswordChange = passwordChange?.let { runner ->
                        { caller, call -> runner.run(caller, call) }
                    },
                    environmentFiles = { global, observer ->
                        val content = BrowserEnvironmentFileContent(protocolVersion, observer = { failure ->
                            if (failure.isConnectionOutage()) requestUpdateCheck(conflict = false)
                            observer(failure)
                        })
                        mutationTracker.fileContent = content
                        BrowserEnvironmentFilesPort(global, content)
                    },
                    cache = workspaceCache,
                ),
                backendUrl = backendUrl,
                initialSidebarSeed = initialSidebarSeed,
                initialWorkspaceSeed = initialWorkspaceSeed,
                onUpgradeRequired = onUpgradeRequired,
            ) { app ->
                // This job owns the frontend supervisor, including RPC calls and live SSE collectors.
                val frontendJob = coroutineContext.job
                show(CloudWorkspace(
                    app.authenticationExpired,
                    app.toastHost,
                    app.viewModel,
                    app.sidebarSettings,
                    cancelRequests = { frontendJob.cancel() },
                    hasActiveMutations = mutationTracker::hasActiveOperation,
                    hasUnconfirmedWrites = { mutationTracker.unconfirmedWritePending },
                    quiesceForUpgrade = {
                        app.reportUnhandledError(
                            BusinessCallException(
                                BusinessCallFailure.Reported(
                                    BusinessError(
                                        BusinessErrorCode.UPGRADE_REQUIRED,
                                        "session-426",
                                        BusinessEffect.NotApplied,
                                    ),
                                ),
                            ),
                        )
                    },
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

    override suspend fun waitForSignIn(
        reason: String?,
        isError: Boolean,
        clearNoticeIfAuthenticated: Boolean,
        announceIfUnauthenticated: Boolean,
        workspaceExit: JsAny?,
    ) {
        waitForBrowserSignIn(reason, isError, clearNoticeIfAuthenticated, announceIfUnauthenticated, workspaceExit).await()
    }
}

internal fun Throwable.browserDiagnostic(): String = buildString {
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
    openCacheStore: () -> ClientCacheStore = ::openWebClientCacheStore,
) {
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(CloudAuthPhase.CheckingSession) }
    var retry by remember { mutableStateOf(0) }
    var tokenLabel by remember { mutableStateOf<String?>(null) }
    var signingOut by remember { mutableStateOf(false) }
    var signOutRequest by remember { mutableStateOf<SignOutRequest?>(null) }
    var signOutFailure by remember { mutableStateOf<String?>(null) }
    var activeWorkspace by remember { mutableStateOf<ActiveWorkspaceSession?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var transientUnavailable by remember { mutableStateOf(false) }
    var retryDelay by remember { mutableStateOf(1_000L) }
    var workspaceFrameRequest by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }

    DisposableEffect(Unit) {
        val unregister = registerBrowserWorkspaceFrame { request ->
            workspaceFrameRequest = request
        }
        onDispose { unregister?.invoke() }
    }

    DisposableEffect(host) {
        val unregister = registerQuestionWindowAction {
            when {
                phase == CloudAuthPhase.Authenticated && signingOut -> "focus-only"
                phase == CloudAuthPhase.ReloadRequired -> "skip"
                else -> "deliver"
            }
        }
        val resumeSubscription = host.subscribeResume {
            if (phase == CloudAuthPhase.Unavailable) {
                retryDelay = 1_000L
                retry++
            }
        }
        onDispose {
            unregister?.invoke()
            resumeSubscription.close()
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
        var finishExit: ((Boolean) -> Unit)? = null
        var exitCancelled = false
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
                    break
                }

                signingOut = false
                signOutRequest = null
                signOutFailure = null
                val userId = requireNotNull(status.userId)
                val backendInstanceId = requireNotNull(status.backendInstanceId)
                val tenantId = requireNotNull(status.tenantId)
                val role = requireNotNull(status.role)
                tokenLabel = status.tokenLabel
                phase = CloudAuthPhase.Authenticated
                val sessionCaller = UserContext(userId, tenantId, role)
                val passwordChange = PasswordChangeRunner(scope)
                val exitSignal = CompletableDeferred<WorkspaceExitReason>()
                fun exitReason() = if (exitSignal.isCompleted) exitSignal.getCompleted() else null
                val sessionBackendScope = LocalStorageScope.Backend(
                    opfsUserPartitionKey(backendInstanceId, userId),
                )
                val sessionCacheScope = resolveBrowserCacheAccountScope(
                    rawBackendAddress = host.resolveBackendAddress(),
                    backendInstanceId = backendInstanceId,
                    tenantId = tenantId,
                    userId = userId,
                )
                var cacheCoordinator: BrowserWorkspaceCacheCoordinator? = null
                try {
                workspaceFailure = try {
                    val localStore = openLocalStore()
                    var barrierOwnsStore = false
                    var outerPrimaryFailure: Throwable? = null
                    try {
                        val activeCacheCoordinator = BrowserWorkspaceCacheCoordinator.open(
                            accountScope = sessionCacheScope,
                            openCacheStore = openCacheStore,
                        )
                        cacheCoordinator = activeCacheCoordinator
                        var cacheOuterFailure: Throwable? = null
                        try {
                        val (preloadedSidebarSeed, preloadedWorkspaceSeed) = withTimeoutOrNull(150L) {
                            coroutineScope {
                                val sidebarDeferred = async { preloadLocalSidebarSeed(localStore, sessionBackendScope) }
                                val workspaceDeferred = async {
                                    preloadLocalWorkspaceSeed(localStore, sessionBackendScope)
                                }
                                sidebarDeferred.await() to workspaceDeferred.await()
                            }
                        } ?: (null to null)
                        if (!host.isSessionGenerationCurrent(sessionGeneration)) {
                            host.onSessionRevoked(interruptedBeforeMount = true)
                            exitSignal.complete(WorkspaceExitReason.Expired("Session changed while loading local data."))
                        }
                        var currentSession: ActiveWorkspaceSession? = null
                        if (!exitSignal.isCompleted) host.withWorkspace(
                            validateSession = { current ->
                                val change = if (!current.authenticated || current.backendInstanceId != backendInstanceId) {
                                    WorkspaceExitReason.Expired("Session changed while opening the workspace.")
                                } else {
                                    sessionCaller.identityChange(current.userId, current.tenantId, current.role)
                                }
                                val reason = resolveWorkspaceExit(
                                    trigger = null,
                                    identityChange = change,
                                    staleHandoff = !host.isSessionGenerationCurrent(sessionGeneration),
                                )
                                if (reason != null) {
                                    host.onSessionRevoked(interruptedBeforeMount = change == null)
                                    exitSignal.complete(reason)
                                    throw CancellationException("Stale workspace partition")
                                }
                            },
                            initialSidebarSeed = preloadedSidebarSeed,
                            initialWorkspaceSeed = preloadedWorkspaceSeed,
                            onUpgradeRequired = {
                                val session = currentSession
                                if (session != null && activeWorkspace === session) {
                                    host.acceptWorkspaceUpgrade().also { accepted ->
                                        if (accepted) session.push.requireUpgrade()
                                    }
                                } else {
                                    false
                                }
                            },
                            passwordChange = passwordChange,
                            workspaceCache = activeCacheCoordinator.workspaceCache,
                        ) { app ->
                            if (host.isRendererUnrecoverable()) {
                                return@withWorkspace
                            }
                            val persistenceController = app.viewModel?.let { viewModel ->
                                BrowserLocalPersistenceController(
                                    scope = scope,
                                    viewModel = viewModel,
                                    store = localStore,
                                    backendScope = sessionBackendScope,
                                    sidebarSettings = app.sidebarSettings,
                                    preloadedSidebarSeed = preloadedSidebarSeed,
                                    preloadedWorkspaceSeed = preloadedWorkspaceSeed,
                                    toastHost = app.toastHost,
                                    registerPageFlush = registerPageFlush,
                                )
                            }
                            val barrier = BrowserLocalPersistenceBarrier(
                                store = localStore,
                                controller = persistenceController,
                                backendScope = sessionBackendScope,
                            )
                            barrierOwnsStore = true
                            var barrierStarted = false
                            var passwordChangeBinding: AutoCloseable? = null
                            var workspaceBinding: AutoCloseable? = null
                            var primaryFailure: Throwable? = null
                            var cleanupFailure: Throwable? = null
                            fun recordCleanupFailure(failure: Throwable) {
                                val existing = primaryFailure ?: cleanupFailure
                                if (existing == null) cleanupFailure = failure
                                else if (existing !== failure) existing.addSuppressed(failure)
                            }
                            fun cleanup(action: () -> Unit) {
                                try {
                                    action()
                                } catch (failure: Throwable) {
                                    recordCleanupFailure(failure)
                                }
                            }
                            fun unpublish(session: ActiveWorkspaceSession?) = cleanup {
                                if (activeWorkspace === session) activeWorkspace = null
                                if (signOutRequest?.target === session) signOutRequest = null
                                tokenLabel = null
                            }
                            fun revoke(
                                session: ActiveWorkspaceSession,
                                interruptedBeforeMount: Boolean,
                                message: String? = null,
                            ) {
                                if (currentSession !== session) return
                                unpublish(session)
                                cleanup { host.onSessionRevoked(interruptedBeforeMount, message) }
                            }
                            try {
                                coroutineScope {
                                    val session = ActiveWorkspaceSession(
                                        app, barrier, exitSignal, this, protocolVersion,
                                        sessionCaller, passwordChange,
                                        clearAccountCache = activeCacheCoordinator::clearAccountExplicitly,
                                        detachClientCache = activeCacheCoordinator::detach,
                                        revoke = ::revoke,
                                    ) { candidate ->
                                        phase == CloudAuthPhase.Authenticated && activeWorkspace === candidate
                                    }
                                    currentSession = session
                                    passwordChangeBinding = passwordChange.bind(object : PasswordChangeSession {
                                        override fun canSubmit(caller: UserContext): Boolean =
                                            session.canSubmitPasswordChange(caller)
                                        override fun matchesCurrentCaller(caller: UserContext): Boolean =
                                            session.matchesCurrentCaller(caller)
                                        override fun isAcceptingCommands(): Boolean = session.acceptsCommands()
                                        override fun currentIdentity(): UserContext? =
                                            app.viewModel?.identity?.value?.let { UserContext(it.userId, it.tenantId, it.role) }
                                        override fun onPasswordChanged() = session.exit(WorkspaceExitReason.PasswordChanged)
                                    })
                                    try {
                                        session.exit(staleHandoff = !host.isSessionGenerationCurrent(sessionGeneration))
                                        if (exitSignal.isCompleted) return@coroutineScope
                                        app.viewModel?.let { viewModel ->
                                            launch(start = CoroutineStart.UNDISPATCHED) {
                                                val change = viewModel.identity.mapNotNull {
                                                    sessionCaller.identityChange(it.userId, it.tenantId, it.role)
                                                }.first()
                                                session.exit(change)
                                            }
                                        }
                                        launch(start = CoroutineStart.UNDISPATCHED) {
                                            app.authenticationExpired.first { it != null }?.let(session::expire)
                                        }
                                        ensureActive()
                                        if (exitSignal.isCompleted) return@coroutineScope
                                        barrier.start()
                                        barrierStarted = true
                                        retryDelay = 1_000L
                                        workspaceBinding = host.bindWorkspace(
                                            onSessionRevoked = { diagnostic, kind ->
                                                if (kind == "role-changed") session.exit(WorkspaceExitReason.RoleChanged)
                                                else session.expire(diagnostic)
                                            },
                                            onFlushPersistence = barrier::flushForBrowser,
                                            onQueryReloadSafety = {
                                                session.evaluateAutoReloadSafety(
                                                    signOutPending = signingOut || signOutRequest != null,
                                                )
                                            },
                                            onWorkspaceUpgrade = {
                                                if (activeWorkspace === session) {
                                                    app.quiesceForUpgrade()
                                                    session.push.requireUpgrade()
                                                }
                                            }
                                        )
                                        if (!exitSignal.isCompleted) activeWorkspace = session
                                        exitSignal.await()
                                    } finally {
                                        // Join session jobs, including any in-flight clear, before touching storage.
                                        session.beginExit()
                                    }
                                }
                            } catch (failure: Throwable) {
                                primaryFailure = failure
                                cleanupFailure?.let(::recordCleanupFailure)
                                throw failure
                            } finally {
                                val session = currentSession
                                val reason = exitReason()
                                if (reason?.clearsBusinessData == true) {
                                    try {
                                        barrier.stopControllerAndClearBackendData()
                                    } catch (failure: Throwable) {
                                        logBrowserPersistenceWarning("Could not clear account data: ${failure.browserDiagnostic()}")
                                    }
                                } else if (reason == null && barrierStarted) {
                                    try {
                                        withContext(NonCancellable) {
                                            withTimeoutOrNull(1_500L) {
                                                barrier.drainForExit()
                                            }
                                        }
                                    } catch (failure: Throwable) {
                                        recordCleanupFailure(failure)
                                    }
                                }
                                currentSession = null
                                cleanup {
                                    passwordChangeBinding?.close()
                                    passwordChangeBinding = null
                                }
                                cleanup {
                                    workspaceBinding?.close()
                                    workspaceBinding = null
                                }
                                unpublish(session)
                                cleanup { finishExit = captureBrowserWorkspaceExit() }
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
                            cacheOuterFailure = failure
                            throw failure
                        } finally {
                            val exit = exitReason()
                            val clearReasonLabel = when {
                                exit?.clearsClientCache == true -> exit.clientCacheClearLabel
                                exit == null && cacheOuterFailure?.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) == true ->
                                    "Authentication expiry"
                                else -> null
                            }
                            activeCacheCoordinator.finishWorkspaceLifecycle(clearReasonLabel)
                        }
                    } catch (failure: Throwable) {
                        outerPrimaryFailure = failure
                        throw failure
                    } finally {
                        if (!barrierOwnsStore) {
                            withContext(NonCancellable) {
                                val clear = exitReason()?.clearsBusinessData
                                    ?: (outerPrimaryFailure?.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) == true)
                                if (clear) {
                                    try {
                                        localStore.clearNamespaces(mapOf(sessionBackendScope to BackendBusinessNamespaces))
                                    } catch (failure: Throwable) {
                                        logBrowserPersistenceWarning("Could not clear account data: ${failure.browserDiagnostic()}")
                                    }
                                }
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
                    // Only the nested frontend job was cancelled on a deliberate account exit.
                    currentCoroutineContext().ensureActive()
                    if (!exitSignal.isCompleted) throw cancelled
                    null
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    when {
                        failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) -> throw failure
                        failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) -> {
                            if (!exitSignal.isCompleted) {
                                host.onSessionRevoked()
                                exitSignal.complete(WorkspaceExitReason.Expired(failure.browserDiagnostic()))
                            }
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
                    signOutRequest = null
                    tokenLabel = null
                }

                if (host.isRendererUnrecoverable() && exitReason() == null) {
                    break
                }

                when (val reason = exitReason()) {
                    is WorkspaceExitReason.SignedOut -> {
                        try {
                            host.signOut()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            workspaceFailure = "Could not confirm sign-out: ${failure.browserDiagnostic()}"
                        }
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
                    is WorkspaceExitReason.PasswordChanged,
                    is WorkspaceExitReason.RoleChanged,
                    is WorkspaceExitReason.Expired -> {
                        val confirmedChanged = reason is WorkspaceExitReason.PasswordChanged ||
                            passwordChange.awaitConfirmedForExit(sessionCaller)
                        val expired = reason as? WorkspaceExitReason.Expired
                        val exitKind = when {
                            confirmedChanged -> null
                            reason == WorkspaceExitReason.RoleChanged -> "role-changed"
                            expired?.knownRoleChanged == true -> "role-changed-cleared"
                            else -> "expired"
                        }
                        signingOut = false
                        signOutFailure = null
                        val hasFailure = workspaceFailure != null
                        message = listOfNotNull(
                            when {
                                confirmedChanged -> PasswordChangedMessage
                                expired != null && !expired.knownRoleChanged -> "Authentication expired. Sign in again."
                                else -> "Workspace closed. Check your session to continue."
                            },
                            if (confirmedChanged) null else expired?.diagnostic?.let { protectBrowserDiagnostic(it) },
                            workspaceFailure,
                        ).joinToString("\n")
                        workspaceFailure = null
                        phase = CloudAuthPhase.BrowserSignIn
                        host.waitForSignIn(
                            reason = message,
                            isError = !confirmedChanged || hasFailure,
                            clearNoticeIfAuthenticated = true,
                            announceIfUnauthenticated = confirmedChanged,
                            workspaceExit = exitKind?.let {
                                browserWorkspaceExit(backendInstanceId, userId.value, tenantId.value, role.name.lowercase(), it)
                            },
                        )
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
                    val sessionInvalidated = !status.authenticated ||
                        status.backendInstanceId != backendInstanceId ||
                        status.userId != userId ||
                        status.tenantId != tenantId ||
                        status.role != role
                    if (sessionInvalidated && cacheCoordinator?.didAttemptExitClear != true) {
                        val targetScope = cacheCoordinator?.verifiedAccountScope ?: sessionCacheScope
                        if (targetScope != null) {
                            val clearLabel = if (
                                status.authenticated &&
                                status.backendInstanceId == backendInstanceId &&
                                status.userId == userId &&
                                status.tenantId == tenantId &&
                                status.role != role
                            ) {
                                "Role change"
                            } else {
                                "Authentication expiry"
                            }
                            revokeBrowserCacheAccountAfterSessionLoss(openCacheStore, targetScope, clearLabel)
                        }
                    }
                    if (!status.authenticated) continue
                }
                if (workspaceFailure != null && !transientUnavailable) {
                    host.onSessionRevoked()
                }
                message = workspaceFailure ?: "The cloud connection closed before establishing a workspace."
                phase = CloudAuthPhase.Unavailable
                break
                } finally {
                    passwordChange.clear()
                }
            }
        } catch (cancellation: CancellationException) {
            exitCancelled = true
            throw cancellation
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            tokenLabel = null
            val reload = failure is ReleaseMismatchSessionFailure || failure is ProtocolConflictSessionFailure ||
                failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)
            if (reload) {
                host.onSessionRevoked()
            }
            // Session conflicts and TemporaryBrowserSessionFailure already signalled in acquireSession().
            if (failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
                host.requestUpdateCheck(conflict = true)
            } else if (failure.isConnectionOutage()) {
                host.requestUpdateCheck(conflict = false)
            }
            transientUnavailable = failure is TemporaryBrowserSessionFailure || failure.isRetryableFrontendReadFailure()
            message = listOfNotNull(workspaceFailure, failure.browserDiagnostic()).joinToString("\n")
            phase = if (reload) CloudAuthPhase.ReloadRequired else CloudAuthPhase.Unavailable
        } finally {
            // Application and store cleanup are complete, even if the renderer cannot draw another frame.
            finishExit?.invoke(exitCancelled || !isActive)
        }
    }

    fun finishSignOutRequest(request: SignOutRequest, proceed: Boolean) {
        val target = request.target
        if (signOutRequest !== request || signingOut || activeWorkspace !== target || !target.acceptsCommands()) return
        signOutRequest = null
        if (!proceed) return
        signingOut = true
        signOutFailure = null
        try {
            host.onSignOutStarted()
        } catch (failure: Throwable) {
            if (activeWorkspace === target) {
                signingOut = false
                signOutFailure = failure.browserDiagnostic()
            }
            if (failure is CancellationException) throw failure
            return
        }
        activeWorkspace = null
        tokenLabel = null
        target.exit(WorkspaceExitReason.SignedOut)
    }

    fun requestSignOut(target: ActiveWorkspaceSession) {
        if (signingOut || signOutRequest != null || activeWorkspace !== target || !target.acceptsCommands()) return
        val request = SignOutRequest(target)
        signOutRequest = request
        signOutFailure = null
        target.scope.launch {
            val hasDrafts = try {
                target.barrier.hasUnsentDrafts()
            } catch (cancelled: CancellationException) {
                if (signOutRequest === request) signOutRequest = null
                throw cancelled
            } catch (_: Throwable) {
                // Inspection is best effort; a failed read does not block sign-out.
                false
            }
            if (signOutRequest !== request || activeWorkspace !== target || !target.acceptsCommands()) return@launch
            if (hasDrafts) {
                request.checking = false
            } else {
                finishSignOutRequest(request, proceed = true)
            }
        }
    }

    if (phase == CloudAuthPhase.BrowserSignIn) return

    val composedPhase = phase
    val active = activeWorkspace.takeIf { composedPhase == CloudAuthPhase.Authenticated }
    if (composedPhase == CloudAuthPhase.Unavailable || composedPhase == CloudAuthPhase.ReloadRequired ||
        composedPhase == CloudAuthPhase.CheckingSession
    ) {
        SideEffect {
            if (phase == composedPhase && activeWorkspace == null) commitBrowserNonWorkspaceUi()
        }
    }

    Box(
        Modifier.fillMaxSize().drawWithContent {
            val request = workspaceFrameRequest
            drawContent()
            if (request != null && composedPhase == phase && active === activeWorkspace) {
                request(active != null)
            }
        },
    ) {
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
                authenticatedSession != null -> key(authenticatedSession) {
                    val authenticatedApp = authenticatedSession.workspace
                    val request = signOutRequest?.takeIf { it.target === authenticatedSession }
                    val confirmation = request?.takeUnless { it.checking }
                    val localStore = authenticatedSession.barrier.store
                    if (authenticatedApp.viewModel != null) {
                        DisposableEffect(authenticatedSession) {
                            val registration = authenticatedSession.attachClearAction()
                            onDispose { registration.close() }
                        }
                    }
                    BrowserPushEffect(authenticatedSession)
                    CompositionLocalProvider(
                        LocalClientLocalStore provides localStore,
                        LocalBrowserDataClear provides authenticatedSession.action,
                        LocalBrowserPushSettings provides authenticatedSession.push,
                    ) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            authenticatedApp.content(
                                webWorkspaceCapabilities,
                                BrowserSessionDisplay(
                                    label = tokenLabel,
                                    signOut = BrowserSignOutAction(
                                        pending = signingOut || request?.checking == true,
                                        failure = signOutFailure,
                                        request = { requestSignOut(authenticatedSession) },
                                        confirmationMessage = confirmation?.let {
                                            "Signing out clears the unsent drafts and saved tabs for this account on this backend."
                                        },
                                        confirm = confirmation?.let { ticket ->
                                            { finishSignOutRequest(ticket, proceed = true) }
                                        },
                                        dismissConfirmation = confirmation?.let { ticket ->
                                            { finishSignOutRequest(ticket, proceed = false) }
                                        },
                                    ),
                                ),
                            )
                            val toastHost = authenticatedApp.toastHost
                            key(toastHost) {
                                FrontendToastOverlay(
                                    toastHost.toasts.collectAsState().value, toastHost::dismissToast,
                                    Modifier.align(Alignment.TopEnd),
                                )
                            }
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
                                        UiAction("Reload Kodex", onClick = { host.reloadForUpdateNow() },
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
    val userId: String?
    val username: String?
    val email: String?
    val displayName: String?
    val tenantId: String?
    val tenantName: String?
    val role: String?
    val generation: Int
    val httpStatus: Int
    val releaseMismatch: Boolean
    val protocolMismatch: Boolean
    val failure: String?
    val transientUnavailable: Boolean
}

@JsName("Object")
private external class WebPlainObject : JsAny

@JsName("Object")
private external object WebObjectStatics : JsAny {
    @JsName("is")
    fun isSame(a: JsAny?, b: JsAny?): Boolean
}

@JsName("Reflect")
private external object WebReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
private external class WebJsFunction : JsAny

@JsName("String")
private external fun webJsToString(value: JsAny?): String

private external interface BrowserReloadSafetyJs : JsAny {
    var safe: Boolean
    var blocker: String
}

internal external interface BrowserFlushReceiptJs : JsAny {
    var confirmed: Boolean
    var reason: String
    var matchesConfirmedSnapshot: (() -> Boolean)?
}

private external interface BrowserWorkspaceHooksJs : JsAny {
    var onSessionRevoked: (String?, String?) -> Unit
    var onWorkspaceUpgrade: () -> Unit
    var queryReloadSafety: () -> BrowserReloadSafetyJs
    var flushPersistence: (String?, () -> Boolean) -> Promise<BrowserFlushReceiptJs>
}

private external interface BrowserWorkspaceExitJs : JsAny {
    var backendInstanceId: String
    var userId: String
    var tenantId: String
    var role: String
    var kind: String
}

private external interface WebBootGuardJs : JsAny {
    fun markAppMounted()
    fun markModuleFailure(diagnostic: String)
}

private external interface WebBrowserAuthJs : JsAny {
    fun diagnosticText(text: String): String
    fun registerRuntime(protocol: String)
    fun registerAppMount(mount: () -> Unit): Boolean
    fun reportModuleFailure(error: JsAny?)
    fun acquireSession(): Promise<BrowserSessionResult>
    fun isCurrentGeneration(generation: Int): Boolean
    fun isRendererUnrecoverable(): Boolean
    fun bindWorkspace(hooks: BrowserWorkspaceHooksJs): () -> Unit
    fun onSignOutStarted()
    fun onSessionRevoked(interrupted: Boolean, message: String?)
    fun captureWorkspaceExit(): ((Boolean) -> Unit)?
    fun commitNonWorkspaceUi()
    fun signOutDiagnostic(): Promise<JsString?>
    fun waitForSignIn(
        reason: String?,
        isError: Boolean,
        clearNoticeIfAuthenticated: Boolean,
        announceIfUnauthenticated: Boolean,
        workspaceExit: JsAny?,
    ): Promise<JsAny?>
    fun registerWorkspaceFrame(setter: (((Boolean) -> Unit)?) -> Unit): () -> Unit
    fun registerQuestionWindowAction(read: () -> String): () -> Unit
    fun watchBrowserPush(
        open: (QuestionTarget, () -> Boolean, () -> Boolean) -> Unit,
        refresh: () -> Unit,
    ): () -> Unit
    fun inspectBrowserPush(publicKey: String, fingerprint: String?): Promise<JsString>
    fun subscribeBrowserPush(publicKey: String): Promise<JsString>
    fun pushAdmitted(): Boolean
    fun subscribeResume(onResume: () -> Unit): () -> Unit
    fun requestUpdateCheck(conflict: Boolean)
    fun acceptWorkspaceUpgrade(): Boolean
    fun reloadForUpdateNow()
}

@JsName("globalThis")
private external object WebGlobalThis : JsAny {
    val kodexBrowserAuth: WebBrowserAuthJs?
    val __kodexBootGuard: WebBootGuardJs?
}

private fun hasWebFn(target: JsAny, name: String): Boolean =
    WebReflect.get(target, name) is WebJsFunction

private fun requireBrowserAuth(): WebBrowserAuthJs =
    WebGlobalThis.kodexBrowserAuth ?: throw IllegalStateException("Browser auth gate is unavailable.")

private fun observeSkikoReadiness(
    promise: Promise<JsAny?>,
    onReady: () -> Unit,
    onError: (JsAny?) -> Unit,
) {
    Promise.resolve(promise).then(
        onFulfilled = {
            onReady()
            null
        },
        onRejected = { error ->
            onError(error)
            null
        },
    )
}

private fun registerBrowserRuntime(protocol: String) {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return
    if (hasWebFn(auth, "registerRuntime")) auth.registerRuntime(protocol)
}

private fun requestBrowserUpdateCheck(conflict: Boolean) {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return
    if (hasWebFn(auth, "requestUpdateCheck")) auth.requestUpdateCheck(conflict)
}

private fun acceptBrowserWorkspaceUpgrade(): Boolean = try {
    val auth = WebGlobalThis.kodexBrowserAuth
    auth != null && hasWebFn(auth, "acceptWorkspaceUpgrade") && auth.acceptWorkspaceUpgrade()
} catch (_: Throwable) {
    false
}

private fun reloadBrowserForUpdateNow() {
    val auth = WebGlobalThis.kodexBrowserAuth
    if (auth != null && hasWebFn(auth, "reloadForUpdateNow")) auth.reloadForUpdateNow() else window.location.reload()
}

private fun registerBrowserAppMount(mount: () -> Unit): Boolean {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return false
    return hasWebFn(auth, "registerAppMount") && auth.registerAppMount(mount)
}

private fun registerBrowserWorkspaceFrame(setter: (((Boolean) -> Unit)?) -> Unit): (() -> Unit)? {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return null
    return if (hasWebFn(auth, "registerWorkspaceFrame")) auth.registerWorkspaceFrame(setter) else null
}

private fun reportBrowserSkikoFailure(error: JsAny?) {
    val auth = WebGlobalThis.kodexBrowserAuth
    if (auth != null && hasWebFn(auth, "reportModuleFailure")) {
        auth.reportModuleFailure(error)
    } else {
        val guard = WebGlobalThis.__kodexBootGuard ?: return
        if (hasWebFn(guard, "markModuleFailure")) {
            guard.markModuleFailure(if (error != null) webJsToString(error) else "Skiko runtime failed.")
        }
    }
}

private fun markBootAppMounted() {
    val guard = WebGlobalThis.__kodexBootGuard ?: return
    if (hasWebFn(guard, "markAppMounted")) guard.markAppMounted()
}

private fun acquireBrowserSession(): Promise<BrowserSessionResult> =
    requireBrowserAuth().acquireSession()

private fun isBrowserSessionGenerationCurrent(generation: Int): Boolean {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return true
    return if (hasWebFn(auth, "isCurrentGeneration")) auth.isCurrentGeneration(generation) else true
}

private fun notifyBrowserSignOutStarted() {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return
    if (hasWebFn(auth, "onSignOutStarted")) auth.onSignOutStarted()
}

private fun revokeBrowserSessionUi(interruptedBeforeMount: Boolean, message: String?) {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return
    if (hasWebFn(auth, "onSessionRevoked")) auth.onSessionRevoked(interruptedBeforeMount, message)
}

private fun captureBrowserWorkspaceExit(): ((Boolean) -> Unit)? {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return null
    return if (hasWebFn(auth, "captureWorkspaceExit")) auth.captureWorkspaceExit() else null
}

private fun commitBrowserNonWorkspaceUi() {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return
    if (hasWebFn(auth, "commitNonWorkspaceUi")) auth.commitNonWorkspaceUi()
}

private fun isBrowserRendererUnrecoverable(): Boolean {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return false
    return hasWebFn(auth, "isRendererUnrecoverable") && auth.isRendererUnrecoverable()
}

private fun makeReloadSafetyJs(safe: Boolean, blocker: String): BrowserReloadSafetyJs {
    val out = WebPlainObject().unsafeCast<BrowserReloadSafetyJs>()
    out.safe = safe
    out.blocker = blocker
    return out
}

private fun encodeReloadSafetyJs(report: AutoReloadSafetyReport): BrowserReloadSafetyJs =
    makeReloadSafetyJs(
        safe = report.safe,
        blocker = when {
            report.safe -> "none"
            report.saveFailure || report.retrySaveRequired -> "save-failure"
            else -> report.reason?.takeIf { it.isNotEmpty() && it != "none" && it != "save-failure" } ?: "workspace-unsafe"
        },
    )

private fun makeFlushReceiptJs(
    confirmed: Boolean,
    reason: String,
    matchesConfirmedSnapshot: (() -> Boolean)? = null,
): BrowserFlushReceiptJs {
    val receipt = WebPlainObject().unsafeCast<BrowserFlushReceiptJs>()
    receipt.confirmed = confirmed
    receipt.reason = reason
    if (matchesConfirmedSnapshot != null) {
        receipt.matchesConfirmedSnapshot = matchesConfirmedSnapshot
    }
    return receipt
}

private fun bindBrowserWorkspace(
    onSessionRevoked: (String, String) -> Unit,
    onFlushPersistence: (String, () -> Boolean) -> Promise<BrowserFlushReceiptJs>,
    onQueryReloadSafety: () -> AutoReloadSafetyReport,
    onWorkspaceUpgrade: () -> Unit,
): (() -> Unit)? {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return null
    if (!hasWebFn(auth, "bindWorkspace")) return null
    val hooks = WebPlainObject().unsafeCast<BrowserWorkspaceHooksJs>()
    hooks.onSessionRevoked = { diagnostic, kind ->
        onSessionRevoked(diagnostic ?: "Session expired.", kind ?: "unknown")
    }
    hooks.onWorkspaceUpgrade = onWorkspaceUpgrade
    hooks.queryReloadSafety = {
        try {
            encodeReloadSafetyJs(onQueryReloadSafety())
        } catch (_: Throwable) {
            makeReloadSafetyJs(safe = false, blocker = "safety-query-error")
        }
    }
    hooks.flushPersistence = { rawIntent, isCurrent ->
        try {
            onFlushPersistence(rawIntent ?: "") {
                try {
                    isCurrent()
                } catch (_: Throwable) {
                    false
                }
            }
        } catch (_: Throwable) {
            Promise.resolve(makeFlushReceiptJs(confirmed = false, reason = "flush-threw"))
        }
    }
    return auth.bindWorkspace(hooks)
}

private fun BrowserLocalPersistenceBarrier.flushForBrowser(
    rawIntent: String,
    isCurrent: () -> Boolean,
): Promise<BrowserFlushReceiptJs> =
    Promise { resolve, _ ->
        fun finish(result: BrowserPersistenceFlushResult) {
            val token = result.snapshotToken
            val matcher: (() -> Boolean)? = if (result.confirmed && token != null) {
                {
                    try {
                        matchesConfirmedSnapshot(token)
                    } catch (_: Throwable) {
                        false
                    }
                }
            } else {
                null
            }
            resolve(makeFlushReceiptJs(result.confirmed, result.reason, matcher))
        }
        val intent = when (rawIntent) {
            "normal" -> BrowserSaveIntent.Normal
            "verify" -> BrowserSaveIntent.Verify
            "retry-save" -> BrowserSaveIntent.RetrySave
            else -> return@Promise finish(BrowserPersistenceFlushResult(false, "invalid-save-intent"))
        }
        val deferred = launchFlushForRecovery(intent, isCurrent)
            ?: return@Promise finish(BrowserPersistenceFlushResult(false, "persistence-unregistered"))
        deferred.invokeOnCompletion { error ->
            if (error != null || deferred.isCancelled) {
                finish(BrowserPersistenceFlushResult(false, "flush-cancelled"))
            } else {
                val result = try {
                    deferred.getCompleted()
                } catch (_: Throwable) {
                    BrowserPersistenceFlushResult(false, "flush-failed")
                }
                finish(result)
            }
        }
    }

private fun subscribeBrowserResume(onResume: () -> Unit): (() -> Unit)? {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return null
    return if (hasWebFn(auth, "subscribeResume")) auth.subscribeResume(onResume) else null
}

internal fun protectBrowserDiagnostic(text: String): String {
    val auth = WebGlobalThis.kodexBrowserAuth ?: return text
    return if (hasWebFn(auth, "diagnosticText")) auth.diagnosticText(text) else text
}

private fun signOutBrowserSession(): Promise<JsString?> =
    requireBrowserAuth().signOutDiagnostic()

private fun browserWorkspaceExit(
    backendInstanceId: String,
    userId: String,
    tenantId: String,
    role: String,
    kind: String,
): JsAny {
    val exit = WebPlainObject().unsafeCast<BrowserWorkspaceExitJs>()
    exit.backendInstanceId = backendInstanceId
    exit.userId = userId
    exit.tenantId = tenantId
    exit.role = role
    exit.kind = kind
    return exit
}

private fun waitForBrowserSignIn(
    reason: String?,
    isError: Boolean,
    clearNoticeIfAuthenticated: Boolean,
    announceIfUnauthenticated: Boolean,
    workspaceExit: JsAny?,
): Promise<JsAny?> = requireBrowserAuth().waitForSignIn(
    reason = reason,
    isError = isError,
    clearNoticeIfAuthenticated = clearNoticeIfAuthenticated,
    announceIfUnauthenticated = announceIfUnauthenticated,
    workspaceExit = workspaceExit,
)
