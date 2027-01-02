package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.parsePushQuestionFragmentToken
import kotlin.js.*

internal fun GateState.checkQuestionIdentity(identity: SessionIdentity?) {
    val p = pendingQuestion ?: return
    if (identity == null || (p.identity != null && !sameIdentity(p.identity, identity))) pendingQuestion = null
    else if (p.identity == null) p.identity = identity
}

internal fun GateState.pushAdmitted(): Boolean =
    workspaceActive && authAdmitted && !pageHidden && !signingOut && expiryCover == null &&
        activeBfCacheRecheck == null && (veil == null || veil.hidden == true) && rendererFailureReason == null && !workspaceUpgradeRequired

internal fun GateState.questionWindowAction(): String {
    if (signingOut || expiryCover != null) return "focus-only"
    val action = kotlinQuestionWindowAction?.invoke()
    if (action == "focus-only") return "focus-only"
    if (rendererFailureReason != null || moduleFailure != null || manifestCorrupted || workspaceUpgradeRequired ||
        deviceCode != null || invitationToken != null || view?.reloadOnly == true || action == "skip"
    ) return "skip"
    return "deliver"
}

internal fun GateState.deliverQuestionTarget() {
    val target = pendingQuestion ?: return
    val listener = pushListener ?: return
    if (!pushAdmitted()) return
    val gen = authGeneration
    listener.open(
        target.wireTarget,
        { pendingQuestion === target && pushListener === listener && authGeneration == gen },
        {
            if (pendingQuestion !== target) false else {
                pendingQuestion = null
                true
            }
        },
    )
}

internal fun GateState.watchBrowserPush(open: (Json, () -> Boolean, () -> Boolean) -> Unit, refresh: () -> Unit): () -> Unit {
    val listener = PushListenerEntry(open, refresh).also { pushListener = it }
    deliverQuestionTarget()
    return { if (pushListener === listener) pushListener = null }
}

private suspend fun GateState.pushManagerOrStatus(): Pair<dynamic, String?> {
    val reg = ensureSwRegistration()?.await()
    val manager = reg?.pushManager ?: return null to "Updating"
    val pending: Any? = reg.waiting ?: reg.installing
    val worker = reg.active ?: return null to (if (optStr(reg, "scope") == scopeHref && optStr(pending, "scriptURL") == swScriptUrl && optStr(pending, "state") != "redundant") "NotReady" else "Updating")
    if (!isOwnShellServiceWorker(reg)) return null to "Updating"
    val st = optStr(worker, "state")
    if (st == "activating") return null to "NotReady"
    if (st != "activated") return null to "Updating"
    val reply = postSwMessageWithReply(worker, json("type" to "kodex-push-ready")).await()
    return if (optStr(reply, "type") == "kodex-push-ready" && optStr(reply, "scope") == scopeHref && reg.active === worker) manager to null else null to "Updating"
}

private fun pushMaterial(sub: dynamic, publicKey: String): Json {
    val p256dh = callMethod(sub, "getKey", "p256dh")
    val auth = callMethod(sub, "getKey", "auth")
    val ep = optStr(sub, "endpoint")
    if (p256dh == null || auth == null || ep.isNullOrEmpty()) throw JsError("Incomplete subscription").asThrowable()
    return json("endpoint" to JsUrl(ep).href, "p256dh" to encodeBase64Url(p256dh), "auth" to encodeBase64Url(auth), "publicKey" to publicKey)
}

private fun isObsoleteSub(sub: dynamic, publicKey: String): Boolean {
    val exp = JsReflect.get(sub, "expirationTime")
    return encodeBase64Url(sub?.options?.applicationServerKey) != publicKey || (JsNumberStatics.isFinite(exp) && exp.unsafeCast<Double>() <= Date.now())
}

internal fun GateState.inspectBrowserPush(publicKey: String, fingerprint: String?): Promise<String> = jsPromise {
    val notif = JsReflect.get(jsGlobal, "Notification")
    if (!canUseShellSw() || JsReflect.get(jsGlobal, "PushManager") == null || !hasFn(notif, "requestPermission")) return@jsPromise "Unsupported"
    val (manager, status) = pushManagerOrStatus()
    if (manager == null) return@jsPromise status!!
    val perm = propStr(notif, "permission")
    if (perm == "denied") return@jsPromise "Denied"
    if (fingerprint.isNullOrEmpty()) return@jsPromise "Ready"
    val sub = callMethod(manager, "getSubscription").unsafeCast<Promise<dynamic>>().await() ?: return@jsPromise "Ready"
    if (perm != "granted" || isObsoleteSub(sub, publicKey)) return@jsPromise "Ready"
    val m = pushMaterial(sub, publicKey)
    val subtle = cryptoSubtle() ?: return@jsPromise "Ready"
    val digest = callMethod(subtle, "digest", "SHA-256", JsTextEncoder().encode("${m["endpoint"]}\n${m["p256dh"]}\n${m["auth"]}")).unsafeCast<Promise<JsArrayBuffer>>().await()
    if (encodeBase64Url(digest) == fingerprint) "Matched" else "Ready"
}

internal fun GateState.subscribeBrowserPush(publicKey: String): Promise<String> = jsPromise {
    val gen = authGeneration
    val owner = workspaceOwnerGeneration
    fun current() = gen == authGeneration && owner == workspaceOwnerGeneration && pushAdmitted()
    if (!current()) throw JsError("Workspace changed").asThrowable()
    val notif = JsReflect.get(jsGlobal, "Notification")
    val perm = propStr(notif, "permission").let { if (it == "default") callMethod(notif, "requestPermission").unsafeCast<Promise<String>>().await() else it }
    if (perm != "granted" || !current()) throw JsError("Notifications unavailable").asThrowable()
    val (manager, _) = pushManagerOrStatus()
    if (manager == null || !current()) throw JsError("Worker unavailable").asThrowable()
    var sub = callMethod(manager, "getSubscription").unsafeCast<Promise<dynamic>>().await()
    if (!current()) throw JsError("Workspace changed").asThrowable()
    if (sub != null && isObsoleteSub(sub, publicKey)) {
        callMethod(sub, "unsubscribe").unsafeCast<Promise<Boolean>>().await()
        sub = null
    }
    if (!current()) throw JsError("Workspace changed").asThrowable()
    if (sub == null) sub = callMethod(manager, "subscribe", json("userVisibleOnly" to true, "applicationServerKey" to decodeBase64Url(publicKey))).unsafeCast<Promise<dynamic>>().await()
    if (!current() || isObsoleteSub(sub, publicKey)) throw JsError("Subscription changed").asThrowable()
    JSON.stringify(pushMaterial(sub, publicKey))
}

internal fun GateState.setupSwMessageListeners() {
    val sw = navigator?.serviceWorker ?: return
    if (!hasFn(sw, "addEventListener")) return
    addEventListener(sw, "controllerchange") {
        swRegisteredController = null
        if (isProductionManifest && !hasDeviceParam && deviceCode == null) registerClientReleaseWithSw()
    }
    addEventListener(sw, "message") { event ->
        val data = event.data
        val type = optStr(data, "type") ?: return@addEventListener
        val srcScript = optStr(event.source, "scriptURL")
        val ports = event.ports
        val port = if (ports != null && JsArrayStatics.isArray(ports) && ports.unsafeCast<Array<dynamic>>().isNotEmpty()) ports.unsafeCast<Array<dynamic>>()[0] else null
        when (type) {
            "query-question-window" -> if (optStr(data, "scope") == scopeHref && srcScript == swScriptUrl && port != null) {
                try { callMethod(port, "postMessage", questionWindowAction()) } catch (_: Throwable) {} finally { callMethod(port, "close") }
            }
            "kodex-question" -> if (optStr(data, "scope") == scopeHref && srcScript == swScriptUrl && !signingOut && expiryCover == null) {
                parsePushQuestionFragmentToken(optStr(data, "token"))?.let {
                    pendingQuestion = PendingQuestion(it, activeIdentity ?: pendingHandoff?.identity)
                    deliverQuestionTarget()
                }
            }
            "query-active-release" -> if (isProductionManifest && hasFn(port, "postMessage")) ignoreErrors { callMethod(port, "postMessage", json("release" to docRelease)) }
        }
    }
}

internal fun supportedPasskeys(): Boolean =
    JsReflect.get(jsGlobal, "isSecureContext") == true && jsTypeOf(JsReflect.get(jsGlobal, "PublicKeyCredential")) == "function" && navigator?.credentials != null

internal fun credentialOptions(options: Any, registration: Boolean): dynamic {
    val pk = JsReflect.get(jsGlobal, "PublicKeyCredential")
    val method = if (registration) "parseCreationOptionsFromJSON" else "parseRequestOptionsFromJSON"
    if (hasFn(pk, method)) return callMethod(pk, method, options)
    val result: Any = JsObject.assign(json(), options)
    JsReflect.set(result, "challenge", decodeBase64Url(optStr(options, "challenge").orEmpty()))
    val userObj: Any? = if (registration) JsReflect.get(options, "user") else null
    if (userObj != null) JsReflect.set(result, "user", JsObject.assign(json(), userObj, json("id" to decodeBase64Url(optStr(userObj, "id").orEmpty()))))
    for (key in listOf("allowCredentials", "excludeCredentials")) {
        val list = JsReflect.get(options, key)
        if (JsArrayStatics.isArray(list)) JsReflect.set(result, key, list.unsafeCast<Array<dynamic>>().map { JsObject.assign(json(), it, json("id" to decodeBase64Url(optStr(it, "id").orEmpty()))) }.toTypedArray())
    }
    return result
}

internal fun credentialJson(credential: Any): dynamic {
    if (hasFn(credential, "toJSON")) return callMethod(credential, "toJSON")
    val src = JsReflect.get(credential, "response")
    val resp = json("clientDataJSON" to encodeBase64Url(JsReflect.get(src, "clientDataJSON")))
    val att = JsReflect.get(src, "attestationObject")
    if (att != null) {
        resp["attestationObject"] = encodeBase64Url(att)
        resp["transports"] = if (hasFn(src, "getTransports")) callMethod(src, "getTransports") else emptyArray<String>()
    } else {
        resp["authenticatorData"] = encodeBase64Url(JsReflect.get(src, "authenticatorData"))
        resp["signature"] = encodeBase64Url(JsReflect.get(src, "signature"))
        val userHandle: Any? = JsReflect.get(src, "userHandle")
        resp["userHandle"] = if (userHandle != null) encodeBase64Url(userHandle) else null
    }
    return json("id" to JsReflect.get(credential, "id"), "rawId" to encodeBase64Url(JsReflect.get(credential, "rawId")), "type" to JsReflect.get(credential, "type"), "authenticatorAttachment" to JsReflect.get(credential, "authenticatorAttachment"), "response" to resp, "clientExtensionResults" to callMethod(credential, "getClientExtensionResults"))
}

internal fun passkeyFailure(): String = "Passkey sign-in failed. Try again or use your password."

internal suspend fun GateState.getPasskey(mediation: String? = null, signal: JsAbortSignal? = null): Json? {
    val options = postAuth("passkey/login/options", failureMessage = { _, _ -> passkeyFailure() })
    if (signal?.aborted == true) return null
    return try {
        val opts = json("publicKey" to credentialOptions(JsObject.assign(json(), options, json("allowCredentials" to emptyArray<Any>())), false)).apply {
            if (mediation != null) this["mediation"] = mediation
            if (signal != null) this["signal"] = signal
        }
        callMethod(navigator.credentials, "get", opts).unsafeCast<Promise<Any?>>().await()?.let { json("challenge" to JsReflect.get(options, "challenge"), "credential" to credentialJson(it)) }
    } catch (e: Throwable) {
        val secrets = LinkedHashSet<String>().also { collectSecrets(options, it) }
        throw withDiagnostic(if (errorNameOf(e) == "NotAllowedError") "Passkey sign-in was canceled or timed out." else passkeyFailure(), e, secrets)
    }
}

internal suspend fun GateState.verifyPasskey(assertion: Json) = confirmedLogin(postAuth("passkey/login/verify", assertion, { _, _ -> passkeyFailure() }))

internal fun GateState.conditionalPasskey(loginView: GateView) {
    val abort = JsAbortController().also { loginView.conditional = it }
    launchAsync {
        try {
            val pk = JsReflect.get(jsGlobal, "PublicKeyCredential")
            if (!hasFn(pk, "isConditionalMediationAvailable") || !callMethod(pk, "isConditionalMediationAvailable").unsafeCast<Promise<Boolean>>().await() || abort.signal.aborted) return@launchAsync
            val assertion = getPasskey("conditional", abort.signal)
            if (assertion != null && !abort.signal.aborted && loginView === view) submitWith(loginView, { verifyPasskey(assertion) })?.await()
        } catch (e: Throwable) {
            if (!abort.signal.aborted && loginView === view && !loginView.busy && (loginView.message.textContent as? String).isNullOrEmpty()) setGateMessage(loginView, errMsg(e, passkeyFailure()), true)
        } finally {
            if (loginView.conditional === abort) loginView.conditional = null
        }
    }
}

internal fun GateState.registerPasskeyNative(label: Any?): Promise<Json> = jsPromise {
    fun fail(msg: String) = json("ok" to false, "error" to msg)
    val startActivation = pageActivationGeneration
    val startAuthGen = authGeneration
    val startOwner = workspaceOwnerGeneration
    val startBinding = workspaceBinding
    val startIdentity = activeIdentity
    fun stillAdmitted(): Boolean =
        browserAuthenticated && passkeyRegistrationAllowed && !pageHidden && !signingOut && expiryCover == null &&
            activeBfCacheRecheck == null && !workspaceUpgradeRequired && rendererFailureReason == null &&
            pageActivationGeneration == startActivation && authGeneration == startAuthGen &&
            workspaceOwnerGeneration == startOwner && workspaceBinding === startBinding &&
            sameIdentityOrBothNull(activeIdentity, startIdentity)
    if (!stillAdmitted()) return@jsPromise fail("Sign in to this browser before registering a passkey.")
    if (!supportedPasskeys()) return@jsPromise fail("Passkeys are unavailable in this browser or on this origin.")
    val trimmed = if (jsTypeOf(label) == "string") label.unsafeCast<String>().trim() else ""
    if (trimmed.isEmpty() || trimmed.length > 128) return@jsPromise fail("Use a passkey label of 1–128 characters.")
    if (registering != null) return@jsPromise fail("Passkey registration is already in progress.")
    val failMsg: (Int?, String?) -> String = { s, _ ->
        when (s) {
            401 -> "Your session expired. Sign in again before registering a passkey."
            403 -> "This origin or session is not allowed to register passkeys."
            409 -> "Could not register this passkey. Try another passkey."
            else -> "Could not register a passkey."
        }
    }
    val ctrl = JsAbortController().also { registering = it }
    fun revoked(): Boolean = ctrl.signal.aborted || registering !== ctrl || !stillAdmitted()
    var options: Any? = null
    try {
        val opts: Any = postAuth("passkey/register/options", json("label" to trimmed), failMsg, signal = ctrl.signal)
        options = opts
        if (revoked()) { ctrl.abort(); return@jsPromise fail("Session changed.") }
        val cred = callMethod(navigator.credentials, "create", json("publicKey" to credentialOptions(opts, true), "signal" to ctrl.signal)).unsafeCast<Promise<Any?>>().await()
        if (revoked()) { ctrl.abort(); return@jsPromise fail("Session changed.") }
        if (cred == null) return@jsPromise fail("No passkey was created.")
        postAuth("passkey/register/verify", json("challenge" to JsReflect.get(opts, "challenge"), "credential" to credentialJson(cred)), failMsg, readJson = false, signal = ctrl.signal)
        if (revoked()) { ctrl.abort(); return@jsPromise fail("Session changed.") }
        json("ok" to true, "error" to null)
    } catch (e: Throwable) {
        if (revoked()) return@jsPromise fail("Session changed.")
        if (e is DisplayError) return@jsPromise fail(e.message.orEmpty())
        val secrets = LinkedHashSet<String>().also { collectSecrets(options, it) }
        fail(withDiagnostic(if (errorNameOf(e) == "NotAllowedError") "Passkey registration was canceled or timed out." else "Could not register a passkey.", e, secrets).message.orEmpty())
    } finally {
        if (registering === ctrl) registering = null
        wakePendingUpdate()
    }
}

internal fun GateState.grantPasskeyRegistration() {
    browserAuthenticated = true
    passkeyRegistrationAllowed = true
    val fn: (Any?) -> Promise<Json> = { registerPasskeyNative(it) }
    JsReflect.set(jsGlobal, "kodexRegisterPasskey", fn)
}

internal fun GateState.revokePasskeyAndSlot() {
    registering?.abort()
    registering = null
    pendingHandoff = null
    passkeyRegistrationAllowed = false
    JsReflect.deleteProperty(jsGlobal, "kodexRegisterPasskey")
}
