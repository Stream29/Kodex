package io.github.stream29.kodex.app.web.gate

import kotlin.js.*

internal fun GateState.isRecoveryCardAllowed(): Boolean =
    rendererFailureReason != null && recoveryCard != null && expiryCover == null && (veil == null || veil.hidden == true) && (shell == null || shell.hidden == true) && view == null

internal fun GateState.isCanvasEventOwnedByApp(event: JsEvent): Boolean {
    val appEl = app ?: return false
    val path = if (hasFn(event, "composedPath")) event.composedPath().toList() else listOfNotNull(event.target)
    val origin = path.firstOrNull() ?: return false
    if ((optStr(origin, "tagName") ?: "").uppercase() != "CANVAS") return false
    fun owned(n: Any?) = n != null && (n === appEl || (hasFn(appEl, "contains") && callMethod(appEl, "contains", n) == true))
    return owned(origin) || path.any { it === appEl || owned(if (it != null && jsTypeOf(it) == "object") JsReflect.get(it, "host") else null) }
}

internal fun GateState.setAppInertForRecovery(shouldBeInert: Boolean) {
    val appEl = app ?: return
    val target = if (shouldBeInert) {
        if (appPreviousInert == null) appPreviousInert = (hasFn(appEl, "hasAttribute") && callMethod(appEl, "hasAttribute", "inert") == true) || appEl.inert == true
        true
    } else (appPreviousInert ?: return).also { appPreviousInert = null }
    if (target) { if (hasFn(appEl, "setAttribute")) callMethod(appEl, "setAttribute", "inert", "") } else if (hasFn(appEl, "removeAttribute")) callMethod(appEl, "removeAttribute", "inert")
    appEl.inert = target
}

internal fun GateState.updateRecoveryCardControls() {
    updateBannerControls()
    if (recoveryCard == null) return
    val locked = activeReloadLock != null
    val unconfirmed = recoverySaveState == "unconfirmed"
    withDom(getById("renderer-recovery-status")) { status ->
        val (role, text) = when (recoverySaveState) {
            "saving" -> "status" to "Saving drafts…"
            "saved" -> "status" to "Save check complete. Reload to restore the display."
            "no-workspace" -> "status" to "No unsaved workspace drafts need to be saved."
            "unconfirmed" -> "alert" to "Drafts may not be saved. You can retry saving or reload anyway."
            else -> "status" to ""
        }
        if (hasFn(status, "setAttribute")) callMethod(status, "setAttribute", "role", role)
        status.textContent = text
    }
    getById("renderer-recovery-detail")?.textContent = if (rendererFailureReason == "context-unavailable") "WebGL graphics are unavailable in this browser session. Reload to try again." else "The browser graphics surface could not be restored. Reload this page to continue."
    for ((id, hidden) in listOf("renderer-recovery-reload" to unconfirmed, "renderer-recovery-retry-save" to !unconfirmed, "renderer-recovery-reload-anyway" to !unconfirmed)) {
        withDom(getById(id)) { it.hidden = hidden; it.disabled = locked }
    }
}

internal fun GateState.projectRendererRecovery() {
    val allowed = isRecoveryCardAllowed()
    setAppInertForRecovery(allowed || expiryCover != null)
    val card = recoveryCard ?: return
    updateRecoveryCardControls()
    if (allowed) {
        val wasHidden = card.hidden == true
        card.hidden = false
        if (wasHidden) withDom(getById("renderer-recovery-title")) { if (hasFn(it, "focus")) callMethod(it, "focus") }
    } else if (card.hidden != true) card.hidden = true
}

internal fun GateState.invalidateWorkspaceSave() {
    currentSave = null
    recoverySaveState = "idle"
    updateRecoveryCardControls()
}

internal fun GateState.advanceAuthGeneration(retainWorkspace: Boolean = false): Int {
    authGeneration++
    revokePasskeyAndSlot()
    revokeWorkspaceFrame(retainWorkspace)
    if (currentSave != null) {
        invalidateWorkspaceSave()
        if (rendererFailureReason != null && !navDispatched && activeReloadLock != null) invalidateNavigationLock()
    }
    return authGeneration
}

internal fun GateState.startWorkspaceSave(intent: String): CurrentSaveEntry {
    val existing = currentSave
    if (intent == "normal" && existing?.promise != null && existing.isCurrent()) return existing
    val doc = documentId
    val auth = authGeneration
    val act = pageActivationGeneration
    val owner = workspaceOwnerGeneration
    lateinit var entry: CurrentSaveEntry
    val isCurrent: () -> Boolean = { currentSave === entry && doc == documentId && auth == authGeneration && act == pageActivationGeneration && owner == workspaceOwnerGeneration && !pageHidden && workspaceActive }
    entry = CurrentSaveEntry(isCurrent).also { currentSave = it }
    val flushFn = workspaceBinding?.flushPersistence
    val rawPromise: Promise<WorkspaceFlushOutcome> = when {
        !workspaceActive -> {
            recoverySaveState = "no-workspace"
            projectRendererRecovery()
            Promise.resolve(WorkspaceFlushOutcome(true, "no-workspace", isCurrent = isCurrent))
        }
        flushFn == null -> {
            recoverySaveState = "unconfirmed"
            projectRendererRecovery()
            Promise.resolve(WorkspaceFlushOutcome(false, "persistence-unregistered", isCurrent = isCurrent))
        }
        else -> {
            recoverySaveState = "saving"
            projectRendererRecovery()
            tryOrNull { flushFn(intent, isCurrent) }?.then<WorkspaceFlushOutcome>(
                { res ->
                    val ok = optBool(res, "confirmed") == true
                    val mRaw: Any? = if (isPlainObject(res)) JsReflect.get(res, "matchesConfirmedSnapshot") else null
                    val matcher: (() -> Boolean)? = if (jsTypeOf(mRaw) == "function") ({ tryOrNull { JsReflect.apply(mRaw!!, null, emptyArray()) == true } == true }) else null
                    WorkspaceFlushOutcome(ok, optStr(res, "reason") ?: if (ok) "confirmed" else "unconfirmed", matcher, isCurrent = isCurrent)
                },
                { WorkspaceFlushOutcome(false, "flush-rejected", isCurrent = isCurrent) },
            ) ?: Promise.resolve(WorkspaceFlushOutcome(false, "flush-threw", isCurrent = isCurrent))
        }
    }
    entry.promise = rawPromise.then { o ->
        if (!isCurrent()) return@then WorkspaceFlushOutcome(false, "save-superseded", isCurrent = isCurrent)
        entry.promise = null
        if (rendererFailureReason != null) {
            recoverySaveState = if (o.confirmed) "saved" else "unconfirmed"
            projectRendererRecovery()
        }
        o
    }
    return entry
}

internal fun GateState.waitForWorkspaceSaveWithCap(intent: String = "normal", timeoutMs: Int = 3_000, signal: JsAbortSignal? = null): Promise<WorkspaceFlushOutcome> {
    val entry = startWorkspaceSave(intent)
    val savePromise = entry.promise ?: return Promise.resolve(WorkspaceFlushOutcome(false, "save-unavailable", isCurrent = entry.isCurrent))
    return Promise { resolve, _ ->
        var settled = false
        var timer: Int? = null
        lateinit var abortHandler: () -> Unit
        fun finish(o: WorkspaceFlushOutcome) {
            if (settled) return
            settled = true
            timer?.let(::clearTimeout)
            signal?.removeEventListener("abort", abortHandler)
            if (o.timedOut && entry.isCurrent() && rendererFailureReason != null) {
                recoverySaveState = "unconfirmed"
                projectRendererRecovery()
            }
            resolve(WorkspaceFlushOutcome(o.confirmed, o.reason, o.matchesConfirmedSnapshot, o.timedOut, entry.isCurrent))
        }
        abortHandler = { finish(WorkspaceFlushOutcome(false, "cancelled", isCurrent = entry.isCurrent)) }
        timer = setTimeout({ finish(WorkspaceFlushOutcome(false, "save-wait-timeout", timedOut = true, isCurrent = entry.isCurrent)) }, timeoutMs)
        signal?.addEventListener("abort", abortHandler, json("once" to true))
        savePromise.then({ finish(it) }, { finish(WorkspaceFlushOutcome(false, "save-failed", isCurrent = entry.isCurrent)) })
    }
}

internal fun GateState.bannerRetryAllowed(notice: SaveNotice): Boolean =
    notice === bannerSaveNotice && canRetryBannerSave() && updateBanner?.hidden == false && getById("update-banner-retry-save")?.hidden == false &&
        rendererFailureReason == null && view == null && (shell == null || shell.hidden == true) && (veil == null || veil.hidden == true) && !signingOut && !pageHidden && document.visibilityState == "visible"

internal suspend fun GateState.retryWorkspaceSave(notice: SaveNotice?) {
    if (activeReloadLock != null || signingOut || pageHidden || !workspaceActive) return
    if (notice != null) {
        if (!bannerRetryAllowed(notice)) return
        cancelUpdateCheck(true)
        if (activeReloadLock != null || !bannerRetryAllowed(notice)) return
    } else if (!isRecoveryCardAllowed() || recoveryCard?.hidden != false || recoverySaveState != "unconfirmed") return
    val lockId = acquireReloadLock()
    try {
        val o = waitForWorkspaceSaveWithCap("retry-save").await()
        if (notice != null && activeReloadLock == lockId && o.isCurrent() && bannerRetryAllowed(notice)) {
            notice.confirmed = o.confirmed
            showSaveNotice(notice)
        }
    } finally {
        if (activeReloadLock == lockId) {
            activeReloadLock = null
            updateRecoveryCardControls()
            scheduleVersionPoll()
        }
    }
}

internal fun GateState.handleRecoveryAction(mode: String) {
    if (rendererFailureReason == null || activeReloadLock != null || !isRecoveryCardAllowed()) return
    val lockId = acquireReloadLock()
    val docId = documentId
    val authGen = authGeneration
    val ownerGen = workspaceOwnerGeneration
    val actGen = pageActivationGeneration
    fun stillValid() = docId == documentId && authGen == authGeneration && ownerGen == workspaceOwnerGeneration && actGen == pageActivationGeneration && lockId == navLockEpoch && activeReloadLock == lockId && isRecoveryCardAllowed()
    if (mode == "reload-anyway" || !workspaceActive) {
        if (stillValid()) dispatchCommittedNavigation(lockId, { location.reload() })
        return
    }
    waitForWorkspaceSaveWithCap("verify").then { o ->
        if (!stillValid() || !o.isCurrent()) return@then Unit
        if (o.confirmed) return@then run { dispatchCommittedNavigation(lockId, { location.reload() }) }
        recoverySaveState = "unconfirmed"
        activeReloadLock = null
        projectRendererRecovery()
    }
}

internal fun GateState.recordRendererFailure(rawReason: Any?): Boolean {
    if (rendererFailureReason != null) return false
    rendererFailureReason = (if (jsTypeOf(rawReason) == "string") rawReason.unsafeCast<String>() else null)?.takeIf { it in ALLOWED_RENDERER_FAILURE_REASONS } ?: "renderer-failed"
    pendingQuestion = null
    revokeWorkspaceFrame()
    clearPendingNavigationAndUpdate()
    invalidateHandoff()
    cancelSpeculativeFonts()
    if (workspaceActive && expiryCover == null) waitForWorkspaceSaveWithCap("normal") else recoverySaveState = "no-workspace"
    releaseExpiryCoverIfRendererFailed()
    projectRendererRecovery()
    return true
}

internal fun GateState.ensureRendererFailureListener() {
    val appEl = app ?: return
    if (rendererFailureListenerInstalled || !hasFn(appEl, "addEventListener")) return
    rendererFailureListenerInstalled = true
    callMethod(appEl, "addEventListener", "compose-web-renderer-failed", { event: JsEvent ->
        val detail: Any? = event.detail
        if (isCanvasEventOwnedByApp(event)) recordRendererFailure(if (detail != null && jsTypeOf(detail) == "object") JsReflect.get(detail, "reason") else null)
    })
}

internal fun GateState.isMainCanvas(canvas: JsCanvasElement?): Boolean {
    val appEl = app ?: return false
    if (canvas == null || !canvas.isConnected) return false
    val root = canvas.getRootNode() ?: return false
    val host = JsReflect.get(root, "host") ?: return false
    return host.parentElement?.parentElement === appEl && host.shadowRoot === root && hasFn(root, "querySelector") && callMethod(root, "querySelector", "canvas") === canvas
}

internal fun dropShot(t: SurfaceState) {
    val shot = t.shot ?: return
    t.shot = null
    shot.remove()
    shot.width = 0
    shot.height = 0
}

internal fun GateState.maskCanvas(t: SurfaceState?) {
    if (t == null || frameHost == null || t.opacity != null) return
    t.opacity = optStr(t.canvas.style, "opacity") ?: ""
    JsReflect.set(t.canvas.style, "opacity", "0")
}

internal fun revealCanvas(t: SurfaceState) {
    val saved = t.opacity ?: return
    JsReflect.set(t.canvas.style, "opacity", saved)
    t.opacity = null
}

internal fun GateState.cancelFrame(t: SurfaceState) {
    t.capturable = false
    val p = t.pending ?: return
    t.pending = null
    p.waiting = false
    p.wakeQueued = false
    p.layoutListener = null
    p.raf?.let(::cancelAnimationFrame)
    p.raf = null
    p.resize?.let { p.resize = null; it.disconnect() }
    p.unsubscribeLayout?.let { p.unsubscribeLayout = null; ignoreErrors { it() } }
    if (p.installed) {
        p.installed = false
        setFrameCallback(p.host, null)
    }
}

internal fun GateState.revokeWorkspaceFrame(retainWorkspace: Boolean = false) {
    if (!retainWorkspace) {
        if (workspaceActive || frameOwner) maskCanvas(surface)
        frameOwner = false
    }
    val t = surface ?: return
    cancelFrame(t)
    dropShot(t)
    requestFrame()
}

internal fun GateState.setFrameCallback(host: (((Boolean) -> Unit)?) -> Unit, cb: ((Boolean) -> Unit)?) {
    try { host(cb) } catch (e: Throwable) {
        console.warn("Workspace frame observer unavailable", e)
        if (frameHost === host) unregisterFrameHost(host)
    }
}

internal fun GateState.unregisterFrameHost(host: (((Boolean) -> Unit)?) -> Unit) {
    if (frameHost !== host) return
    frameHost = null
    val t = surface ?: return
    cancelFrame(t)
    dropShot(t)
    revealCanvas(t)
}

internal fun GateState.registerWorkspaceFrame(setter: (((Boolean) -> Unit)?) -> Unit): () -> Unit {
    frameHost?.let(::unregisterFrameHost)
    frameHost = setter
    if (surface?.awaitingReattach == true) maskCanvas(surface)
    requestFrame()
    return { unregisterFrameHost(setter) }
}

internal fun GateState.drawable(t: SurfaceState): Boolean =
    appMounted && app?.hidden != true && view == null && !pageHidden && moduleFailure == null && rendererFailureReason == null && !t.awaitingReattach && isMainCanvas(t.canvas) && callMethod(t.gl, "isContextLost") != true

internal fun GateState.hasAppBox(): Boolean {
    val appEl = app ?: return false
    if (((appEl.clientWidth as? Number)?.toInt() ?: 0) > 0 && ((appEl.clientHeight as? Number)?.toInt() ?: 0) > 0) return true
    val rect = if (hasFn(appEl, "getBoundingClientRect")) callMethod(appEl, "getBoundingClientRect") else null
    return rect != null && ((rect.width as? Number)?.toDouble() ?: 0.0) > 0.0 && ((rect.height as? Number)?.toDouble() ?: 0.0) > 0.0
}

private fun matchesLayout(c: JsCanvasElement): Boolean =
    hasOwn(c, "__kodexMatchesAttachedLayout") && hasFn(c, "__kodexMatchesAttachedLayout") && tryOrNull { callMethod(c, "__kodexMatchesAttachedLayout") == true } == true

private fun subscribeLayoutChanged(c: JsCanvasElement, listener: () -> Unit): (() -> Unit)? {
    if (!hasOwn(c, "__kodexSubscribeLayoutChanged") || !hasFn(c, "__kodexSubscribeLayoutChanged")) return null
    val unsub = tryOrNull { callMethod(c, "__kodexSubscribeLayoutChanged", listener) }
    return if (jsTypeOf(unsub) == "function") {
        {
            try { JsReflect.apply(unsub, null, emptyArray()) } catch (_: Throwable) {}
        }
    } else null
}

internal fun GateState.requestFrame() {
    val target = surface ?: return
    val host = frameHost ?: return
    if (target.pending != null || pageHidden || rendererFailureReason != null || moduleFailure != null || (target.opacity == null && (!frameOwner || signingOut || target.capturable))) return
    val pending = PendingFrameEntry(host).also { target.pending = it }
    val auth = authGeneration
    val owner = workspaceOwnerGeneration
    val activation = pageActivationGeneration
    val attach = target.attachGeneration
    fun current() = target === surface && target.pending === pending && pending.host === frameHost && auth == authGeneration && owner == workspaceOwnerGeneration && activation == pageActivationGeneration && attach == target.attachGeneration
    fun visible() = document.visibilityState == "visible" && drawable(target)
    fun scheduleLayoutWake() {
        if (!current() || !pending.waiting || pending.wakeQueued) return
        pending.wakeQueued = true
        queueMicrotask {
            pending.wakeQueued = false
            if (!current() || !pending.waiting) return@queueMicrotask
            if (!visible() || pending.expectedWorkspace != workspaceActive) return@queueMicrotask cancelFrame(target)
            if (pending.raf != null || !matchesLayout(target.canvas)) return@queueMicrotask
            cancelFrame(target)
            requestFrame()
        }
    }
    fun armLayoutWait(isWorkspace: Boolean) {
        pending.waiting = true
        pending.expectedWorkspace = isWorkspace
        if (pending.unsubscribeLayout == null) {
            lateinit var onChanged: () -> Unit
            onChanged = { if (pending.layoutListener === onChanged) scheduleLayoutWake() }
            pending.layoutListener = onChanged
            val unsub = subscribeLayoutChanged(target.canvas, onChanged)
            if (!current()) {
                if (pending.layoutListener === onChanged) pending.layoutListener = null
                if (unsub != null) ignoreErrors { unsub() }
                return
            }
            if (unsub != null) pending.unsubscribeLayout = unsub else if (pending.layoutListener === onChanged) pending.layoutListener = null
        }
        pending.resize?.let {
            pending.resize = null
            it.disconnect()
        }
        val appEl = app
        if (appEl != null && jsTypeOf(JsReflect.get(jsGlobal, "ResizeObserver")) == "function") {
            lateinit var obs: JsResizeObserver
            obs = JsResizeObserver { if (pending.resize === obs) scheduleLayoutWake() }
            pending.resize = obs
            try { obs.observe(appEl) } catch (_: Throwable) {
                obs.disconnect()
                if (pending.resize === obs) pending.resize = null
            }
        }
    }
    queueMicrotask {
        if (!current()) return@queueMicrotask
        if (!visible()) return@queueMicrotask cancelFrame(target)
        pending.installed = true
        setFrameCallback(pending.host) { isWorkspace ->
            if (!current() || pending.raf != null || isWorkspace != workspaceActive || (pending.waiting && !matchesLayout(target.canvas))) return@setFrameCallback
            val canvas = target.canvas
            val w = canvas.width
            val h = canvas.height
            var backingChanged = false
            fun confirm(retry: Boolean) {
                if (!current()) return
                pending.raf = null
                if (!visible() || isWorkspace != workspaceActive) return cancelFrame(target)
                val sameBacking = !backingChanged && w > 0 && h > 0 && w == canvas.width && h == canvas.height
                if (!sameBacking) backingChanged = true
                val matched = matchesLayout(canvas)
                if (sameBacking && matched) {
                    dropShot(target)
                    revealCanvas(target)
                    cancelFrame(target)
                    target.capturable = target === surface && frameHost === pending.host && auth == authGeneration && owner == workspaceOwnerGeneration && activation == pageActivationGeneration && attach == target.attachGeneration && isWorkspace && workspaceActive && frameOwner && !signingOut && rendererFailureReason == null && moduleFailure == null && !pageHidden && !target.awaitingReattach
                    return
                }
                if (retry && hasAppBox()) return run { pending.raf = requestAnimationFrame { confirm(false) } }
                if (matched) {
                    cancelFrame(target)
                    return requestFrame()
                }
                if (sameBacking) {
                    revealCanvas(target)
                    if (!isWorkspace) return cancelFrame(target)
                }
                armLayoutWait(isWorkspace)
            }
            pending.raf = requestAnimationFrame { confirm(true) }
        }
    }
}

internal fun GateState.captureHiddenFrame() {
    val target = surface ?: return
    val capture = target.capturable && frameOwner && workspaceActive && !signingOut && target.shot == null && document.visibilityState == "hidden" && (veil == null || veil.hidden == true) && (shell == null || shell.hidden == true) && drawable(target) && target.canvas.width > 0 && target.canvas.height > 0 && matchesLayout(target.canvas)
    cancelFrame(target)
    val appEl = app
    if (!capture || appEl == null || target !== surface || !frameOwner || !workspaceActive || signingOut || pageHidden) return
    try {
        val shot = document.createElement("canvas").unsafeCast<JsCanvasElement>().also { target.shot = it }
        shot.id = "kodex-frame-snapshot"
        shot.setAttribute("aria-hidden", "true")
        shot.width = target.canvas.width
        shot.height = target.canvas.height
        val ctx = shot.getContext("2d")
        callMethod(ctx, "drawImage", target.canvas, 0, 0)
        if ((hasFn(ctx, "isContextLost") && callMethod(ctx, "isContextLost") == true) || callMethod(target.gl, "isContextLost") == true) return dropShot(target)
        appEl.prepend(shot)
    } catch (e: Throwable) {
        dropShot(target)
        console.warn("Workspace frame copy unavailable", e)
    }
}

internal fun GateState.detachSurface() {
    val t = surface ?: return
    surface = null
    t.attachGeneration = ++surfaceAttachGeneration
    t.canvas.removeEventListener("webglcontextlost", t.invalidate)
    t.canvas.removeEventListener("webglcontextrestored", t.invalidate)
    cancelFrame(t)
    dropShot(t)
    revealCanvas(t)
}

internal fun GateState.markSurfaceInvalid(t: SurfaceState) {
    t.attachGeneration = ++surfaceAttachGeneration
    t.awaitingReattach = true
    cancelFrame(t)
    maskCanvas(t)
}

internal fun GateState.attachSurface(canvas: JsCanvasElement, gl: dynamic) {
    surface?.let { if (it.canvas !== canvas || it.gl !== gl) detachSurface() }
    if (callMethod(gl, "isContextLost") == true) return surface?.let(::markSurfaceInvalid) ?: Unit
    if (optBool(if (hasFn(gl, "getContextAttributes")) callMethod(gl, "getContextAttributes") else null, "preserveDrawingBuffer") != true) {
        detachSurface()
        return console.warn("Workspace drawing buffer not preserved")
    }
    val live = surface?.also { it.attachGeneration = ++surfaceAttachGeneration } ?: SurfaceState(canvas, gl, ++surfaceAttachGeneration).also { c ->
        c.invalidate = { markSurfaceInvalid(c) }
        surface = c
        canvas.addEventListener("webglcontextlost", c.invalidate)
        canvas.addEventListener("webglcontextrestored", c.invalidate)
    }
    cancelFrame(live)
    live.awaitingReattach = false
    requestFrame()
}

internal fun GateState.installCanvasObservation() {
    try {
        val ctor: Any? = JsReflect.get(jsGlobal, "HTMLCanvasElement")
        val proto: Any = (if (ctor != null) JsReflect.get(ctor, "prototype") else null) ?: return
        val orig = JsReflect.get(proto, "getContext")
        if (jsTypeOf(orig) != "function") return
        JsReflect.set(
            proto, "getContext",
            JsProxy(
                orig,
                json("apply" to { target: Any, thisArg: Any?, args: Array<dynamic> ->
                    val canvas = thisArg as? JsCanvasElement
                    if (args.size < 2 || args[0] != "webgl2" || args[1] == null || !isMainCanvas(canvas) || JsReflect.get(args[1], "majorVersion") != 2 || moduleFailure != null || rendererFailureReason != null) JsReflect.apply(target, thisArg, args)
                    else {
                        val gl = tryOrNull { JsReflect.apply(target, thisArg, Array<Any?>(args.size) { if (it == 1) JsObject.assign(json(), args[1], json("preserveDrawingBuffer" to true)) else args[it] }) } ?: JsReflect.apply(target, thisArg, args)
                        try {
                            if (gl != null) attachSurface(canvas!!, gl) else if (surface?.canvas === canvas) surface?.let(::markSurfaceInvalid) else detachSurface()
                        } catch (e: Throwable) {
                            detachSurface()
                            console.warn("Workspace surface unavailable", e)
                        }
                        gl
                    }
                }),
            ),
        )
    } catch (e: Throwable) {
        console.warn("Workspace canvas observation unavailable", e)
    }
}
