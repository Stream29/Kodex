package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.isValidProtocolVersion
import kotlin.js.*
import kotlin.math.min

private fun sessionJson(
    gen: Int, auth: Boolean = false, proto: String = "", tokenLabel: String? = null, id: SessionIdentity? = null,
    release: String? = null, httpStatus: Int = 0, transient: Boolean = false,
    relMismatch: Boolean = false, protoMismatch: Boolean = false, failure: String? = null,
): Json = json(
    "authenticated" to auth, "protocol" to proto, "tokenLabel" to tokenLabel,
    "backendInstanceId" to id?.backendInstanceId, "userId" to id?.userId, "username" to id?.username,
    "email" to id?.email, "displayName" to id?.displayName, "tenantId" to id?.tenantId, "tenantName" to id?.tenantName,
    "role" to id?.role, "generation" to gen, "release" to release, "httpStatus" to httpStatus,
    "transientUnavailable" to transient, "releaseMismatch" to relMismatch, "protocolMismatch" to protoMismatch, "failure" to failure,
)

private fun GateState.acquireSession(): Promise<Json> {
    val slot = pendingHandoff
    pendingHandoff = null
    if (slot != null && slot.documentId == documentId && slot.generation == authGeneration && (!isProductionManifest || slot.release == docRelease)) {
        checkQuestionIdentity(slot.identity)
        activeIdentity = slot.identity
        return Promise.resolve(sessionJson(slot.generation, true, slot.protocol, slot.tokenLabel, slot.identity, slot.release, slot.httpStatus))
    }
    val gen = advanceAuthGeneration()
    return jsPromise {
        try {
            val s = fetchSessionProbe(true)
            if (s.releaseMismatch || s.releaseState == "proof-failed" || s.protocolMismatch) {
                val isRel = s.releaseMismatch || s.releaseState == "proof-failed"
                if (gen == authGeneration) {
                    revokeSessionUi()
                    requestUpdateCheck(if (isRel) s.releaseMismatch || s.protocolMismatch else true)
                }
                return@jsPromise sessionJson(
                    gen, proto = s.protocol, release = s.release, httpStatus = s.httpStatus, relMismatch = isRel, protoMismatch = !isRel,
                    failure = if (isRel) (s.releaseDiagnostic ?: "A newer Kodex release is active on the server. Reload to continue.") else (s.protocolDiagnostic ?: "Cloud backend protocol is incompatible with this Web client."),
                )
            }
            if (gen == authGeneration) {
                if (updateCheck?.expired == true) cancelUpdateCheck()
                checkQuestionIdentity(if (s.authenticated) s.identity else null)
                activeIdentity = s.identity
                if (s.authenticated && appMounted && !pageHidden && !signingOut && expiryCover == null && !workspaceUpgradeRequired && rendererFailureReason == null) {
                    grantPasskeyRegistration()
                }
            }
            sessionJson(gen, s.authenticated, if (s.authenticated) s.protocol else "", if (s.authenticated) s.tokenLabel else null, s.identity, s.release, s.httpStatus)
        } catch (error: Throwable) {
            val d = error as? DisplayError
            val protoConflict = d?.protocolMismatch == true || d?.httpStatus == 426
            if (gen == authGeneration) when {
                protoConflict -> {
                    revokeSessionUi()
                    requestUpdateCheck(true)
                }
                error is TemporarySessionError -> requestUpdateCheck()
                else -> pendingQuestion = null
            }
            sessionJson(gen, httpStatus = d?.httpStatus ?: 0, transient = error is TemporarySessionError, protoMismatch = protoConflict, failure = d?.message ?: errorDiagnostic(error))
        }
    }
}

private fun GateState.invalidateWorkspaceIdentity(diagnostic: String) {
    signInWaiter?.workspaceExit = null
    withdrawRoleNotice()
    pendingQuestion = null
    if (signingOut || expiryCover != null) return
    view?.onSessionChanged?.let { return it(diagnostic) }
    val notify = workspaceBinding?.onSessionRevoked
    if (notify == null && activeIdentity == null && pendingHandoff == null) return
    advanceAuthGeneration()
    if (notify != null) try { revokeActiveWorkspace() } finally { notify(diagnostic, "identity-changed") } else invalidateHandoff()
}

internal fun GateState.clearBfCacheRetry() {
    cancelBfCacheRetry?.invoke()
    cancelBfCacheRetry = null
}

private fun GateState.recheckActiveWorkspaceAfterBfCache(retryDelay: Int = 1_000): Promise<Unit>? {
    val binding = workspaceBinding ?: return activeBfCacheRecheck
    if (activeBfCacheRecheck != null) return activeBfCacheRecheck
    clearBfCacheRetry()
    val gen = advanceAuthGeneration(true)
    fun current() = workspaceBinding === binding && gen == authGeneration
    fun retry(delay: Int) { if (current()) recheckActiveWorkspaceAfterBfCache(delay) }
    fun handleUpgrade(fallbackMsg: String) {
        revokePasskeyAndSlot()
        if (acceptWorkspaceUpgrade()) binding.onWorkspaceUpgrade?.invoke() else {
            showUpdateBanner(fallbackMsg)
            reconcileUpdate(true, true)
        }
        scheduleVersionPoll()
    }
    showBfCacheVeil("Checking Kodex session…")
    lateinit var run: Promise<Unit>
    run = jsPromise {
        try {
            val s = fetchSessionProbe(true)
            if (!current()) return@jsPromise
            val idChanged = s.authenticated && !sameIdentity(s.identity, activeIdentity)
            val conflict = s.releaseMismatch || s.releaseState == "proof-failed" || s.protocolMismatch
            if (!s.authenticated || idChanged) {
                val roleChanged = idChanged && !conflict && sameSubject(s.identity, activeIdentity)
                try { revokeActiveWorkspace() } finally {
                    binding.onSessionRevoked?.invoke(if (idChanged) "Account, role or backend changed." else s.diagnostic ?: "Session expired.", if (roleChanged) "role-changed" else if (idChanged) "identity-changed" else "unauthenticated")
                }
                return@jsPromise
            }
            hideBfCacheVeil()
            if (!current()) return@jsPromise
            if (!s.protocolMismatch && !workspaceUpgradeRequired && !pageHidden && !signingOut && expiryCover == null && rendererFailureReason == null) {
                grantPasskeyRegistration()
            }
            when {
                !conflict -> {
                    reconcileUpdate(wake = true)
                    triggerVersionPollRecheck()
                }
                !s.protocolMismatch -> {
                    showUpdateBanner(s.releaseDiagnostic ?: "A newer version of Kodex is available. Save or finish editing, then reload when ready.")
                    reconcileUpdate(s.releaseMismatch, true)
                    scheduleVersionPoll()
                }
                else -> handleUpgrade(s.protocolDiagnostic ?: "Cloud backend protocol changed. Save or finish editing, then reload when ready.")
            }
        } catch (e: Throwable) {
            if (!current()) return@jsPromise
            val text = errMsg(e, "Could not reach the Kodex backend.")
            if (e is TemporarySessionError) {
                requestUpdateCheck()
                cancelBfCacheRetry = scheduleOnlineWake(retryDelay) { retry(min(retryDelay * 2, 15_000)) }
                return@jsPromise showBfCacheVeil(text, true, true) { retry(1_000) }
            }
            pendingQuestion = null
            if (e is DisplayError && e.httpStatus == 426) {
                hideBfCacheVeil()
                if (current()) handleUpgrade(text)
                return@jsPromise
            }
            showBfCacheVeil(text, true, true) { retry(1_000) }
        } finally {
            if (activeBfCacheRecheck === run) {
                activeBfCacheRecheck = null
                if (pushAdmitted()) {
                    pushListener?.refresh?.invoke()
                    deliverQuestionTarget()
                }
            }
        }
    }
    activeBfCacheRecheck = run
    return run
}

private fun GateState.handlePageHide() {
    pageHidden = true
    withdrawRoleNotice()
    cancelVersionPoll()
    cancelUpdateCheck()
    pageActivationGeneration++
    deferredSaveFailure?.confirmed = false
    if (bannerSaveNotice?.confirmed == true) bannerSaveNotice?.confirmed = false
    bannerSaveNotice?.let(::showSaveNotice)
    invalidateNavigationLock()
    advanceAuthGeneration(true)
    cancelSpeculativeFonts()
    view?.cancelSessionRetry?.invoke()
    view?.conditional?.abort()
    view?.clearTransientInputs?.invoke()
    clearBfCacheRetry()
    activeBfCacheRecheck = null
    if (workspaceActive && expiryCover == null) showBfCacheVeil("Checking Kodex session…")
}

private fun GateState.handlePageShow(event: JsEvent) {
    if (!event.persisted) return
    pageActivationGeneration++
    invalidateWorkspaceSave()
    pageHidden = false
    requestFrame()
    if (expiryCover != null) return
    if (workspaceActive) return run { recheckActiveWorkspaceAfterBfCache(1_000) }
    if (rendererFailureReason != null && (shell == null || shell.hidden == true)) return projectRendererRecovery()
    if (invitationResultUnconfirmed) {
        val cur = view
        if (cur == null || cur.busy || cur.card.querySelector("#auth-retry") == null || cur.card.querySelector("#invite-registration") != null) {
            renderUnconfirmedInviteGate("The registration request was interrupted before a result was confirmed. Check your current session and invitation status before retrying, or sign in with the username or email you chose.")
        }
        return
    }
    if (handedOffToKotlin) {
        if (signInWaiter != null) launchAsync { probe(false) } else {
            kotlinResumeHook?.invoke()
            reconcileUpdate(wake = true)
            triggerVersionPollRecheck()
        }
        return
    }
    launchAsync { probe(!continueGatePending) }
}

private fun GateState.transitionWorkspace(nextBinding: WorkspaceBinding?) {
    val nextActive = nextBinding != null
    val wasActive = workspaceActive
    if (nextActive) commitNonWorkspaceUi()
    if (wasActive && !nextActive) pendingQuestion = null
    if (bannerSaveNotice != null) hideUpdateBanner()
    workspaceOwnerGeneration++
    provenUpdateTarget = null
    revokeWorkspaceFrame()
    frameOwner = nextActive && rendererFailureReason == null && moduleFailure == null
    invalidateWorkspaceSave()
    val task = updateCheck
    if (!wasActive && nextActive && task != null && !task.paused && !task.expired && (task.phase == "probing" || task.phase == "preparing")) task.owner = workspaceOwnerGeneration
    else {
        cancelUpdateCheck(nextActive)
        invalidateNavigationLock()
    }
    workspaceBinding = nextBinding
    requestFrame()
    if (!nextActive) {
        clearWorkspaceFlags()
        signingOut = false
        if (expiryCover == null) hideBfCacheVeil()
        if (rendererFailureReason != null) recoverySaveState = "no-workspace"
    }
    projectRendererRecovery()
    scheduleVersionPoll()
    if (nextActive) wakePendingUpdate()
}

private fun GateState.bindWorkspace(rawHooks: Any?): () -> Unit {
    val hooks = if (isPlainObject(rawHooks)) rawHooks else null
    fun fn(name: String): Any? = if (hooks != null && hasFn(hooks, name)) JsReflect.get(hooks, name) else null
    val binding = WorkspaceBinding(
        onSessionRevoked = fn("onSessionRevoked")?.let { f -> { d, k -> JsReflect.apply(f, hooks, arrayOf(d, k)) } },
        onWorkspaceUpgrade = fn("onWorkspaceUpgrade")?.let { f -> { JsReflect.apply(f, hooks, emptyArray()) } },
        queryReloadSafety = fn("queryReloadSafety")?.let { f -> { JsReflect.apply(f, hooks, emptyArray()) } },
        flushPersistence = fn("flushPersistence")?.let { f -> { i, c -> Promise.resolve(JsReflect.apply(f, hooks, arrayOf(i, c))) } },
    )
    transitionWorkspace(binding)
    return { if (workspaceBinding === binding) transitionWorkspace(null) }
}

private fun GateState.registerRuntime(protocol: Any?) {
    ensureRendererFailureListener()
    if (!isProductionManifest && jsTypeOf(protocol) == "string") {
        val t = protocol.unsafeCast<String>().trim()
        if (isValidProtocolVersion(t) && (developmentProtocol == null || developmentProtocol == t)) {
            developmentProtocol = t
            wakePendingUpdate()
        }
    }
    appAwaitingReady = true
    if (authAdmitted && startupWasms.values.none { it.loaded > 0 }) callBootGuard("showLoading", "Initializing renderer…")
}

private fun GateState.beginSignOutTeardown(clearQuestion: Boolean) {
    if (clearQuestion) pendingQuestion = null
    signingOut = true
    revokeWorkspaceFrame(true)
    clearPendingNavigationAndUpdate(keepUpdateIntent = true)
    revokePasskeyAndSlot()
}

private fun GateState.signOutDiagnostic(): Promise<String?> = jsPromise {
    try {
        if (!browserAuthenticated && !workspaceActive) throw DisplayError("Browser sign-out is unavailable.")
        val expected = activeIdentity
        beginSignOutTeardown(clearQuestion = false)
        try {
            val latest = fetchSessionProbe(true)
            if (!latest.authenticated || !sameIdentity(expected, latest.identity)) {
                throw DisplayError("Browser session changed. The new account was not signed out.")
            }
            logoutRequest()
        } finally {
            if (!workspaceActive) signingOut = false
        }
        null
    } catch (e: Throwable) {
        if (e is DisplayError) e.message.orEmpty() else errorDiagnostic(e)
    }
}

private fun GateState.waitForSignIn(reason: Any?, isError: Any?, clearNotice: Any?, announce: Any?, exit: Any?): Promise<Unit> {
    signInWaiter?.let { return it.promise }
    clearPendingNavigationAndUpdate()
    lateinit var resolveWaiter: (Unit) -> Unit
    val promise = Promise<Unit> { resolve, _ -> resolveWaiter = resolve }
    signInWaiter = SignInWaiter(resolveWaiter, promise, parseWorkspaceExit(exit))
    clearWorkspaceFlags()
    signingOut = false
    renderGate(null, "Checking Kodex session…", retry = null, keepQuestion = true)
    if (expiryCover != null) releaseExpiryCover() else hideBfCacheVeil(false)
    val reasonStr = if (jsTypeOf(reason) == "string") reason.unsafeCast<String>() else ""
    launchAsync { probe(false, reasonStr, if (isError == null) reasonStr.isNotEmpty() else isError == true, 1_000, clearNotice == true, announce == true) }
    return promise
}

private fun GateState.publishKodexBrowserAuth() {
    JsReflect.set(
        jsGlobal,
        "kodexBrowserAuth",
        JsObject.freeze(
            json(
                "baseUrl" to baseUrl,
                "fetchStartupAsset" to { r: Any, o: Any? -> fetchStartupAsset(r, o) },
                "loadMermaidEngine" to { loadMermaidEngine() },
                "fetchFontBytes" to { u: String, eb: Int, sb: Boolean, cr: Boolean, sig: JsAbortSignal?, cb: ((Int) -> Unit)? -> fetchFontBytes(u, eb, sb, cr, sig, cb) },
                "resolveAssetMeta" to { p: String -> resolveAssetMeta(p) },
                "takeSpeculativeStartupFontsState" to { takeSpeculativeStartupFontsState() },
                "submitStartupFontBuffer" to { p: String, b: Any? -> submitStartupFontBuffer(p, b) },
                "onFontLoadFailed" to { onFontLoadFailed() },
                "repairAsset" to { p: String -> repairAsset(p) },
                "diagnosticText" to { t: String -> diagnosticText(t) },
                "registerRuntime" to { p: Any? -> registerRuntime(p) },
                "registerAppMount" to { m: Any? -> registerAppMount(m) },
                "reportModuleFailure" to { e: Any? -> reportModuleFailure(e) },
                "acquireSession" to { acquireSession() },
                "isCurrentGeneration" to { g: Int -> g == authGeneration },
                "isRendererUnrecoverable" to { rendererFailureReason != null },
                "bindWorkspace" to { h: Any? -> bindWorkspace(h) },
                "onSignOutStarted" to { beginSignOutTeardown(clearQuestion = true) },
                "onSessionRevoked" to { interrupted: Any?, msg: Any? ->
                    val m = if (jsTypeOf(msg) == "string") msg.unsafeCast<String>() else null
                    if (workspaceActive) revokeActiveWorkspace(m) else {
                        if (expiryCover != null && !m.isNullOrEmpty()) showBfCacheVeil(m)
                        revokeSessionUi(interrupted == true)
                    }
                },
                "captureWorkspaceExit" to { captureWorkspaceExit() },
                "commitNonWorkspaceUi" to { commitNonWorkspaceUi() },
                "signOutDiagnostic" to { signOutDiagnostic() },
                "waitForSignIn" to { r: Any?, e: Any?, c: Any?, a: Any?, x: Any? -> waitForSignIn(r, e, c, a, x) },
                "registerWorkspaceFrame" to { s: (((Boolean) -> Unit)?) -> Unit -> registerWorkspaceFrame(s) },
                "registerQuestionWindowAction" to { read: () -> String ->
                    kotlinQuestionWindowAction = read
                    { if (kotlinQuestionWindowAction === read) kotlinQuestionWindowAction = null }
                },
                "watchBrowserPush" to { open: (Json, () -> Boolean, () -> Boolean) -> Unit, refresh: () -> Unit -> watchBrowserPush(open, refresh) },
                "inspectBrowserPush" to { k: String, f: String? -> inspectBrowserPush(k, f) },
                "subscribeBrowserPush" to { k: String -> subscribeBrowserPush(k) },
                "pushAdmitted" to { pushAdmitted() },
                "subscribeResume" to { onResume: () -> Unit ->
                    kotlinResumeHook = onResume
                    { if (kotlinResumeHook === onResume) kotlinResumeHook = null }
                },
                "requestUpdateCheck" to { c: Any? -> requestUpdateCheck(c == true) },
                "acceptWorkspaceUpgrade" to { acceptWorkspaceUpgrade() },
                "reloadForUpdateNow" to { manualReloadBypassingStaleShell() },
            ),
        ),
    )
}

public actual fun main() {
    val s = GateState()
    callBootGuard("markGateReady")
    s.initStartupWasms()
    s.ensureRendererFailureListener()
    s.installCanvasObservation()
    s.setupSwMessageListeners()
    getById("update-banner-reload")?.addEventListener("click", { s.manualReloadBypassingStaleShell() })
    getById("renderer-recovery-reload")?.addEventListener("click", { s.handleRecoveryAction("reload") })
    getById("renderer-recovery-retry-save")?.addEventListener("click", { launchAsync { s.retryWorkspaceSave(null) } })
    getById("update-banner-retry-save")?.addEventListener("click", { s.bannerSaveNotice?.let { launchAsync { s.retryWorkspaceSave(it) } } })
    getById("renderer-recovery-reload-anyway")?.addEventListener("click", { s.handleRecoveryAction("reload-anyway") })
    ignoreErrors {
        JsBroadcastChannel("kodex-auth:${s.encodedScopeKey}").also { ch ->
            ch.onmessage = { s.invalidateWorkspaceIdentity("Browser session changed in another tab.") }
            s.authChannel = ch
        }
    }
    addGlobalListener("pagehide") { s.handlePageHide() }
    addGlobalListener("authRevocation") { s.invalidateWorkspaceIdentity("Session revoked.") }
    addGlobalListener("pageshow") { s.handlePageShow(it) }
    addGlobalListener("offline") {
        s.cancelVersionPoll()
        s.cancelUpdateCheck(true)
    }
    addGlobalListener("online") {
        s.reconcileUpdate(wake = true)
        s.triggerVersionPollRecheck()
    }
    if (hasFn(document, "addEventListener")) {
        document.addEventListener("visibilitychange", {
            if (document.visibilityState == "visible") {
                if (!s.pageHidden && !s.signingOut && s.expiryCover == null) {
                    if (s.workspaceActive) s.recheckActiveWorkspaceAfterBfCache() else s.triggerVersionPollRecheck()
                }
                if (s.pushAdmitted()) s.pushListener?.refresh?.invoke()
                s.requestFrame()
                s.reconcileUpdate(wake = true)
            } else {
                s.captureHiddenFrame()
                s.cancelVersionPoll()
                s.cancelUpdateCheck(true)
                if (!s.navDispatched && s.activeReloadLock != null && !s.isRecoveryCardAllowed()) s.invalidateNavigationLock(false)
            }
        })
    }
    s.publishKodexBrowserAuth()
    callBootGuard("showLoading", "Checking Kodex session…")
    launchAsync { s.probe(true) }
}
