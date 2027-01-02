package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.*
import kotlin.js.*
import kotlin.math.min
import kotlin.random.Random

internal fun GateState.showUpdateBanner(message: String?, preserveExisting: Boolean = false, saveNotice: SaveNotice? = null) {
    val banner = updateBanner ?: return
    if (rendererFailureReason != null || signingOut || expiryCover != null || (veil != null && veil.hidden != true)) return
    val msgEl = getById("update-banner-message")
    if (preserveExisting && banner.hidden != true && !(msgEl?.textContent as? String)?.trim().isNullOrEmpty()) return
    bannerSaveNotice = saveNotice
    if (!message.isNullOrEmpty()) msgEl?.textContent = message
    banner.hidden = false
    updateBannerControls()
}

internal fun GateState.showSaveNotice(saveNotice: SaveNotice) {
    if (saveNotice.owner != workspaceOwnerGeneration || !workspaceActive) return showUpdateBanner(activeUpdateBannerMessage(), true)
    showUpdateBanner(
        when {
            saveNotice.confirmed && workspaceUpgradeRequired -> "Save check complete. This Kodex version is no longer accepted by the server; click Reload when ready."
            saveNotice.confirmed -> "Save check complete. Reload when ready."
            workspaceUpgradeRequired -> "This Kodex version is no longer accepted by the server. Drafts may not be saved; retry saving or copy unsaved content before reloading."
            else -> "Drafts may not be saved. Check your work before reloading."
        },
        saveNotice = saveNotice,
    )
}

internal fun GateState.canRetryBannerSave(): Boolean =
    bannerSaveNotice?.let { it.owner == workspaceOwnerGeneration && !it.confirmed } == true && workspaceActive && workspaceBinding?.flushPersistence != null

internal fun GateState.updateBannerControls() {
    withDom(getById("update-banner-retry-save")) {
        it.hidden = !canRetryBannerSave()
        it.disabled = activeReloadLock != null
    }
    getById("update-banner-reload")?.disabled = activeReloadLock != null
}

internal fun GateState.hideUpdateBanner() {
    bannerSaveNotice = null
    updateBanner?.hidden = true
    updateBannerControls()
}

private fun parsePrepareReceipt(raw: Any?): PrepareUpdateReceipt? =
    if (isPlainObject(raw)) PrepareUpdateReceipt(optStr(raw, "type"), optBool(raw, "committed"), optBool(raw, "pointerSafe"), optStr(raw, "serverRelease"), optStr(raw, "protocol")) else null

private suspend fun GateState.revalidateWithSw(worker: dynamic, timeoutMs: Int, signal: JsAbortSignal? = null): RevalidateReleaseReceipt? {
    val raw: Any? = postSwMessageWithReply(worker, json("type" to "revalidate-release", "currentRelease" to docRelease), timeoutMs, signal).await()
    return if (isPlainObject(raw)) RevalidateReleaseReceipt(optStr(raw, "type"), optBool(raw, "revoked"), optBool(raw, "pointerSafe"), optStr(raw, "serverRelease"), optStr(raw, "currentRelease"), optStr(raw, "reason")) else null
}

private suspend fun <T> withAbortTimeout(ms: Int, parent: JsAbortSignal? = null, onCreate: ((JsAbortController) -> Unit)? = null, block: suspend (JsAbortSignal) -> T): T {
    val ctrl = JsAbortController().also { onCreate?.invoke(it) }
    val abortParent: () -> Unit = { ctrl.abort() }
    parent?.addEventListener("abort", abortParent, json("once" to true))
    val timer = setTimeout({ ctrl.abort() }, ms)
    return try { block(ctrl.signal) } finally {
        clearTimeout(timer)
        parent?.removeEventListener("abort", abortParent)
    }
}

private fun GateState.clearNavFallbackTimer() {
    navFallbackTimer?.let(::clearTimeout)
    navFallbackTimer = null
}

internal fun GateState.wakePendingUpdate(wake: Boolean = true) {
    if (updateCheck?.paused == true || workspaceUpgradeRequired) reconcileUpdate(wake = wake)
}

internal fun GateState.acquireReloadLock(): Int {
    val lockId = ++navLockEpoch
    activeReloadLock = lockId
    updateRecoveryCardControls()
    return lockId
}

internal fun GateState.clearPendingNavigationAndUpdate(keepUpdateIntent: Boolean = false) {
    provenUpdateTarget = null
    cancelVersionPoll()
    cancelUpdateCheck(keepUpdateIntent)
    invalidateNavigationLock()
    hideUpdateBanner()
}

internal fun GateState.dispatchCommittedNavigation(lockId: Int, navigateFn: () -> Unit, transferTask: UpdateTask? = null): Boolean {
    if (activeReloadLock != lockId) return false
    clearNavFallbackTimer()
    if (transferTask != null) {
        if (transferTask.frozeInput) {
            navFrozeAppInert = true
            transferTask.frozeInput = false
        }
        if (transferTask.lock == lockId) transferTask.lock = null
    }
    navDispatched = true
    fun failNav() {
        if (activeReloadLock != lockId) return
        activeReloadLock = null
        navDispatched = false
        updateRecoveryCardControls()
        showUpdateBanner("Reload did not complete. Click Reload to try again.")
    }
    navFallbackTimer = setTimeout({
        navFallbackTimer = null
        failNav()
    }, 4_500)
    return try {
        navigateFn()
        true
    } catch (_: Throwable) {
        clearNavFallbackTimer()
        failNav()
        false
    }
}

internal fun GateState.invalidateNavigationLock(releaseCommittedInert: Boolean = true) {
    clearNavFallbackTimer()
    navDispatched = false
    if (releaseCommittedInert && navFrozeAppInert) {
        navFrozeAppInert = false
        app?.inert = false
    }
    navLockEpoch++
    activeReloadLock = null
    updateRecoveryCardControls()
}

internal fun GateState.manualReloadBypassingStaleShell(): Promise<Unit> {
    fun canManual() = expiryCover == null && !isRecoveryCardAllowed() && !signingOut && !pageHidden && document.visibilityState == "visible" && (veil == null || veil.hidden == true)
    if (activeReloadLock != null || !canManual()) return Promise.resolve(Unit)
    cancelVersionPoll()
    cancelUpdateCheck()
    if (activeReloadLock != null || !canManual()) return Promise.resolve(Unit)
    val myLock = acquireReloadLock()
    view?.conditional?.abort()
    if (!isControlledByOwnScope() || JsUrl(location.href.unsafeCast<String>()).search.isNotEmpty()) {
        dispatchCommittedNavigation(myLock, { location.reload() })
        return Promise.resolve(Unit)
    }
    val worker = readRawSwController()
    return jsPromise {
        var dispatched = false
        try {
            val safe = try {
                val r = revalidateWithSw(worker, 1_000)
                if (activeReloadLock != myLock || !canManual()) return@jsPromise
                readRawSwController() === worker && isRevalidatedPointerSafe(r, docRelease, isProductionManifest)
            } catch (_: Throwable) {
                if (activeReloadLock != myLock || !canManual()) return@jsPromise
                false
            }
            if (activeReloadLock != myLock || !canManual()) return@jsPromise
            dispatched = if (safe) dispatchCommittedNavigation(myLock, { location.reload() })
            else dispatchCommittedNavigation(myLock, { location.replace(JsUrl(location.href.unsafeCast<String>()).also { it.searchParams.set("kodex-recover", "1") }.href) })
        } finally {
            if (!dispatched && activeReloadLock == myLock) {
                activeReloadLock = null
                updateRecoveryCardControls()
                scheduleVersionPoll()
            }
        }
    }
}

internal fun GateState.gateHasUnsavedInput(): Boolean {
    val card: Any? = view?.card
    return card != null && queryElements(card, "input, textarea").any { (it?.value as? String)?.isNotEmpty() == true }
}

private fun GateState.baseInteractiveAllowed(): Boolean =
    !hasDeviceParam && deviceCode == null && !recoveryBootPending() && !manifestCorrupted && moduleFailure == null && expiryCover == null && rendererFailureReason == null && !pageHidden && !signingOut && document.visibilityState == "visible" && navigator?.onLine != false && (veil == null || veil.hidden == true)

internal fun GateState.probeAllowed(): Boolean = baseInteractiveAllowed() && registering == null && !invitationResultUnconfirmed
internal fun GateState.updateAllowed(): Boolean = probeAllowed() && view?.busy != true && view?.sendController == null && !gateHasUnsavedInput()
internal fun GateState.versionPollAllowed(): Boolean = isProductionManifest && !docProtocol.isNullOrEmpty() && baseInteractiveAllowed() && activeReloadLock == null
internal fun GateState.autoNavigateAllowed(): Boolean = updateAllowed() && (!workspaceActive || queryWorkspaceSafety().first)
internal fun GateState.updateTargetKey(protocol: String?, release: String?): String? = if (isProductionManifest && isHex64(release)) release else protocol?.takeIf { it.isNotEmpty() }
internal fun GateState.currentProvenTarget(): ProvenTarget? = provenUpdateTarget?.takeIf { it.documentId == documentId && it.owner == workspaceOwnerGeneration }.also { if (it == null) provenUpdateTarget = null }
internal fun GateState.activeUpdateBannerMessage(fallback: String = DEFAULT_UPDATE_BANNER_MESSAGE): String = if (workspaceUpgradeRequired) QUIESCED_UPDATE_BANNER_MESSAGE else fallback
internal fun GateState.isUpdateCheckActiveOrInCooldown(now: Double = Date.now()): Boolean = updateCheck?.let { (!it.paused && !it.expired) || (it.expired && it.expiredAt != null && (now - it.expiredAt!!) < 30_000.0) } == true
internal fun GateState.requestUpdateCheck(conflict: Boolean = false, wake: Boolean = false) = reconcileUpdate(conflict, wake)
internal fun GateState.currentProbeUpdate(task: UpdateTask): Boolean = updateCheck === task && activeReloadLock == task.lock && probeAllowed() && task.activation == pageActivationGeneration && task.owner == workspaceOwnerGeneration && sameIdentityOrBothNull(activeIdentity, task.identity)

internal fun GateState.queryWorkspaceSafety(): Pair<Boolean, Boolean> {
    if (!workspaceActive) return true to false
    val query = workspaceBinding?.queryReloadSafety ?: return false to false
    return tryOrNull {
        val res = query()
        val blocker = optStr(res, "blocker")
        if (isPlainObject(res) && optBool(res, "safe") == true && blocker == "none") true to false else false to (blocker == "save-failure")
    } ?: (false to false)
}

internal fun GateState.noteDeferredSaveFailureIfNeeded(protocol: String?, release: String?, autoEligible: Boolean, saveFailed: Boolean): Boolean {
    if (!workspaceActive || !autoEligible || !saveFailed) return false
    val key = updateTargetKey(protocol, release) ?: return false
    val cur = deferredSaveFailure
    if (cur == null || cur.targetKey != key || cur.owner != workspaceOwnerGeneration) deferredSaveFailure = SaveNotice(key, workspaceOwnerGeneration, false) else cur.confirmed = false
    return true
}

internal fun GateState.cancelVersionPoll() {
    versionPollEpoch++
    versionPollTimer?.let(::clearTimeout)
    versionPollTimer = null
    versionPollController?.abort()
    versionPollController = null
}

internal fun GateState.scheduleVersionPoll() {
    if (!versionPollAllowed()) return cancelVersionPoll()
    if (versionPollTimer != null || versionPollController != null) return
    val epoch = versionPollEpoch
    versionPollTimer = setTimeout({
        versionPollTimer = null
        if (epoch == versionPollEpoch) launchAsync { runVersionPollTick(false) }
    }, 45_000 + Random.nextInt(30_001))
}

internal fun GateState.triggerVersionPollRecheck() {
    if (!versionPollAllowed()) return cancelVersionPoll()
    cancelVersionPoll()
    launchAsync { runVersionPollTick(true) }
}

internal suspend fun GateState.runVersionPollTick(fromResume: Boolean) {
    if (!versionPollAllowed()) return cancelVersionPoll()
    val epoch = versionPollEpoch
    if (isUpdateCheckActiveOrInCooldown()) return scheduleVersionPoll()
    var activeCtrl: JsAbortController? = null
    val polled = tryOrNull {
        withAbortTimeout(5_000, onCreate = { activeCtrl = it; versionPollController = it }) { sig ->
            val resp = sameOriginGet(JsUrl("version.txt", scopeHref), "text/plain", sig).await()
            if (!sig.aborted && isDirectOk(resp)) parseVersionText(readBoundedText(resp, MAX_VERSION_TEXT_BYTES, "Version"))
            else {
                cancelBody(resp)
                null
            }
        }
    }
    if (versionPollController === activeCtrl) versionPollController = null
    if (epoch != versionPollEpoch || !versionPollAllowed()) return
    if (!isUpdateCheckActiveOrInCooldown() && polled != null) {
        val owned = currentProvenTarget()
        when {
            polled == docProtocol -> if (owned != null && !workspaceUpgradeRequired) provenUpdateTarget = null
            owned != null && owned.protocol == polled -> {
                val key = updateTargetKey(owned.protocol, owned.release)
                val (safe, saveFailed) = if (workspaceActive) queryWorkspaceSafety() else (true to false)
                val notedNew = noteDeferredSaveFailureIfNeeded(owned.protocol, owned.release, owned.autoEligible, saveFailed)
                val d = deferredSaveFailure
                if (notedNew || (key != null && d?.targetKey == key && d.owner == workspaceOwnerGeneration)) {
                    val cur = deferredSaveFailure
                    if (cur != null && cur.owner == workspaceOwnerGeneration && !cur.confirmed && (notedNew || bannerSaveNotice !== cur || updateBanner?.hidden != false || getById("update-banner-retry-save")?.hidden != false)) showSaveNotice(cur)
                } else if (owned.autoEligible && updateAllowed() && safe) {
                    provenUpdateTarget = null
                    reconcileUpdate(false, fromResume, true)
                }
            }
            owned != null -> if (compareCanonicalSemver(polled, owned.protocol) == 1 || autoNavigateAllowed()) {
                provenUpdateTarget = null
                reconcileUpdate(false, fromResume, true)
            }
            else -> reconcileUpdate(false, fromResume, true)
        }
    }
    if (epoch == versionPollEpoch && versionPollAllowed()) scheduleVersionPoll()
}

internal fun GateState.cancelUpdateCheck(keepIntent: Boolean = false) {
    val task = updateCheck ?: return
    updateCheck = if (keepIntent) UpdateTask(task.conflict, paused = true) else null
    task.timer?.let(::clearTimeout)
    task.timeout?.let(::clearTimeout)
    task.controller?.abort()
    if (task.frozeInput) {
        task.frozeInput = false
        if (!navFrozeAppInert) app?.inert = false
    }
    val lock = task.lock
    if (lock != null && activeReloadLock == lock) {
        task.lock = null
        invalidateNavigationLock(false)
    }
}

internal fun GateState.projectMandatoryUpdateBanner() {
    if (!workspaceUpgradeRequired) return
    val (_, saveFailed) = if (workspaceActive) queryWorkspaceSafety() else (true to false)
    val d = deferredSaveFailure
    if (d != null && d.owner == workspaceOwnerGeneration) {
        if (saveFailed) d.confirmed = false
        return showSaveNotice(d)
    }
    if (workspaceActive && saveFailed) {
        val ex = bannerSaveNotice
        return showSaveNotice(if (ex != null && ex.owner == workspaceOwnerGeneration && !ex.confirmed) ex else SaveNotice(null, workspaceOwnerGeneration, false))
    }
    showUpdateBanner(QUIESCED_UPDATE_BANNER_MESSAGE)
}

internal fun GateState.acceptWorkspaceUpgrade(): Boolean {
    if (!workspaceActive || expiryCover != null) return false
    pendingQuestion = null
    val newly = !workspaceUpgradeRequired
    workspaceUpgradeRequired = true
    projectMandatoryUpdateBanner()
    try { reconcileUpdate(true, newly) } catch (_: Throwable) { projectMandatoryUpdateBanner() }
    return true
}

internal fun GateState.reconcileUpdate(conflict: Boolean = false, wake: Boolean = false, fromVersionTick: Boolean = false) {
    val effectiveConflict = conflict || workspaceUpgradeRequired
    val prev = updateCheck
    if (rendererFailureReason != null || signingOut || expiryCover != null || (veil != null && veil.hidden != true)) {
        cancelVersionPoll()
        hideUpdateBanner()
        if (effectiveConflict) {
            if (prev != null) prev.conflict = true else if (workspaceUpgradeRequired) updateCheck = UpdateTask(true, paused = true)
        }
        return
    }
    if (pageHidden || document.visibilityState != "visible" || navigator?.onLine == false || registering != null || recoveryBootPending() || activeReloadLock != null) {
        if (prev != null) prev.conflict = prev.conflict || effectiveConflict
        else if (workspaceUpgradeRequired || (!pageHidden && !hasDeviceParam && deviceCode == null)) updateCheck = UpdateTask(effectiveConflict, paused = true)
        return
    }
    if (fromVersionTick && isUpdateCheckActiveOrInCooldown()) return
    val stronger = effectiveConflict && prev?.conflict != true
    if (prev != null) prev.conflict = prev.conflict || effectiveConflict
    val now = Date.now()
    val expAt = prev?.expiredAt
    val blocked = !probeAllowed() || (docProtocol ?: developmentProtocol) == null
    if (blocked || (prev?.expired == true && !wake && !stronger && !(expAt != null && (now - expAt) >= 30_000.0))) {
        if (blocked && !hasDeviceParam && deviceCode == null && prev == null && (effectiveConflict || view?.busy == true || gateHasUnsavedInput())) updateCheck = UpdateTask(effectiveConflict, paused = true)
        if (workspaceUpgradeRequired) projectMandatoryUpdateBanner()
        return
    }
    if (workspaceUpgradeRequired) projectMandatoryUpdateBanner()
    val task = if (prev == null || prev.paused || prev.expired) {
        UpdateTask((prev?.conflict == true) || effectiveConflict, deadline = now + 120_000.0).also { updateCheck = it }
    } else {
        if (prev.phase == "preparing" || prev.phase == "committing") return
        if (stronger) {
            prev.delay = 1_000
            prev.deadline = now + 120_000.0
        }
        if (prev.controller != null) {
            if (stronger || wake) prev.recheckOnSettle = true
            return
        }
        if (!wake && !stronger) return
        prev.timer?.let(::clearTimeout)
        prev.timer = null
        prev
    }
    launchAsync { runUpdateCheck(task) }
}

internal fun GateState.recordProvenTargetAndNotify(result: CandidateProbeResult, saveFailed: Boolean? = null) {
    val autoEligible = result.state == "upgrade" || (!isProductionManifest && result.state == "mismatch")
    provenUpdateTarget = ProvenTarget(result.protocol, result.release, workspaceOwnerGeneration, documentId, autoEligible, result.diagnostic)
    if (autoEligible) noteDeferredSaveFailureIfNeeded(result.protocol, result.release, true, saveFailed ?: queryWorkspaceSafety().second)
    val key = updateTargetKey(result.protocol, result.release)
    val d = deferredSaveFailure
    if (autoEligible && key != null && d?.targetKey == key && d.owner == workspaceOwnerGeneration) showSaveNotice(d)
    else showUpdateBanner(activeUpdateBannerMessage(result.diagnostic ?: DEFAULT_UPDATE_BANNER_MESSAGE))
}

private suspend fun GateState.proveProductionCandidate(targetProto: String, headerRel: String?, signal: JsAbortSignal): CandidateProbeResult? {
    val url = JsUrl("asset-manifest.json", scopeHref)
    return try {
        val resp = sameOriginGet(url, "application/json", signal).await()
        if (signal.aborted || !isDirectOk(resp)) {
            cancelBody(resp)
            return CandidateProbeResult("proof-failed", targetProto, null, diagnostic = "${url.pathname}: HTTP ${resp.status}; could not prove Kodex web release.")
        }
        val raw = readBoundedJson(resp, MAX_MANIFEST_BYTES, label = "Manifest")
        if (signal.aborted) return null
        val validated = validateManifestStructure(optStr(raw, "release"), optStr(raw, "indexSha256"), if (isPlainObject(raw)) parseShellModelFromJson(JsReflect.get(raw, "model")) else null, scopeHref, false, true)
        val subtle = cryptoSubtle()
        val ok = validated != null && hasFn(subtle, "digest") && run {
            val hex = sha256Hex(JsTextEncoder().encode(encodeCanonicalModel(validated.model)))
            if (signal.aborted) return null
            verifyManifestReleaseDigest(validated, hex)
        }
        if (validated == null || !ok) return CandidateProbeResult("proof-failed", targetProto, null, diagnostic = "${url.pathname}: invalid or mismatched canonical web manifest digest.")
        val docRel = docRelease.orEmpty()
        val eval = evaluateProductionCandidate(docProtocol.orEmpty(), docRel, targetProto, validated.model.protocol, validated.release, headerRel)
        when (eval.verdict) {
            CandidateVerdict.MATCHED -> CandidateProbeResult("matched", targetProto, validated.release)
            CandidateVerdict.UPGRADE -> CandidateProbeResult("upgrade", targetProto, validated.release)
            CandidateVerdict.PROMPT_ONLY -> CandidateProbeResult(
                "prompt-only", targetProto, validated.release, eval.reason,
                when (eval.reason) {
                    "protocol-manifest-mismatch" -> "Server protocol ($targetProto) does not match web manifest protocol (${validated.model.protocol}). Reload when ready."
                    "header-manifest-mismatch" -> "Server web release header does not match asset-manifest.json. Reload when ready."
                    "protocol-without-release-change" -> "Server protocol ($targetProto) changed while static web release is still ${docRel.take(12)}. Reload when ready."
                    else -> DEFAULT_UPDATE_BANNER_MESSAGE
                },
            )
        }
    } catch (e: Throwable) {
        if (signal.aborted) null else CandidateProbeResult("proof-failed", targetProto, null, diagnostic = withDiagnostic("Could not verify Kodex release from asset-manifest.json.", e).message)
    }
}

private suspend fun GateState.probeReadyUpdate(task: UpdateTask, signal: JsAbortSignal, allowWhilePreparing: Boolean = false): CandidateProbeResult? {
    fun stillValid() = if (allowWhilePreparing) updateCheck === task && probeAllowed() else currentProbeUpdate(task)
    val resp = sameOriginGet(JsUrl("readyz", scopeHref), "application/json", signal).await()
    if (signal.aborted || !stillValid() || !isDirectOk(resp)) {
        cancelBody(resp)
        return null
    }
    val body = readBoundedJson(resp, MAX_AUTH_RESPONSE_BYTES, label = "Readiness")
    val proto = optStr(body, "business_protocol")
    if (signal.aborted || !stillValid() || optStr(body, "status") != "ready" || proto.isNullOrBlank()) return null
    if (!isProductionManifest) return developmentProtocol?.let { CandidateProbeResult(if (proto != it) "mismatch" else "matched", proto, null) }
    return proveProductionCandidate(proto, headerGet(resp, "X-Kodex-Web-Release"), signal)?.takeIf { !signal.aborted && stillValid() }
}

internal suspend fun GateState.runUpdateCheck(task: UpdateTask) {
    fun expire() {
        task.expired = true
        task.expiredAt = Date.now()
        task.controller = null
        task.timer = null
        if (workspaceUpgradeRequired) projectMandatoryUpdateBanner()
        scheduleVersionPoll()
    }
    fun stopAndPoll(keepIntent: Boolean) {
        cancelUpdateCheck(keepIntent)
        scheduleVersionPoll()
    }
    if (task !== updateCheck) return
    val remaining = task.deadline - Date.now()
    if (remaining <= 0.0) return expire()
    task.phase = "probing"
    task.activation = pageActivationGeneration
    task.owner = workspaceOwnerGeneration
    task.identity = activeIdentity
    if (!currentProbeUpdate(task)) return stopAndPoll(true)
    var aborted = false
    val result = tryOrNull { withAbortTimeout(min(remaining.toInt(), 5_000), onCreate = { task.controller = it }) { sig -> probeReadyUpdate(task, sig).also { aborted = sig.aborted } } }
    if (task !== updateCheck) return
    if (!currentProbeUpdate(task)) return stopAndPoll(true)
    if (!aborted && result != null) {
        when {
            result.state == "upgrade" || (!isProductionManifest && result.state == "mismatch") -> {
                val (safe, saveFailed) = if (workspaceActive) queryWorkspaceSafety() else (true to false)
                if (!updateAllowed() || !safe) {
                    recordProvenTargetAndNotify(result, saveFailed)
                    return stopAndPoll(false)
                }
                task.conflict = true
                try { reloadForUpdate(task, result) } finally {
                    val recheck = task === updateCheck && task.recheckOnContextChange
                    val keepConflict = task.conflict
                    if (task === updateCheck) cancelUpdateCheck(task.keepIntent)
                    if (recheck) reconcileUpdate(keepConflict, wake = true)
                    scheduleVersionPoll()
                }
                return
            }
            result.state == "prompt-only" -> {
                recordProvenTargetAndNotify(result)
                return stopAndPoll(false)
            }
            result.state == "matched" -> {
                if (currentProvenTarget() != null && !workspaceUpgradeRequired) provenUpdateTarget = null
                if (!task.conflict) return stopAndPoll(false)
            }
            result.state == "proof-failed" -> showUpdateBanner(activeUpdateBannerMessage(result.diagnostic ?: DEFAULT_UPDATE_BANNER_MESSAGE))
        }
    }
    task.controller = null
    if (task.recheckOnSettle) {
        task.recheckOnSettle = false
        return launchAsync { runUpdateCheck(task) }
    }
    val left = task.deadline - Date.now()
    if (left <= 0.0) return expire()
    task.timer = setTimeout({ launchAsync { runUpdateCheck(task) } }, min(task.delay.toDouble(), left).toInt())
    task.delay = min(15_000, task.delay * 2)
}

private fun GateState.untriedUpdates(target: CandidateProbeResult): MutableList<Json>? {
    val raw = sessionStorage.getItem(autoReloadKey) as? String
    val parsed: dynamic = if (raw == null) emptyArray<Any>() else JSON.parse(raw)
    if (!JsArrayStatics.isArray(parsed)) return null
    val now = Date.now()
    val attempts = mutableListOf<Json>()
    for (entry in parsed.unsafeCast<Array<dynamic>>()) {
        if (!isPlainObject(entry) || optStr(entry, "targetProtocol") == null) return null
        val ts = JsReflect.get(entry, "ts")
        if (JsNumberStatics.isFinite(ts) && (now - ts.unsafeCast<Double>()) > 600_000.0) continue
        attempts.add(entry.unsafeCast<Json>())
    }
    val tried = attempts.any { e ->
        if (isProductionManifest) (optStr(e, "targetRelease")?.takeIf { it.isNotEmpty() }?.let { it == target.release } ?: (optStr(e, "targetProtocol") == target.protocol))
        else optStr(e, "targetProtocol") == target.protocol
    }
    return if (tried) null else attempts
}

private fun GateState.recordAutoReloadAttempt(target: CandidateProbeResult): Boolean {
    val attempts = untriedUpdates(target) ?: return false
    attempts.add(json("sourceRelease" to docRelease, "sourceProtocol" to (docProtocol ?: developmentProtocol), "targetRelease" to target.release, "targetProtocol" to target.protocol, "ts" to Date.now()))
    val encoded = JSON.stringify(attempts.toTypedArray())
    sessionStorage.setItem(autoReloadKey, encoded)
    return sessionStorage.getItem(autoReloadKey) == encoded
}

private suspend fun GateState.reloadForUpdate(task: UpdateTask, target: CandidateProbeResult) {
    val manual = activeUpdateBannerMessage()
    val rawCtrl = readRawSwController()
    if (rawCtrl != null && !isExpectedShellController(rawCtrl)) return recordProvenTargetAndNotify(target)
    val startDoc = documentId
    val startAuth = authGeneration
    val startAct = pageActivationGeneration
    val startOwner = workspaceOwnerGeneration
    val startId = activeIdentity

    fun sameContext(): Boolean {
        val live = readRawSwController()
        val ctrlOk = if (rawCtrl == null) live == null else live === rawCtrl && isExpectedShellController(live)
        return updateCheck === task && authGeneration == startAuth && isAutoNavigationStillValid(
            task.lock?.toLong() ?: -1L, activeReloadLock?.toLong() ?: -1L, false, startDoc, documentId,
            startOwner.toLong(), workspaceOwnerGeneration.toLong(), startAct.toLong(), pageActivationGeneration.toLong(),
            sameIdentityOrBothNull(activeIdentity, startId), ctrlOk,
        )
    }
    fun checkCtx(): Boolean = sameContext().also { if (!it) task.recheckOnContextChange = true }
    fun onInterrupted() {
        if (task !== updateCheck || rendererFailureReason != null || signingOut || (veil != null && veil.hidden != true) || hasDeviceParam || deviceCode != null) return
        if (task.conflict || workspaceUpgradeRequired) {
            task.keepIntent = true
            if (gateHasUnsavedInput() || view?.busy == true || workspaceUpgradeRequired) showUpdateBanner(activeUpdateBannerMessage(manual))
        }
    }
    fun deferSaveRisk(targetKey: String?) {
        if (targetKey != null) deferredSaveFailure = SaveNotice(targetKey, startOwner, false)
        recordProvenTargetAndNotify(target)
    }
    try {
        val targetKey = updateTargetKey(target.protocol, target.release)
        val d = deferredSaveFailure
        if ((targetKey != null && d?.targetKey == targetKey && d.owner == startOwner) || untriedUpdates(target) == null) return recordProvenTargetAndNotify(target)
        if (!checkCtx()) return
        if (!autoNavigateAllowed()) return recordProvenTargetAndNotify(target)
        task.phase = "preparing"
        if (rawCtrl != null) {
            var pointerSafe = false
            if (isProductionManifest && target.release != null && isAuthenticatedForPrewarm()) {
                val ping = postSwMessageWithReply(rawCtrl, json("type" to "ping-shell-schema"), 500, task.controller?.signal).await()
                if (!checkCtx()) return
                if (optStr(ping, "type") == "shell-schema" && optInt(ping, "schema") == SHELL_SCHEMA_VERSION && optBool(ping, "prepareUpdate") == true) {
                    val prep = postSwMessageWithReply(rawCtrl, json("type" to "prepare-update", "release" to target.release, "protocol" to target.protocol, "currentRelease" to docRelease), 12_000, task.controller?.signal).await()
                    if (!checkCtx()) return
                    pointerSafe = isPrepareUpdateCommittedForTarget(parsePrepareReceipt(prep), target.release, target.protocol)
                }
            }
            if (!pointerSafe) {
                val reval = revalidateWithSw(rawCtrl, 1_500, task.controller?.signal)
                if (!checkCtx()) return
                if (!isRevalidatedForAutoReload(reval, target.release)) return recordProvenTargetAndNotify(target)
            }
        }
        if (!checkCtx()) return
        val reproved = withAbortTimeout(5_000, task.controller?.signal) { sig -> probeReadyUpdate(task, sig, true) }
        if (!checkCtx()) return
        val sameTarget = if (isProductionManifest) reproved?.state == "upgrade" && reproved.protocol == target.protocol && reproved.release == target.release else reproved?.state == "mismatch" && reproved.protocol == target.protocol
        if (!sameTarget) {
            when {
                reproved != null && (reproved.state == "upgrade" || (!isProductionManifest && reproved.state == "mismatch")) -> task.recheckOnContextChange = true
                reproved?.state == "prompt-only" -> recordProvenTargetAndNotify(reproved)
                reproved?.state == "proof-failed" -> showUpdateBanner(activeUpdateBannerMessage(reproved.diagnostic ?: DEFAULT_UPDATE_BANNER_MESSAGE))
            }
            return
        }
        if (activeReloadLock != null || !checkCtx()) {
            task.recheckOnContextChange = true
            return
        }
        if (!autoNavigateAllowed() || untriedUpdates(target) == null) return recordProvenTargetAndNotify(target)
        task.phase = "committing"
        val lockId = ++navLockEpoch
        task.lock = lockId
        activeReloadLock = lockId
        cancelVersionPoll()
        updateRecoveryCardControls()
        var snapshotMatcher: (() -> Boolean)? = null
        if (workspaceActive) {
            withDom(app) {
                task.frozeInput = it.inert != true
                if (task.frozeInput) it.inert = true
            }
            val saved = waitForWorkspaceSaveWithCap("verify", 3_000, task.controller?.signal).await()
            if (!sameContext()) return onInterrupted()
            if (!saved.confirmed || !saved.isCurrent() || saved.matchesConfirmedSnapshot == null) return deferSaveRisk(targetKey)
            snapshotMatcher = saved.matchesConfirmedSnapshot
        }
        if (!sameContext()) return onInterrupted()
        if (!updateAllowed()) return recordProvenTargetAndNotify(target)
        if (workspaceActive) {
            val (safe, saveFailed) = queryWorkspaceSafety()
            if (tryOrNull { snapshotMatcher?.invoke() == true } != true) return deferSaveRisk(targetKey)
            if (!safe) return recordProvenTargetAndNotify(target, saveFailed)
        }
        if (!recordAutoReloadAttempt(target)) return recordProvenTargetAndNotify(target)
        view?.conditional?.abort()
        dispatchCommittedNavigation(lockId, { location.reload() }, task)
    } catch (_: Throwable) {
        if (currentProbeUpdate(task)) recordProvenTargetAndNotify(target)
    }
}
