package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.*
import io.github.stream29.kodex.rpc.models.*
import kotlin.js.*
import kotlin.math.*

internal fun GateState.invalidateHandoff() { pendingHandoff = null }
internal fun GateState.commitNonWorkspaceUi() { if (expiryCover?.waitingForUi == true) releaseExpiryCover() }
internal fun GateState.releaseExpiryCoverIfRendererFailed() { if (rendererFailureReason != null) commitNonWorkspaceUi() }
internal fun GateState.withdrawRoleNotice() { view?.let { if (it.showingRoleNotice) setGateMessage(it, "") } }

internal fun GateState.clearWorkspaceFlags() {
    workspaceBinding = null
    workspaceUpgradeRequired = false
    deferredSaveFailure = null
}

internal fun GateState.revokeSessionUi(keepQuestion: Boolean = false) {
    if (!keepQuestion) pendingQuestion = null
    provenUpdateTarget = null
    if (bannerSaveNotice != null) hideUpdateBanner()
    revokeWorkspaceFrame()
    revokePasskeyAndSlot()
    activeIdentity = null
    browserAuthenticated = false
    authAdmitted = false
    invalidateNavigationLock()
}

internal fun GateState.showBfCacheVeil(message: String, isError: Boolean = false, showRetry: Boolean = false, onRetry: (() -> Unit)? = null) {
    val veilEl = veil ?: return
    hideUpdateBanner()
    invalidateNavigationLock()
    withDom(getById("bfcache-veil-message")) {
        it.setAttribute("role", if (isError) "alert" else "status")
        it.textContent = message
    }
    withDom(getById("bfcache-veil-retry")) {
        it.hidden = !showRetry
        it.onclick = onRetry
    }
    veilEl.hidden = false
    projectRendererRecovery()
}

internal fun GateState.hideBfCacheVeil(admit: Boolean = true) {
    clearBfCacheRetry()
    veil?.hidden = true
    withDom(getById("bfcache-veil-retry")) {
        it.hidden = true
        it.onclick = null
    }
    projectRendererRecovery()
    if (admit && veil != null) signalAppAdmission()
}

internal fun GateState.revokeActiveWorkspace(message: String? = null) {
    if (expiryCover != null) return if (!message.isNullOrEmpty()) showBfCacheVeil(message) else Unit
    expiryCover = ExpiryCover(false)
    clearWorkspaceFlags()
    activeBfCacheRecheck = null
    clearBfCacheRetry()
    clearPendingNavigationAndUpdate()
    invalidateWorkspaceSave()
    revokeSessionUi()
    projectRendererRecovery()
    showBfCacheVeil(message?.takeIf { it.isNotEmpty() } ?: "Workspace closed. Checking session…")
}

internal fun GateState.releaseExpiryCover() {
    if (expiryCover == null || workspaceBinding != null) return
    expiryCover = null
    hideBfCacheVeil(false)
}

internal fun GateState.captureWorkspaceExit(): ((Boolean) -> Unit)? {
    val cover = expiryCover ?: return null
    if (workspaceBinding != null) return null
    return { cancelled ->
        if (cover === expiryCover && workspaceBinding == null) {
            if (cancelled) releaseExpiryCover() else {
                cover.waitingForUi = true
                releaseExpiryCoverIfRendererFailed()
            }
        }
    }
}

internal fun GateState.signalAppAdmission() {
    if (appMounted && app?.hidden != true && moduleFailure == null && expiryCover == null && hasFn(jsGlobal, "dispatchEvent")) callMethod(jsGlobal, "dispatchEvent", JsEvent("kodex-app-admitted"))
}

internal fun GateState.removeGate() {
    view?.cancelSessionRetry?.invoke()
    view?.conditional?.abort()
    view?.cleanup?.invoke()
    view = null
    continueGatePending = false
    shell?.replaceChildren()
    shell?.hidden = true
}

internal fun setGateMessage(gate: GateView, text: String, isError: Boolean = false, roleNotice: Boolean = false) {
    gate.showingRoleNotice = roleNotice
    gate.message.setAttribute("role", if (isError) "alert" else "status")
    gate.message.textContent = text
}

internal fun GateState.workspaceRoleNotice(id: SessionIdentity): String? {
    val exit = signInWaiter?.workspaceExit ?: return null
    if (pageHidden || !sameExitSubject(exit, id) || (exit.kind == "expired" && exit.role == id.role)) return null
    val intro = if (exit.kind == "expired") "Your current role differs from the role checked when you opened this workspace." else "A change to your role interrupted access to this workspace."
    val tail = if (exit.kind == "role-changed") "Kodex didn’t automatically clear your saved drafts or tabs this time. If they’re still in this browser, you may be able to restore them with your current permissions. Unsaved edits may be lost."
    else "Kodex tried to clear your saved drafts and tabs from this browser when the workspace closed. Neither deletion nor recovery is guaranteed."
    return "$intro\n$tail"
}

internal fun GateState.submitWith(gate: GateView, operation: suspend () -> Unit, pendingMessage: String = ""): Promise<Unit>? {
    if (gate.busy) return null
    gate.busy = true
    gate.conditional?.abort()
    setGateMessage(gate, pendingMessage)
    val buttons = queryElements(gate.card, "button").onEach { it.disabled = true }
    return jsPromise {
        try { operation() } catch (e: Throwable) {
            if (gate === view) setGateMessage(gate, errMsg(e, "Could not sign in. Try again."), true)
        } finally {
            if (gate === view) {
                gate.busy = false
                buttons.forEach { it.disabled = false }
                gate.syncControls?.invoke()
                wakePendingUpdate()
            }
        }
    }
}

internal fun GateState.handleVersionOrReleaseConflict(diagnostic: String?, conflict: Boolean = true) {
    clearInvitationState()
    revokeSessionUi()
    cancelSpeculativeFonts()
    val msg = diagnostic ?: DEFAULT_UPDATE_BANNER_MESSAGE
    if (workspaceActive) showUpdateBanner(msg) else renderGate(null, msg, isError = true, retry = { manualReloadBypassingStaleShell().await() }, retryLabel = "Reload page")?.reloadOnly = true
    requestUpdateCheck(conflict)
}

private fun GateState.handleProbeConflict(s: SessionProbeResult, checkProtocol: Boolean): Boolean {
    if (s.releaseMismatch || s.releaseState == "proof-failed") {
        handleVersionOrReleaseConflict(s.releaseDiagnostic, s.releaseMismatch || s.protocolMismatch)
        return true
    }
    if (checkProtocol && s.protocolMismatch) {
        handleVersionOrReleaseConflict(s.protocolDiagnostic)
        return true
    }
    return false
}

internal fun GateState.surfaceModuleFailure(error: Any?) {
    detachSurface()
    revokeSessionUi()
    cancelSpeculativeFonts()
    app?.hidden = true
    app?.replaceChildren()
    val diag = withDiagnostic("Could not start Kodex.", error).message.orEmpty()
    callBootGuard("markModuleFailure", diag)
    fun showReload() { renderGate(null, diag, isError = true, retry = { location.reload() }, retryLabel = "Reload page") }
    if (isProductionManifest && !hasDeviceParam && deviceCode == null && !workspaceActive && !isRecoveringEntry) {
        val badUrls = listOf("app-script", "app-wasm", "skiko-wasm").mapNotNull { assetsByRole[it]?.firstOrNull()?.let { a -> canonicalAssetUrl(a.url, scopeHref) } }
        if (isControlledByOwnScope() && badUrls.isNotEmpty()) {
            val ctrl = readRawSwController()
            Promise.all(badUrls.map { postSwMessageWithReply(ctrl, json("type" to "invalidate-asset", "url" to it, "release" to docRelease), 400) }.toTypedArray()).finally {
                if (callBootGuard("recoverOnce", "module-failure", diag) != true) showReload()
            }
            return
        }
        if (callBootGuard("recoverOnce", "module-failure", diag) == true) return
    }
    showReload()
}

internal fun GateState.onAppMountedSuccessfully() {
    requestFrame()
    startupWasms.clear()
    callBootGuard("markAppMounted")
    signalAppAdmission()
    val wasRecovering = recoveryBootPending()
    if (wasRecovering) {
        recoveredFromRecoveryUrl = true
        ignoreErrors { history.replaceState(null, "", JsUrl(location.href.unsafeCast<String>()).also { it.searchParams.delete("kodex-recover") }.href) }
    }
    if (moduleFailure == null && !isRecoveryQueryPresent()) schedulePostAuthWarmUp(wasRecovering)
    scheduleVersionPoll()
    wakePendingUpdate(wasRecovering)
}

internal fun GateState.ensureAppLoaded(): Promise<Unit> = appLoad ?: jsPromise {
    try {
        val mod = importAppModule()
        val entry = (if (mod != null && jsTypeOf(mod) == "object") JsReflect.get(mod, "app-web") ?: JsReflect.get(mod, "default") else null) ?: JsReflect.get(jsGlobal, "app-web")
        if (hasFn(entry, "then")) entry.unsafeCast<Promise<dynamic>>().await()
        if (moduleFailure != null) return@jsPromise
        if (registeredMount != null) tryCompleteAdmission() else if (!appAwaitingReady) reportModuleFailure(JsError("Kodex runtime did not register a mount callback."))
    } catch (e: Throwable) {
        reportModuleFailure(e)
    }
}.also { appLoad = it }

private fun GateState.abortForRendererFailure(markAuth: Boolean) {
    pendingHandoff = null
    cancelSpeculativeFonts()
    signInWaiter = null
    clearWorkspaceFlags()
    if (markAuth) browserAuthenticated = true
    authAdmitted = false
    removeGate()
    app?.hidden = true
    recoverySaveState = "no-workspace"
    projectRendererRecovery()
}

internal fun GateState.tryCompleteAdmission() {
    if (!authAdmitted) return
    if (rendererFailureReason != null) return abortForRendererFailure(false)
    if (moduleFailure != null) return surfaceModuleFailure(moduleFailure)
    val waiter = signInWaiter
    if (waiter != null) {
        signInWaiter = null
        removeGate()
        grantPasskeyRegistration()
        maskCanvas(surface)
        app?.hidden = false
        onAppMountedSuccessfully()
        return waiter.resolve(Unit)
    }
    if (appMounted) return
    val mount = registeredMount ?: return run { ensureAppLoaded() }
    appMounted = true
    handedOffToKotlin = true
    removeGate()
    grantPasskeyRegistration()
    app?.hidden = false
    try { mount() } catch (e: Throwable) {
        appMounted = false
        return reportModuleFailure(e)
    }
    onAppMountedSuccessfully()
}

internal fun GateState.registerAppMount(mountFn: Any?): Boolean {
    if (mountFn == null || jsTypeOf(mountFn) != "function") return false
    if (registeredMount == null) registeredMount = { JsReflect.apply(mountFn, null, emptyArray()) }
    tryCompleteAdmission()
    return true
}

internal fun GateState.reportModuleFailure(error: Any?) {
    startupWasms.clear()
    if (moduleFailure == null) moduleFailure = error ?: JsError("Kodex runtime failed to initialize.")
    if (authAdmitted) surfaceModuleFailure(moduleFailure)
}

internal fun GateState.issueHandoffAndAdmit(gen: Int, s: SessionProbeResult) {
    if (gen != authGeneration) return
    signInWaiter?.workspaceExit = null
    removeGate()
    val id = s.identity
    if (deviceCode != null && id != null) {
        cancelUpdateCheck()
        pendingHandoff = null
        cancelSpeculativeFonts()
        return launchAsync { reviewDevice(gen, id) }
    }
    if (rendererFailureReason != null) return abortForRendererFailure(true)
    if (lastIssuedGeneration != gen && id != null) {
        lastIssuedGeneration = gen
        pendingHandoff = HandoffSlot(documentId, gen, s.release ?: docRelease, s.protocol, s.tokenLabel, id, s.httpStatus)
    }
    authAdmitted = true
    callBootGuard("showLoading", if (appAwaitingReady) "Initializing renderer…" else "Loading Kodex…")
    if (startupWasms.values.any { it.loaded > 0 }) showWasmProgress()
    tryCompleteAdmission()
}

private suspend fun GateState.reviewDevice(gen: Int, id: SessionIdentity) {
    val code = deviceCode ?: return
    val gate = renderGate(null, "Checking device request…") ?: return
    val fail: (Int?, String?) -> String = { _, _ -> "Could not confirm this device request. Check the code and try again." }
    fun current() = gen == authGeneration && view === gate
    submitWith(gate, {
        val target = postAuth("device/pending", json("user_code" to code), fail)
        if (!current()) return@submitWith
        val role = optStr(target, "role")
        val agent = role == "EnvironmentAgent"
        val envId = optStr(target, "environmentId")
        if (target == null || (!agent && role != "FrontendClient") || (agent && envId.isNullOrEmpty())) throw DisplayError("This request is no longer pending or cannot be approved here.")
        val chooseOwner = agent && (id.role == "owner" || id.role == "admin")
        val form = gate.card.querySelector("#device-approval") ?: return@submitWith
        gate.card.querySelector("#auth-title")?.textContent = "Authorize device"
        gate.card.querySelector("#device-target")?.textContent = joinLines("Code: $code", "Account: ${formatAccountLabel(id)}", "Tenant: ${id.tenantName}", "Device: ${optStr(target, "label").orEmpty()}", "Role: $role", if (agent) "Environment ID: $envId" else null, if (!chooseOwner) "Owner: User (private)" else null)
        form.querySelector("#device-owner")?.hidden = !chooseOwner
        formItem(form, "scope")?.value = "user"
        form.hidden = false
        setGateMessage(gate, "")
        addEventListener(form, "submit") { e ->
            e.preventDefault()
            val sub = e.submitter ?: return@addEventListener
            if (!current()) return@addEventListener
            val approved = sub.value == "approve"
            val dec = json("user_code" to code, "approved" to approved).apply { if (approved && agent) this["scope"] = if (chooseOwner && formItem(form, "scope")?.value == "tenant") "tenant" else "user" }
            submitWith(gate, {
                val latest = fetchSessionProbe(true)
                if (!current()) return@submitWith
                if (!sameIdentity(id, latest.identity)) return@submitWith probe(false, "Account changed. Review the request again.")
                if (postAuth("device/decide", dec, fail) != true) throw DisplayError("This request is no longer pending.")
                if (!current()) return@submitWith
                history.replaceState(history.state, "", base.pathname)
                renderGate(null, if (approved) "Device approved. Return to your client." else "Device denied.", retryLabel = "Open Kodex", retry = { location.replace(scopeHref) })
            }, if (approved) "Approving device…" else "Denying device…")
        }
    }, "Checking device request…")?.await()
}

// --- Invitations ---

private fun isConfirmedNotApplied(e: Any?): Boolean = e is DisplayError && !e.transportFailure && !e.invalidResponse && e.httpStatus != null && e.httpStatus in 400..499 && e.effect == "not_applied"

private fun inviteHttpFailure(kind: String, status: Int?, code: String?): String = when {
    code == "INVALID_INVITATION" && kind != "email" -> "This invitation is invalid, expired, or already used."
    code == "EMAIL_VERIFICATION_DISABLED" && kind != "lookup" -> "Email verification is unavailable."
    code == "BUSY" && kind != "lookup" -> "${if (kind == "email") "Verification code" else "Registration"} service is busy. Try again shortly."
    status == 429 -> "Too many attempts. Try again later."
    status == 426 -> "A newer version of Kodex is required. Reload to continue."
    status == 403 -> if (kind == "lookup") "Could not verify the invitation request origin. Check the link and try again." else "This ${if (kind == "email") "verification code" else "registration"} request is not allowed. Check your browser session and origin, then try again."
    status != null && temporarySessionStatus(status) -> when (kind) {
        "lookup" -> "Invitation service is temporarily unavailable. Try again."
        "email" -> "Verification code service is temporarily unavailable."
        else -> "Registration service is temporarily unavailable. Check your session and invitation status before retrying."
    }
    status != null && status >= 500 -> when (kind) {
        "lookup" -> "Could not check this invitation because the server encountered an error. Try again."
        "email" -> "Could not confirm whether a verification code was sent because the server encountered an error."
        else -> "Could not confirm registration because the server encountered an error. Check your session and invitation status before retrying."
    }
    status == null && kind == "email" -> "Could not confirm whether a verification code was sent due to a network or timeout error."
    status == null && kind == "accept" -> "Could not confirm registration due to a network or timeout error. Check your session and invitation status before retrying."
    kind == "lookup" -> "Could not check this invitation. Try again."
    kind == "email" -> "Could not confirm whether a verification code was sent."
    else -> "Could not complete registration. Check your session and invitation status before retrying."
}

private fun notAppliedMsg(e: DisplayError, isAccept: Boolean): String = when (e.errorCode) {
    "EMAIL_VERIFICATION_DISABLED" -> "Email verification is unavailable. Clear the email field to register without an email address."
    "RESOURCE_NAME_CONFLICT" -> if (isAccept) "The username or email address from your last registration attempt was not available. Choose another and try again." else e.message.orEmpty()
    "INVALID_REQUEST" -> if (isAccept) "The details submitted in your last registration attempt were invalid. Check your username, optional email, verification code, display name, and password (12–1024 characters), then try again." else "Enter a valid email address and try again."
    "RATE_LIMITED" -> if (isAccept) "Too many attempts. Wait a moment and try again." else "Too many verification code requests. Wait before trying again."
    "BUSY" -> "${if (isAccept) "Registration" else "Verification code"} service is busy. Try again shortly."
    "FORBIDDEN" -> "This request is not allowed. Check your browser session and origin, then try again."
    else -> e.message.orEmpty()
}

private fun formatInviteDetails(p: Any, emailEnabled: Boolean): String = joinLines(
    "Tenant: ${optStr(p, "tenantName").orEmpty()} · Role: ${optStr(p, "role").orEmpty()}",
    "Expires: ${optStr(p, "expiresAt").orEmpty()}",
    if (emailEnabled) "Email verification: available" else "Email verification: unavailable (email registration is disabled)",
)

private fun GateState.clearInvitationState() {
    invitationToken = null
    invitationResultUnconfirmed = false
}

private fun GateState.beginFreshAuthProbe(): Int {
    val gen = advanceAuthGeneration()
    cancelSpeculativeFonts()
    return gen
}

private suspend fun GateState.clearInviteAndProbe(useExisting: Boolean = true) {
    clearInvitationState()
    probe(useExisting)
}

private suspend fun GateState.logoutVerifiedIdentity(
    expected: SessionIdentity,
    onIdentityChanged: (SessionIdentity) -> Unit,
    onAlreadySignedOut: (SessionProbeResult) -> Unit,
    next: suspend () -> Unit,
) {
    val gen = beginFreshAuthProbe()
    val s = fetchCheckedSession(gen, true) { throw it } ?: return
    if (!s.authenticated || s.identity == null) return onAlreadySignedOut(s)
    if (!sameIdentity(s.identity, expected)) {
        pendingQuestion = null
        return onIdentityChanged(s.identity)
    }
    try {
        logoutRequest()
    } catch (e: Throwable) {
        if (gen != authGeneration) return
        if (isConflictError(e)) return handleVersionOrReleaseConflict(e.message)
        throw e
    }
    if (gen != authGeneration) return
    next()
}

private fun GateState.renderSignedInInvitationGate(id: SessionIdentity, preview: Any?, notice: String = "") {
    val header = preview?.let { "${formatInviteDetails(it, optBool(it, "emailVerificationEnabled") == true)}\n" }.orEmpty()
    val gate = renderGate(
        null, "$header${notice.ifEmpty { "Sign out of ${formatAccountLabel(id)} to create a new account." }}",
        retryLabel = "Sign out and continue",
        retry = {
            logoutVerifiedIdentity(
                expected = id,
                onIdentityChanged = { latest -> renderSignedInInvitationGate(latest, preview, "The active browser session changed to ${formatAccountLabel(latest)}. The new account was not signed out. Sign out of ${formatAccountLabel(latest)} to create a new account.") },
                onAlreadySignedOut = { s -> renderGate(s, "No browser session is active. Sign in to continue.", retry = { probe(true) }, retryLabel = "Continue with invitation") },
                next = { probe(true) },
            )
        },
        secondaryLabel = "Back to sign in",
        secondaryRetry = { clearInviteAndProbe(true) },
    )
    gate?.onSessionChanged = { diag -> if (view === gate) launchAsync { probe(true, diag, isError = true) } }
}

private fun GateState.renderSessionConfirmationGate(id: SessionIdentity, msg: String, allowRecheck: Boolean = false) {
    val canRecheck = allowRecheck && !invitationToken.isNullOrEmpty()
    val gate = renderGate(
        null, msg, title = "Confirm account", retryLabel = "Continue as ${formatAccountLabel(id)}",
        retry = { clearInvitationState(); confirmSpecificIdentity(id) },
        secondaryLabel = if (canRecheck) "Sign out and check invitation" else "Sign out and sign in",
        secondaryRetry = {
            logoutVerifiedIdentity(
                expected = id,
                onIdentityChanged = { latest -> renderSessionConfirmationGate(latest, "The active browser session changed to ${formatAccountLabel(latest)}. The new account was not signed out. Confirm which account to use before continuing.", allowRecheck) },
                onAlreadySignedOut = { s ->
                    if (canRecheck) renderUnconfirmedInviteGate("No browser session is active. Check the invitation status before retrying, or sign in with your account.", isError = false)
                    else { clearInvitationState(); renderGate(s, "No browser session is active. Sign in to continue.") }
                },
                next = { if (canRecheck) recheckUnconfirmedInvitation() else clearInviteAndProbe(false) },
            )
        },
    )
    gate?.onSessionChanged = { _ -> if (view === gate) launchAsync { if (canRecheck) recheckUnconfirmedInvitation() else clearInviteAndProbe(false) } }
}

internal fun GateState.renderUnconfirmedInviteGate(msg: String, isError: Boolean = true) {
    renderGate(null, msg, isError = isError, title = "Registration result unconfirmed", retryLabel = "Check session and invitation", retry = { recheckUnconfirmedInvitation() }, secondaryLabel = "Go to sign in", secondaryRetry = { clearInviteAndProbe(true) })
}

private suspend fun GateState.fetchCheckedSession(gen: Int, checkProtocol: Boolean, onError: (Throwable) -> Unit): SessionProbeResult? {
    val s = try { fetchSessionProbe(true) } catch (e: Throwable) {
        if (gen != authGeneration) return null
        if (isConflictError(e)) {
            handleVersionOrReleaseConflict(e.message)
            return null
        }
        if (e is TemporarySessionError) requestUpdateCheck()
        onError(e)
        return null
    }
    if (gen != authGeneration) return null
    checkQuestionIdentity(if (s.authenticated) s.identity else null)
    return if (handleProbeConflict(s, checkProtocol && s.authenticated)) null else s
}

private suspend fun GateState.confirmSpecificIdentity(expected: SessionIdentity) {
    val gen = beginFreshAuthProbe()
    val s = fetchCheckedSession(gen, true) { throw it } ?: return
    if (!s.authenticated || s.identity == null) return run { renderGate(s, "No browser session is active. Sign in to continue.") }
    if (!sameIdentity(s.identity, expected)) {
        pendingQuestion = null
        return renderSessionConfirmationGate(s.identity, "The active browser session changed to ${formatAccountLabel(s.identity)}. Confirm before continuing.")
    }
    issueHandoffAndAdmit(gen, s)
}

private fun GateState.enterAcceptedConfirmation(acceptedResult: Any, announce: Boolean = true) {
    clearInvitationState()
    advanceAuthGeneration()
    val confirmGate = renderGate(null, "Account created. Confirming your session…", title = "Account created", retry = null) ?: return
    submitWith(confirmGate, {
        val acceptedId = parseSessionIdentity(acceptedResult) ?: throw DisplayError("Invitation acceptance did not confirm authentication.")
        fun showFail(text: String) { renderGate(null, text, isError = true, title = "Account created", retryLabel = "Check session again", retry = { enterAcceptedConfirmation(acceptedResult, false) }, secondaryLabel = "Go to sign in", secondaryRetry = { clearInviteAndProbe(false) }) }
        try {
            confirmedLogin(
                acceptedResult, announce,
                onUnauthenticated = { s -> if (view === confirmGate) showFail(joinLines("Your account was created, but no browser session was confirmed. Make sure cookies are enabled, then sign in.", s.diagnostic)) },
                onMismatch = { s -> if (view === confirmGate && s.identity != null) renderSessionConfirmationGate(s.identity, "Your account was created (${formatAccountLabel(acceptedId)}), but the active browser session is ${formatAccountLabel(s.identity)}. Confirm which account to use before continuing.") },
                onTemporaryError = { e -> if (view === confirmGate) showFail(joinLines("Your account was created, but the session check temporarily failed. Check your session again or go to sign in.", e.message)) },
            )
        } catch (e: Throwable) {
            if (view !== confirmGate) return@submitWith
            if (isConflictError(e)) return@submitWith handleVersionOrReleaseConflict(e.message)
            showFail("Your account was created, but the session check failed.\n${errMsg(e, "Could not confirm your session.")}")
        }
    }, "Account created. Confirming your session…")
}

private suspend fun GateState.recheckUnconfirmedInvitation() {
    val gen = advanceAuthGeneration()
    val s = fetchCheckedSession(gen, true) { e -> renderUnconfirmedInviteGate("Could not check the current browser session. The registration result is still unconfirmed.\n${errMsg(e, "Could not reach the Kodex backend.")}") } ?: return
    if (s.authenticated && s.identity != null) return renderSessionConfirmationGate(s.identity, "A browser session is active as ${formatAccountLabel(s.identity)}. This does not prove the invitation request created it. Confirm before continuing, or sign out to check the invitation.", !invitationToken.isNullOrEmpty())
    val token = invitationToken
    if (token.isNullOrEmpty()) {
        invitationResultUnconfirmed = false
        return run { renderGate(null, "No browser session is active, and the invitation token is no longer in memory. Reopen the original invite link, or sign in with the credentials you set.", isError = true, retryLabel = "Go to sign in", retry = { probe(true) }) }
    }
    val preview = try { postAuth("invitations/lookup", json("token" to token), { st, c -> inviteHttpFailure("lookup", st, c) }) } catch (e: Throwable) {
        if (gen != authGeneration) return
        if (isConflictError(e)) return handleVersionOrReleaseConflict(e.message)
        if (isConfirmedNotApplied(e) && (e as DisplayError).errorCode == "INVALID_INVITATION") {
            clearInvitationState()
            return run { renderGate(null, "This invitation is no longer active (it may have been used, expired, or revoked). If you just created your account, sign in with the username or email you chose.", isError = true, retryLabel = "Go to sign in", retry = { probe(true) }) }
        }
        return renderUnconfirmedInviteGate("No browser session is active, and the invitation status could not be confirmed. Do not resubmit blindly.\n${errMsg(e, "Could not check the invitation.")}")
    }
    if (gen != authGeneration) return
    if (!validInvitationPreview(preview)) return renderUnconfirmedInviteGate("No browser session is active, and the invitation lookup returned an invalid response. Do not resubmit blindly.")
    invitationResultUnconfirmed = false
    renderInvitationForm(gen, preview, "Session check returned signed out and the invitation is still pending. You can submit a new registration, or go back to sign in.")
}

private class SendFeedback(val target: String, val kind: String, val text: String)

private fun GateState.renderInvitationForm(gen: Int, preview: Any, notice: String = "") {
    val gate = renderGate(null, notice, title = "Join Kodex", retry = { clearInviteAndProbe(true) }, retryLabel = "Back to sign in", secondaryLabel = "Check invitation", secondaryRetry = { probe(true) }) ?: return
    val form = gate.card.querySelector("#invite-registration") ?: return
    form.hidden = false
    form.noValidate = true
    val usernameInput = formItem(form, "username")
    val emailInput = formItem(form, "email")
    val emailCodeInput = formItem(form, "email_code")
    val displayNameInput = formItem(form, "display_name")
    val passwordInput = formItem(form, "password")
    val sendCodeBtn = form.querySelector("#invite-send-code")
    val codeStatusEl = form.querySelector("#invite-code-status")
    val activeToken = invitationToken ?: return
    var emailEnabled = optBool(preview, "emailVerificationEnabled") == true
    var lastFb: SendFeedback? = null
    var cooldownTimer: Int? = null
    var disposed = false
    var cooldownUntil = 0.0
    var lastEmailTarget: String? = null
    var codeEditRev = 0L

    fun ownsForm() = !disposed && view === gate && gen == authGeneration && invitationToken == activeToken
    fun setField(input: dynamic, hintId: String, err: String?, ok: String) {
        input.setCustomValidity(err.orEmpty())
        if (err != null) input.setAttribute("aria-invalid", "true") else input.removeAttribute("aria-invalid")
        form.querySelector("#$hintId")?.textContent = err ?: ok
    }
    fun clearEmailCode() {
        emailCodeInput.value = ""
        setField(emailCodeInput, "invite-email-code-hint", null, "Enter the 8-digit code sent to this email address (including leading zeros).")
    }
    fun curEmail() = parseOptionalEmailOutcome(emailInput.value.unsafeCast<String>()).let { if (it.first) it.second else null }
    fun setCodeStatus(text: String, isError: Boolean) {
        val role = if (isError) "alert" else "status"
        if (text.isEmpty()) {
            if (codeStatusEl.hidden != true || !(codeStatusEl.textContent as? String).isNullOrEmpty() || codeStatusEl.getAttribute("role") != "status") {
                codeStatusEl.textContent = ""
                codeStatusEl.hidden = true
                codeStatusEl.setAttribute("role", "status")
            }
            return
        }
        if (codeStatusEl.getAttribute("role") != role) codeStatusEl.setAttribute("role", role)
        if (codeStatusEl.textContent != text) codeStatusEl.textContent = text
        if (codeStatusEl.hidden == true) codeStatusEl.hidden = false
    }
    fun remCooldown(email: String?) = if (email == null) 0 else max(0, ceil((cooldownUntil - Date.now()) / 1000.0).toInt())
    fun updateMeta() {
        withDom(form.querySelector("#invite-preview-meta")) { it.textContent = formatInviteDetails(preview, emailEnabled); it.hidden = false }
        form.querySelector("#invite-email-label-text")?.textContent = if (emailEnabled) "Email (optional)" else "Email (optional — verification unavailable)"
    }
    fun stopCooldown() {
        cooldownTimer?.let(::clearInterval)
        cooldownTimer = null
    }
    fun renderTiming(email: String?, rem: Int) {
        val sending = gate.sendController != null
        val fb = lastFb
        val verb = if (email != null && fb?.target == email && (fb.kind in allowedEmailDeliveries || fb.kind == "Unconfirmed")) "Resend" else "Send"
        sendCodeBtn.textContent = if (sending) "Request pending…" else if (rem > 0) "$verb in ${rem}s" else "$verb verification code"
        withDom(form.querySelector("#invite-code-countdown")) {
            it.hidden = !emailEnabled || rem <= 0
            it.textContent = if (rem > 0) "Wait ${rem}s before requesting a code." else ""
        }
    }
    fun renderCodeStatus(email: String?) {
        if (gate.sendController != null) return setCodeStatus("Processing the verification code request started when you clicked…", false)
        val fb = lastFb ?: return setCodeStatus("", false)
        if (email != null && email == fb.target) return setCodeStatus(fb.text, fb.kind != "Submitted")
        val tail = "Switch back to that address to view its details."
        val (msg, err) = when {
            fb.kind in allowedEmailDeliveries -> "A verification code was issued for another email address. $tail" to false
            fb.kind == "Rejected" -> "A verification code request for another email address was rejected. $tail" to true
            fb.kind == "notSent" -> "A verification code request for another email address was not sent. $tail" to true
            fb.kind == "NotApplied" -> "A verification code request for another email address was not applied. $tail" to true
            else -> "A verification code request for another email address could not be confirmed. Wait before requesting another code, and switch back to that address to view its details." to true
        }
        setCodeStatus(msg, err)
    }
    lateinit var syncControls: () -> Unit
    syncControls = {
        if (!disposed) {
            stopCooldown()
            val rawEmail = emailInput.value.unsafeCast<String>()
            val email = curEmail()
            val rem = if (emailEnabled) remCooldown(email) else 0
            val sending = gate.sendController != null
            val statusOnly = emailEnabled && email == null && (sending || lastFb != null)
            form.querySelector("#invite-email-verification")?.hidden = !emailEnabled || (rawEmail.trim(' ').isEmpty() && !statusOnly)
            form.querySelector(".inline-action-row")?.hidden = statusOnly
            form.querySelector("#invite-email-code-label")?.hidden = !emailEnabled || email == null
            emailCodeInput.disabled = !emailEnabled || email == null
            sendCodeBtn.disabled = gate.busy || sending || !emailEnabled || email == null || rem > 0
            renderTiming(email, rem)
            renderCodeStatus(email)
            form.querySelector("button[type=\"submit\"]")?.disabled = gate.busy || sending
            if (view === gate && gen == authGeneration && rem > 0) {
                cooldownTimer = setInterval({
                    if (disposed || view !== gate || gen != authGeneration) return@setInterval stopCooldown()
                    if (emailInput.value != rawEmail) return@setInterval syncControls()
                    val nextRem = if (emailEnabled) remCooldown(email) else 0
                    if (nextRem <= 0) syncControls() else renderTiming(email, nextRem)
                }, 1_000)
            }
        }
    }
    fun <T> validateField(input: dynamic, hintId: String, emptyHint: String, invalidMsg: String, parse: (String) -> Pair<T?, String>): T? {
        val raw = input.value.unsafeCast<String>()
        if (raw.isEmpty()) {
            setField(input, hintId, null, emptyHint)
            return null
        }
        val (v, okHint) = parse(raw)
        setField(input, hintId, if (v == null) invalidMsg else null, okHint)
        return v
    }
    fun updateUsername() = validateField(usernameInput, "invite-username-hint", "1–64 ASCII characters (a–z, 0–9, ., _, -), starting with a letter or digit; not a UUID. Outer spaces are trimmed.", "Use a 1–64 character lowercase-compatible ASCII username (a–z, 0–9, ., _, -), starting with a letter or digit, not a UUID or email.") { r ->
        val p = parseLoginIdentity(r) as? LoginIdentity.Username
        p?.value to (if (p != null && p.value != r) "Will be saved as username: ${p.value}." else "Valid username.")
    }
    fun updateEmail(): Pair<Boolean, String?> {
        val raw = emailInput.value.unsafeCast<String>()
        val parsed = parseOptionalEmailOutcome(raw)
        val next = if (parsed.first) parsed.second else null
        if (next != lastEmailTarget) {
            lastEmailTarget = next
            clearEmailCode()
            syncControls()
        }
        when {
            raw.isEmpty() || (parsed.first && parsed.second == null) -> setField(emailInput, "invite-email-hint", null, if (!emailEnabled) "Email verification is unavailable. Leave email blank to register without an email address." else if (raw.isNotEmpty()) "Optional; will be left blank." else "Optional, up to 254 characters. Outer spaces are trimmed. Verification code is required if provided.")
            !emailEnabled -> setField(emailInput, "invite-email-hint", "Email verification is unavailable. Clear the email field to register without an email address.", "")
            !parsed.first -> setField(emailInput, "invite-email-hint", "Enter a valid email address (up to 254 characters), or leave it blank.", "")
            else -> setField(emailInput, "invite-email-hint", null, if (parsed.second != raw) "Will be saved as email: ${parsed.second}. Verification code required." else "Valid optional email. Verification code required.")
        }
        return parsed
    }
    fun updateEmailCode() = validateField(emailCodeInput, "invite-email-code-hint", "Enter the 8-digit code sent to this email address (including leading zeros).", "Verification code must be exactly 8 digits (0–9, including leading zeros).") { r -> r.takeIf(emailCodeRegex::matches) to "Valid 8-digit code format." }
    fun updateDisplayName() = validateField(displayNameInput, "invite-display-name-hint", "Required. Outer whitespace is trimmed; control characters are not allowed.", "Display name cannot be blank or contain control characters.") { r ->
        val n = normalizeDisplayName(r)
        n to (if (n != null && n != r) "Outer whitespace will be trimmed." else "Valid display name.")
    }
    fun updatePassword(): Boolean = validateField(passwordInput, "invite-password-hint", "12–1024 characters; not trimmed and not blank.", "Password must be 12–1024 characters and not blank.") { r -> (if (isValidNewPassword(r)) true else null) to "Length: ${r.length} characters (not trimmed)." } == true
    fun disableEmail() {
        emailEnabled = false
        lastFb = null
        clearEmailCode()
        updateMeta()
        updateEmail()
        setCodeStatus("", false)
    }
    fun abortForConflict(msg: String?, conflict: Boolean = true) {
        gate.cleanup?.invoke()
        form.remove()
        handleVersionOrReleaseConflict(msg, conflict)
    }
    usernameInput.addEventListener("input", { updateUsername() })
    emailInput.addEventListener("input", { updateEmail() })
    emailCodeInput.addEventListener("input", {
        codeEditRev += 1L
        updateEmailCode()
    })
    displayNameInput.addEventListener("input", { updateDisplayName() })
    passwordInput.addEventListener("input", { updatePassword() })
    gate.syncControls = {
        if (!disposed) {
            syncControls()
            queryElements(form, "input").forEach { it.readOnly = gate.acceptInFlight }
        }
    }
    gate.cleanup = {
        if (!disposed) {
            disposed = true
            gate.sendController?.let {
                gate.sendController = null
                it.abort()
            }
            stopCooldown()
            cooldownUntil = 0.0
            lastFb = null
            setCodeStatus("", false)
            for (k in listOf("username", "email", "display_name", "password")) formItem(form, k)?.value = ""
            clearEmailCode()
            form.reset()
        }
    }
    gate.clearTransientInputs = {
        if (!disposed && view === gate) {
            if (gate.acceptInFlight) {
                invitationResultUnconfirmed = true
                removeGate()
            } else gate.cleanup?.invoke()
        }
    }
    gate.onSessionChanged = { diag ->
        if (!disposed && view === gate) {
            gate.cleanup?.invoke()
            advanceAuthGeneration()
            if (gate.acceptInFlight) {
                form.remove()
                invitationResultUnconfirmed = true
                renderUnconfirmedInviteGate("$diag\nThe registration request may or may not have completed. Check your current session and invitation status before retrying.")
            } else launchAsync { probe(true, diag, isError = true) }
        }
    }
    updateMeta()
    updateEmail()
    updateEmailCode()
    syncControls()

    sendCodeBtn.addEventListener("click", {
        if (!ownsForm() || gate.busy || gate.sendController != null) return@addEventListener
        if (!emailEnabled) {
            syncControls()
            setGateMessage(gate, "Email verification is unavailable. Clear the email field to register without an email address.", true)
            return@addEventListener emailInput.focus()
        }
        val (ok, targetEmail) = updateEmail()
        if (!ok || targetEmail == null) {
            syncControls()
            setCodeStatus("Enter a valid email address before requesting a verification code.", true)
            return@addEventListener emailInput.focus()
        }
        if (remCooldown(targetEmail) > 0) return@addEventListener syncControls()
        val nonce = try { createCommandNonce() } catch (e: Throwable) {
            lastFb = SendFeedback(targetEmail, "notSent", if (e is DisplayError) e.message.orEmpty() else "Could not prepare verification code request.")
            return@addEventListener syncControls()
        }
        val sentRev = codeEditRev
        val ctrl = JsAbortController().also { gate.sendController = it }
        lastFb = null
        setGateMessage(gate, "")
        syncControls()
        launchAsync {
            fun curSend() = ownsForm() && gate.sendController === ctrl && !ctrl.signal.aborted
            try {
                val res = postAuth("invitations/email-code", json("token" to activeToken, "email" to targetEmail), { s, c -> inviteHttpFailure("email", s, c) }, signal = ctrl.signal, timeoutMs = 30_000, commandNonce = nonce)
                if (!curSend()) return@launchAsync
                val st = optStr(res, "status").orEmpty()
                if (st == "Rejected") {
                    lastFb = SendFeedback(targetEmail, "Rejected", "Could not send a verification code for this invitation and email address. Wait before trying again, check that the address is valid, or confirm the invitation is still active.")
                    return@launchAsync
                }
                (optInt(res, "cooldownRemainingMillis") ?: 0).let { if (it > 0) cooldownUntil = Date.now() + it.toDouble() }
                val exp = optStr(res, "expiresAt").orEmpty()
                lastFb = SendFeedback(
                    targetEmail, st,
                    when (st) {
                        "Submitted" -> "Verification code submitted to the mail server (delivery is not guaranteed). Enter the 8-digit code when it arrives. Expires at $exp."
                        "DeliveryRejected" -> "A verification code was issued, but the email could not be sent. If this code arrives, you can enter it below (expires at $exp). Wait for the cooldown to end before requesting a new code."
                        else -> "A verification code was issued, but mail delivery could not be confirmed. Check your inbox and enter the code if it arrives (expires at $exp), or wait for the cooldown to resend."
                    },
                )
                if (isEmailCodeReplyFresh(sentRev, codeEditRev, targetEmail, curEmail().orEmpty())) clearEmailCode()
            } catch (e: Throwable) {
                if (!curSend()) return@launchAsync
                when {
                    isConflictError(e) -> abortForConflict(e.message)
                    e is DisplayError && e.notSent -> lastFb = SendFeedback(targetEmail, "notSent", e.message.orEmpty())
                    isConfirmedNotApplied(e) -> {
                        val d = e as DisplayError
                        if (d.errorCode == "EMAIL_VERIFICATION_DISABLED") {
                            disableEmail()
                            setGateMessage(gate, "Email verification is unavailable. Clear the email field to register without an email address.", true)
                        } else lastFb = SendFeedback(targetEmail, "NotApplied", notAppliedMsg(d, false))
                    }
                    else -> lastFb = SendFeedback(targetEmail, "Unconfirmed", "${errMsg(e, "Could not confirm whether a verification code was sent.")}\nDo not resend immediately. If a code arrives, you can enter it below. Wait before manually requesting another code.")
                }
            } finally {
                if (gate.sendController === ctrl) {
                    gate.sendController = null
                    if (!disposed && view === gate) syncControls()
                }
            }
        }
    })

    addEventListener(form, "submit") { event ->
        event.preventDefault()
        if (!ownsForm() || gate.busy || gate.sendController != null) return@addEventListener
        fun failFocus(msg: String, el: dynamic) {
            setGateMessage(gate, msg, true)
            el.focus()
        }
        val username = updateUsername() ?: return@addEventListener failFocus("Enter a valid username (1–64 ASCII characters, not a UUID or email).", usernameInput)
        val (emailOk, normEmail) = updateEmail()
        if (!emailOk) return@addEventListener failFocus("Enter a valid email address (up to 254 characters), or leave it blank.", emailInput)
        var emailCode: String? = null
        if (normEmail != null) {
            if (!emailEnabled) return@addEventListener failFocus("Email verification is unavailable. Clear the email field to register without an email address.", emailInput)
            emailCode = updateEmailCode() ?: return@addEventListener failFocus("Enter the 8-digit verification code sent to this email address (including leading zeros).", emailCodeInput)
        } else clearEmailCode()
        val displayName = updateDisplayName() ?: return@addEventListener failFocus("Enter a valid display name without control characters.", displayNameInput)
        val password = passwordInput.value.unsafeCast<String>()
        if (!updatePassword()) return@addEventListener failFocus("Password must be 12–1024 characters and not blank.", passwordInput)
        val payload = json("token" to activeToken, "username" to username, "displayName" to displayName, "password" to password).apply {
            if (normEmail != null) {
                this["email"] = normEmail
                this["emailCode"] = emailCode
            }
        }
        val nonce = try { createCommandNonce() } catch (e: Throwable) {
            return@addEventListener setGateMessage(gate, if (e is DisplayError) e.message.orEmpty() else "Could not prepare request.", true)
        }
        gate.acceptInFlight = true
        submitWith(gate, {
            val accepted: dynamic = try {
                gate.syncControls?.invoke()
                postAuth("invitations/accept", payload, { s, c -> inviteHttpFailure("accept", s, c) }, timeoutMs = 30_000, commandNonce = nonce)
            } catch (e: Throwable) {
                if (!ownsForm()) return@submitWith
                if (isConflictError(e)) return@submitWith abortForConflict(e.message)
                if (e is DisplayError && e.notSent) throw e
                if (isConfirmedNotApplied(e)) {
                    val d = e as DisplayError
                    when (d.errorCode) {
                        "EMAIL_VERIFICATION_DISABLED" -> {
                            disableEmail()
                            syncControls()
                            throw DisplayError(notAppliedMsg(d, true), d.httpStatus, errorCode = d.errorCode, effect = d.effect)
                        }
                        "INVALID_INVITATION" -> {
                            clearInvitationState()
                            return@submitWith run { renderGate(null, "This invitation is invalid, expired, or already used.", isError = true, retry = { clearInviteAndProbe(true) }, retryLabel = "Open Kodex") }
                        }
                        "FORBIDDEN" -> {
                            val cur = try { fetchSessionProbe(true) } catch (pe: Throwable) {
                                if (!ownsForm()) return@submitWith
                                if (isConflictError(pe)) return@submitWith abortForConflict(pe.message)
                                throw e
                            }
                            if (!ownsForm()) return@submitWith
                            if (cur.releaseMismatch || cur.releaseState == "proof-failed") return@submitWith abortForConflict(cur.releaseDiagnostic, cur.releaseMismatch || cur.protocolMismatch)
                            if (cur.authenticated && cur.identity != null) {
                                gate.cleanup?.invoke()
                                form.remove()
                                if (cur.protocolMismatch) handleVersionOrReleaseConflict(cur.protocolDiagnostic) else renderSignedInInvitationGate(cur.identity, preview)
                                return@submitWith
                            }
                            throw DisplayError(notAppliedMsg(d, true), d.httpStatus, errorCode = d.errorCode, effect = d.effect)
                        }
                        else -> throw DisplayError(notAppliedMsg(d, true), d.httpStatus, errorCode = d.errorCode, effect = d.effect)
                    }
                }
                invitationResultUnconfirmed = true
                advanceAuthGeneration()
                return@submitWith renderUnconfirmedInviteGate("${errMsg(e, "Could not confirm invitation registration.")}\nThe registration request may or may not have completed. Check your current session and invitation status before retrying, or try signing in with the username or email you chose.")
            } finally {
                gate.acceptInFlight = false
            }
            if (!ownsForm()) return@submitWith
            if (optStr(accepted, "status") == "Rejected") throw DisplayError("The account could not be created from the details submitted in your last registration attempt. Check your username, email, verification code, display name, password, and invitation status, then try again.", httpStatus = 200, effect = "not_applied")
            enterAcceptedConfirmation(JsReflect.get(accepted, "session"))
        }, "Creating account…")
    }
}

private suspend fun GateState.showInvitation(gen: Int, s: SessionProbeResult) {
    if (invitationResultUnconfirmed) return renderUnconfirmedInviteGate("A previous registration attempt has an unconfirmed result. Check your current session and invitation status before retrying, or sign in with the username or email you chose.")
    val token = invitationToken
    if (token.isNullOrEmpty()) return run { renderGate(null, if (invitationRecoveryEntry) "The invitation token was lost during recovery. Reopen the original invite link to continue." else "This invitation link is missing a valid token. Reopen the original invite link to continue.", isError = true, retry = { clearInviteAndProbe(true) }, retryLabel = "Open Kodex") }
    val preview = postAuth("invitations/lookup", json("token" to token), { st, c -> inviteHttpFailure("lookup", st, c) })
    if (gen != authGeneration) return
    if (!validInvitationPreview(preview)) throw DisplayError("The invitation lookup returned an invalid response.", invalidResponse = true)
    if (s.authenticated && s.identity != null) renderSignedInInvitationGate(s.identity, preview) else renderInvitationForm(gen, preview)
}

internal suspend fun GateState.confirmedLogin(
    result: Any?, announce: Boolean = true, onUnauthenticated: ((SessionProbeResult) -> Unit)? = null,
    onMismatch: ((SessionProbeResult) -> Unit)? = null, onTemporaryError: ((TemporarySessionError) -> Unit)? = null,
) {
    val expected = (if (optBool(result, "authenticated") == true) parseSessionIdentity(result) else null) ?: throw DisplayError("Sign-in response did not confirm authentication.")
    pendingQuestion = null
    if (announce) announceSessionChange()
    val gen = beginFreshAuthProbe()
    val s = fetchCheckedSession(gen, false) { e -> if (e is TemporarySessionError && onTemporaryError != null) onTemporaryError(e) else throw e } ?: return
    if (!s.authenticated || s.identity == null) return onUnauthenticated?.invoke(s) ?: throw DisplayError(joinLines("Sign-in could not be confirmed. Make sure cookies are enabled and try again.", s.diagnostic))
    if (!sameIdentity(s.identity, expected)) {
        pendingQuestion = null
        return onMismatch?.invoke(s) ?: probe(false, "The signed-in account changed. Check your account before continuing.")
    }
    if (s.protocolMismatch) return handleVersionOrReleaseConflict(s.protocolDiagnostic)
    issueHandoffAndAdmit(gen, s)
}

internal fun GateState.renderGate(
    status: SessionProbeResult?, message: String = "", isError: Boolean = false, roleNotice: Boolean = false,
    title: String? = null, retry: (suspend () -> Unit)? = { probe(true) }, retryLabel: String = "Check session again",
    secondaryRetry: (suspend () -> Unit)? = null, secondaryLabel: String? = null, continuePending: Boolean = false, keepQuestion: Boolean = false,
): GateView? {
    val shellEl = shell ?: return null
    val tpl = template ?: return null
    removeGate()
    revokeSessionUi(keepQuestion)
    hideUpdateBanner()
    continueGatePending = continuePending
    app?.hidden = true
    val card = tpl.content.firstElementChild.cloneNode(true)
    fun find(id: String): dynamic = card.querySelector("#$id")
    val msgEl = find("auth-message") ?: return null
    val gate = GateView(card, msgEl).also { view = it }
    if (title != null) find("auth-title")?.textContent = title else if (status == null || status.authenticated) find("auth-title")?.textContent = "Kodex"
    setGateMessage(gate, message, isError, roleNotice)
    find("device-note")?.hidden = deviceCode == null || status == null || status.authenticated
    withDom(find("auth-retry")) { btn ->
        btn.hidden = retry == null
        btn.textContent = retryLabel
        if (retry != null) btn.addEventListener("click", { gate.cancelSessionRetry?.invoke(); submitWith(gate, retry) })
    }
    if (secondaryRetry != null && secondaryLabel != null) {
        val sec = document.createElement("button")
        sec.type = "button"
        sec.textContent = secondaryLabel
        sec.addEventListener("click", { gate.cancelSessionRetry?.invoke(); submitWith(gate, secondaryRetry) })
        card.append(sec)
    }
    if (status != null && !status.authenticated) {
        val password = find("password-login")
        val passkey = find("passkey-login")
        password?.hidden = false
        passkey?.hidden = !status.passkeyAvailable || !supportedPasskeys()
        fun runSignIn(op: suspend () -> Unit) = submitWith(gate, { try { op() } catch (e: Throwable) { if (view === gate && isConflictError(e)) handleVersionOrReleaseConflict(e.message) else throw e } })
        password?.addEventListener("submit", { e: JsEvent ->
            e.preventDefault()
            if (view !== gate || gate.busy) return@addEventListener
            val loginInput = formItem(password, "login")
            val login = (loginInput?.value as? String).orEmpty()
            val secret = (formItem(password, "password")?.value as? String).orEmpty()
            if (login.trim(' ').isEmpty()) {
                setGateMessage(gate, "Enter your username or email address.", true)
                return@addEventListener loginInput?.focus()
            }
            runSignIn {
                confirmedLogin(postAuth("login/password", json("login" to login, "password" to secret), { s, _ ->
                    when (s) {
                        401 -> "The username, email, or password is incorrect."
                        429 -> "Too many attempts. Try again later."
                        503 -> "Authentication service is busy. Try again shortly."
                        else -> "Password sign-in failed."
                    }
                }))
            }
        })
        passkey?.addEventListener("click", { runSignIn { verifyPasskey(getPasskey() ?: throw DisplayError("No passkey was selected.")) } })
    }
    shellEl.append(card)
    shellEl.hidden = false
    invalidateNavigationLock()
    projectRendererRecovery()
    callBootGuard("markGateVisible")
    scheduleVersionPoll()
    if (find("passkey-login")?.hidden == false) conditionalPasskey(gate)
    return gate
}

internal suspend fun GateState.probe(
    useExistingSession: Boolean, notice: String = "", isError: Boolean = false, retryDelay: Int = 1_000,
    dropNoticeIfAuthenticated: Boolean = false, announceIfUnauthenticated: Boolean = false,
) {
    if (manifestCorrupted) {
        val diag = "Kodex shell manifest is invalid. Reload to continue."
        if (callBootGuard("recoverOnce", "corrupted-manifest", diag) != true) handleVersionOrReleaseConflict(diag)
        return
    }
    if (invitationResultUnconfirmed) return renderUnconfirmedInviteGate(joinLines(notice, "A previous registration attempt has an unconfirmed result. Check your current session and invitation status before retrying, or sign in with the username or email you chose."), true)
    val gen = beginFreshAuthProbe()
    view?.reloadOnly = false
    view?.cancelSessionRetry?.invoke()
    view?.conditional?.abort()
    if (isProductionManifest && !hasDeviceParam && deviceCode == null) {
        registerClientReleaseWithSw()
        if (!isRecoveryQueryPresent()) ensureSwRegistration()
    }
    if (useExistingSession && invitationToken == null) startHotSpeculation(gen)
    try {
        val s = fetchSessionProbe(true)
        if (gen != authGeneration) return
        checkQuestionIdentity(if (s.authenticated) s.identity else null)
        val exit = signInWaiter?.workspaceExit
        if (exit != null && (!s.authenticated || !sameExitSubject(exit, s.identity))) signInWaiter?.workspaceExit = null
        if (handleProbeConflict(s, s.authenticated)) return
        when {
            invitationToken != null -> showInvitation(gen, s)
            s.authenticated && useExistingSession -> issueHandoffAndAdmit(gen, s)
            s.authenticated && s.identity != null -> {
                cancelSpeculativeFonts()
                val roleNotice = workspaceRoleNotice(s.identity)
                val authNotice = if (dropNoticeIfAuthenticated) "A browser session is available." else notice.ifEmpty { "A browser session is available." }
                renderGate(s, roleNotice ?: authNotice, isError = if (roleNotice != null || dropNoticeIfAuthenticated) false else isError, roleNotice = roleNotice != null, retry = { probe(true) }, retryLabel = "Continue to Kodex", continuePending = true, keepQuestion = true)
            }
            else -> {
                cancelSpeculativeFonts()
                if (announceIfUnauthenticated) announceSessionChange()
                renderGate(s, joinLines(notice, s.diagnostic), isError = isError)
            }
        }
    } catch (e: Throwable) {
        if (gen != authGeneration) return
        cancelSpeculativeFonts()
        if (isConflictError(e)) return handleVersionOrReleaseConflict(joinLines(notice, e.message))
        if (invitationToken != null && isConfirmedNotApplied(e) && (e as DisplayError).errorCode == "INVALID_INVITATION") {
            clearInvitationState()
            return run { renderGate(null, joinLines(notice, e.message), isError = true, retry = { probe(true) }, retryLabel = "Open Kodex") }
        }
        val gate = renderGate(null, joinLines(notice, errMsg(e, "Could not reach the Kodex backend.")), isError = true, retry = { probe(useExistingSession, notice, isError, 1_000, dropNoticeIfAuthenticated, announceIfUnauthenticated) }, keepQuestion = e is TemporarySessionError)
        if (gate != null && e is TemporarySessionError) {
            requestUpdateCheck()
            gate.cancelSessionRetry = scheduleOnlineWake(retryDelay) {
                gate.cancelSessionRetry?.invoke()
                if (view === gate && gen == authGeneration) submitWith(gate, { probe(useExistingSession, notice, isError, min(retryDelay * 2, 15_000), dropNoticeIfAuthenticated, announceIfUnauthenticated) })
            }
        }
    }
}
