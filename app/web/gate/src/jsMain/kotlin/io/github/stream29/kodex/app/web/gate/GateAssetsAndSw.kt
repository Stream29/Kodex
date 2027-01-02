package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.*
import kotlin.js.*

private val pageFontPathRegex: Regex = Regex("^composeResources/\\w[\\w.]*/font/[\\w-]+\\.ttf$")

internal fun GateState.initStartupWasms() {
    for (role in listOf("app-wasm", "skiko-wasm")) {
        val a = assetsByRole[role]?.firstOrNull() ?: continue
        if (isStartupWasm(a) && isPageStaticObject(a)) canonicalAssetUrl(a.url, scopeHref)?.let { startupWasms[it] = StartupWasmEntry(a.bytes.toInt()) }
    }
}

internal fun GateState.resolveAssetMeta(path: String): Json? {
    if (!isProductionManifest) return null
    val a = assetsByPath[path.removePrefix("./").trimStart('/')] ?: return null
    val url = canonicalAssetUrl(a.url, scopeHref) ?: return null
    return JsObject.freeze(json("path" to a.path, "url" to url, "sha256" to a.sha256, "bytes" to a.bytes.toDouble(), "role" to a.role, "mime" to a.mime))
}

internal fun GateState.resolveCanonicalAssetUrl(pathOrUrl: String): String? {
    if (!isProductionManifest) return null
    optStr(resolveAssetMeta(pathOrUrl), "url")?.let { return it }
    return tryOrNull { JsUrl(pathOrUrl, scopeHref).takeIf { it.origin == base.origin && it.href.startsWith(scopeHref) && assetsByUrl.containsKey(it.href) }?.href }
}

internal fun postSwMessageWithReply(target: Any?, message: Any?, timeoutMs: Int = 2_000, signal: JsAbortSignal? = null): Promise<dynamic> {
    if (target == null || !hasFn(target, "postMessage") || signal?.aborted == true) return Promise.resolve(null)
    if (jsTypeOf(JsReflect.get(jsGlobal, "MessageChannel")) != "function") {
        ignoreErrors { callMethod(target, "postMessage", message) }
        return Promise.resolve(null)
    }
    return Promise { resolve, _ ->
        var settled = false
        var channel: JsMessageChannel? = null
        var timer: Int? = null
        lateinit var abortHandler: () -> Unit
        fun finish(timedOut: Boolean, value: dynamic) {
            if (settled) return
            settled = true
            timer?.let(::clearTimeout)
            signal?.removeEventListener("abort", abortHandler)
            ignoreErrors { channel?.port1?.close() }
            resolve(resolveBoundedPortReply(timedOut, value).let { if (it.ok) it.value else null })
        }
        abortHandler = { finish(false, null) }
        timer = setTimeout({ finish(true, null) }, timeoutMs)
        signal?.addEventListener("abort", abortHandler, json("once" to true))
        try {
            val ch = JsMessageChannel().also { channel = it }
            ch.port1.onmessage = { e: dynamic -> finish(false, JsReflect.get(e, "data")) }
            callMethod(target, "postMessage", message, arrayOf<Any>(ch.port2))
        } catch (_: Throwable) { finish(false, null) }
    }
}

internal fun GateState.ensureSwRegistration(): Promise<dynamic>? {
    if (!canUseShellSw() || hasDeviceParam || deviceCode != null || isRecoveryQueryPresent()) return null
    swRegistrationPromise?.let { return it }
    val sw = navigator?.serviceWorker ?: return null
    return callMethod(sw, "register", swScriptUrl, json("scope" to scopeHref, "updateViaCache" to "none"))
        .unsafeCast<Promise<dynamic>>()
        .then<dynamic>({ it }, {
            swRegistrationPromise = null
            null
        })
        .also { swRegistrationPromise = it }
}

internal fun GateState.registerClientReleaseWithSw() {
    if (!isProductionManifest || !isControlledByOwnScope()) return
    val ctrl = readRawSwController() ?: return
    if (swRegisteredController === ctrl) return
    swRegisteredController = ctrl
    try { callMethod(ctrl, "postMessage", json("type" to "register-client-release", "release" to docRelease)) } catch (_: Throwable) {
        if (swRegisteredController === ctrl) swRegisteredController = null
    }
}

internal fun GateState.canSendShellWarmUp(): Boolean =
    canUseShellSw() && !hasDeviceParam && deviceCode == null && !isRecoveryQueryPresent() && isAuthenticatedForPrewarm() && !signingOut

internal fun GateState.isOwnShellServiceWorker(reg: dynamic): Boolean = tryOrNull {
    val a = JsUrl(optStr(reg?.active, "scriptURL") ?: return false)
    val s = JsUrl(optStr(reg, "scope") ?: return false)
    a.origin == base.origin && s.origin == base.origin && a.href == swScriptUrl && s.href == scopeHref
} == true

internal fun GateState.runOrQueueShellWarmUp(forceUpdate: Boolean = false, general: Boolean = false): Promise<dynamic>? {
    if (!canSendShellWarmUp()) return null
    if (forceUpdate) swWarmForceUpdatePending = true
    if (general) swWarmGeneralPending = true
    swWarmPromise?.let { return it }
    var finished = false
    lateinit var run: Promise<dynamic>
    run = jsPromise<dynamic> {
        try {
            while (true) {
                val runForce = swWarmForceUpdatePending
                val runGeneral = swWarmGeneralPending
                swWarmForceUpdatePending = false
                swWarmGeneralPending = false
                val sw = navigator?.serviceWorker
                if (!canSendShellWarmUp() || sw == null) return@jsPromise null
                val reg = ensureSwRegistration()?.await() ?: sw.ready.unsafeCast<Promise<dynamic>>().await()
                if (!canSendShellWarmUp()) return@jsPromise null
                if (runForce && hasFn(reg, "update")) ignoreErrors {
                    val s = optStr(reg, "scope")?.let { JsUrl(it) }
                    if (s != null && s.origin == base.origin && s.href == scopeHref) callMethod(reg, "update").unsafeCast<Promise<dynamic>>().catch { Unit }.await()
                }
                if (!canSendShellWarmUp()) return@jsPromise null
                val readyReg = sw.ready.unsafeCast<Promise<dynamic>>().await()
                if (!canSendShellWarmUp() || !isOwnShellServiceWorker(readyReg)) return@jsPromise null
                val firstVisit = isFirstVisitFontDonationEligible()
                val runGenNow = runGeneral || swWarmGeneralPending
                swWarmGeneralPending = false
                if (!runGenNow && !runForce && (!firstVisit || submittedFontBuffers.isEmpty())) return@jsPromise null
                val snapEpoch = fontDonationEpoch
                val sent = if (firstVisit && submittedFontBuffers.isNotEmpty()) submittedFontBuffers.entries.map { it.key to it.value } else emptyList()
                val donated = if (sent.isNotEmpty()) json().apply { for ((u, b) in sent) this[u] = b.slice(0) } else null
                val reply = postSwMessageWithReply(readyReg.active, json("type" to "warm-release", "release" to docRelease, "protocol" to docProtocol, "firstVisitUncontrolled" to firstVisit, "fontBuffers" to donated), 15_000).await()
                if (optStr(reply, "type") == "warm-release-result" && optBool(reply, "ok") == true && optBool(reply, "committed") == true && optStr(reply, "release") == docRelease) {
                    for ((u, buf) in sent) if (submittedFontBuffers[u] === buf) submittedFontBuffers.remove(u)
                    swWarmGeneralPending = false
                }
                if (!swWarmForceUpdatePending && !swWarmGeneralPending && !(fontDonationEpoch != snapEpoch && isFirstVisitFontDonationEligible() && submittedFontBuffers.isNotEmpty())) return@jsPromise reply
            }
        } catch (_: Throwable) { null } finally {
            finished = true
            swWarmForceUpdatePending = false
            swWarmGeneralPending = false
            if (swWarmPromise === run) swWarmPromise = null
        }
    }
    if (!finished) swWarmPromise = run
    return run
}

internal fun GateState.schedulePostAuthWarmUp(forceUpdate: Boolean = false): Promise<dynamic>? =
    if (canSendShellWarmUp()) runOrQueueShellWarmUp(forceUpdate, true) else null

internal fun GateState.submitStartupFontBuffer(pathOrUrl: String, buffer: Any?): Boolean {
    if (!isProductionManifest || buffer !is JsArrayBuffer || !canUseShellSw() || hasDeviceParam || deviceCode != null || !isFirstVisitFontDonationEligible()) return false
    val url = resolveCanonicalAssetUrl(pathOrUrl) ?: return false
    val a = assetsByUrl[url] ?: return false
    if (a.mime != "font/ttf" || !a.role.startsWith("startup-font-") || buffer.byteLength.toLong() != a.bytes) return false
    submittedFontBuffers[url] = buffer.slice(0)
    fontDonationEpoch++
    if (canSendShellWarmUp()) runOrQueueShellWarmUp(false, false)
    return true
}

internal fun GateState.cancelSpeculativeFonts() {
    speculativePreloadCancel?.invoke()
    speculativePreloadCancel = null
    speculativeFontPreload = null
}

internal fun GateState.takeSpeculativeStartupFontsState(): Json? {
    val slot = speculativeFontPreload
    speculativeFontPreload = null
    speculativePreloadCancel = null
    if (slot == null || slot.canceled || slot.generation != authGeneration) return null
    if (slot.ready && slot.buffers != null) {
        val b = slot.buffers
        slot.buffers = null
        return json("ready" to true, "buffers" to b, "promise" to null)
    }
    return json("ready" to false, "buffers" to null, "promise" to slot.promise)
}

internal fun GateState.onFontLoadFailed() {
    invalidateHandoff()
    cancelSpeculativeFonts()
}

private suspend fun openCacheIfExists(name: String): dynamic {
    val caches = JsReflect.get(jsGlobal, "caches")
    if (!hasFn(caches, "has") || !callMethod(caches, "has", name).unsafeCast<Promise<Boolean>>().await()) return null
    return callMethod(caches, "open", name).unsafeCast<Promise<dynamic>>().await()
}

internal fun GateState.startHotSpeculation(gen: Int): Boolean {
    cancelSpeculativeFonts()
    val model = manifestModel ?: return false
    val release = docRelease ?: return false
    if (!isProductionManifest || hasAnyQuery || hasDeviceParam || !isControlledByOwnScope() || !hasFn(JsReflect.get(jsGlobal, "caches"), "has")) return false
    val entry = SpeculativeFontsSlot(gen)
    speculativePreloadCancel = {
        entry.canceled = true
        entry.ready = false
        entry.buffers = null
        if (speculativeFontPreload === entry) speculativeFontPreload = null
    }
    entry.promise = jsPromise<Json?> {
        try {
            val metaCache = openCacheIfExists(cacheNames.meta) ?: return@jsPromise null
            val objCache = openCacheIfExists(cacheNames.objects) ?: return@jsPromise null
            if (entry.canceled || gen != authGeneration) return@jsPromise null
            suspend fun metaOk(path: String): Boolean {
                val m = callMethod(metaCache, "match", JsUrl(path, scopeHref).href).unsafeCast<Promise<JsResponse?>>().await()?.json()?.catch { null }?.await()
                return optInt(m, "schema") == SHELL_SCHEMA_VERSION && optStr(m, "release") == release
            }
            val snapHtml = callMethod(metaCache, "match", JsUrl("__kodex_shell__/snapshot/$release/index.html", scopeHref).href).unsafeCast<Promise<JsResponse?>>().await()
            val startup = model.assets.filter(::isStartupSwAsset)
            if (!metaOk("__kodex_shell__/current") || !metaOk("__kodex_shell__/snapshot/$release/meta") || snapHtml == null || startup.isEmpty()) return@jsPromise null
            val cachedKeys = callMethod(objCache, "keys").unsafeCast<Promise<Array<dynamic>>>().await().mapNotNull { optStr(it, "url") }.toHashSet()
            if (startup.any { canonicalAssetUrl(it.url, scopeHref) !in cachedKeys } || entry.canceled || gen != authGeneration) return@jsPromise null
            ensureAppLoaded()
            val buffers = json()
            Promise.all(
                STARTUP_FONT_ROLES.mapNotNull { assetsByRole[it]?.firstOrNull() }.map { a ->
                    jsPromise {
                        val url = canonicalAssetUrl(a.url, scopeHref) ?: throw JsError("Invalid startup font URL: ${a.path}").asThrowable()
                        val resp = callMethod(objCache, "match", url).unsafeCast<Promise<JsResponse?>>().await() ?: throw JsError("Missing cached startup font: ${a.path}").asThrowable()
                        val buf = resp.arrayBuffer().await()
                        if (buf.byteLength.toLong() != a.bytes) throw JsError("Cached startup font length mismatch for ${a.path}").asThrowable()
                        buffers[a.path] = buf
                    }
                }.toTypedArray(),
            ).await()
            if (entry.canceled || gen != authGeneration) return@jsPromise null
            entry.ready = true
            entry.buffers = buffers
            buffers
        } catch (_: Throwable) {
            entry.ready = false
            entry.buffers = null
            if (speculativeFontPreload === entry) speculativeFontPreload = null
            null
        }
    }
    speculativeFontPreload = entry
    return true
}

private suspend fun <T> waitBriefly(promise: Promise<T>): T? {
    var timer: Int? = null
    return try {
        Promise.race(arrayOf<Promise<T?>>(promise, Promise { resolve, _ -> timer = setTimeout({ resolve(null) }, 350) })).await()
    } catch (_: Throwable) { null } finally { timer?.let(::clearTimeout) }
}

private fun repairOutcome(ok: Boolean, repaired: Boolean, reloadDirect: Boolean, reason: String? = null, url: String? = null): Json =
    json("ok" to ok, "repaired" to repaired, "reloadDirect" to reloadDirect, "url" to url, "reason" to reason)

internal fun GateState.repairAsset(pathOrUrl: String): Promise<Json> = jsPromise {
    invalidateHandoff()
    if (staticOrigin != null && !isControlledByOwnScope()) repairOutcome(false, false, false, "no-controlled-cache") else requestAssetRepair(pathOrUrl)
}

internal suspend fun GateState.requestAssetRepair(pathOrUrl: String): Json {
    val canonicalUrl = resolveCanonicalAssetUrl(pathOrUrl) ?: return repairOutcome(false, false, false, "unknown-asset")
    if (!repairedAssetUrls.add(canonicalUrl)) return repairOutcome(false, false, false, "repair-budget-exhausted")
    var worker: dynamic = if (isControlledByOwnScope()) readRawSwController() else null
    val sw = navigator?.serviceWorker
    if (worker == null && sw != null) {
        val reg = waitBriefly(sw.ready.unsafeCast<Promise<dynamic>>())
        if (reg != null && optStr(reg, "scope") == scopeHref && optStr(reg.active, "scriptURL") == swScriptUrl) worker = reg.active
    }
    if (worker != null) {
        val res = postSwMessageWithReply(worker, json("type" to "repair-asset", "url" to canonicalUrl, "release" to docRelease), 10_000).await()
        return if (isPlainObject(res)) repairOutcome(optBool(res, "ok") == true, optBool(res, "repaired") == true, optBool(res, "reloadDirect") == true, optStr(res, "reason"), optStr(res, "url"))
        else repairOutcome(false, false, false, "sw-no-reply")
    }
    return repairOutcome(true, false, true, url = canonicalUrl)
}

internal suspend fun GateState.verifiedModel(): Boolean {
    val model = manifestModel ?: return false
    if (!isProductionManifest || model.assets.size != assetsByPath.size) return false
    return (embeddedModelDigest ?: jsPromise { sha256Hex(JsTextEncoder().encode(encodeCanonicalModel(model))) }.also { embeddedModelDigest = it }).await() == docRelease
}

internal fun isStartupWasm(a: WebAssetRecord?): Boolean =
    a != null && (a.role == "app-wasm" || a.role == "skiko-wasm") && isStartupSwAsset(a) && a.mime == "application/wasm" && a.path == "${a.sha256}.wasm" && a.url == a.path

internal fun GateState.isPageStaticObject(a: WebAssetRecord?): Boolean {
    if (a == null || a.bytes <= 0L || !isHex64(a.sha256) || assetsByRole[a.role]?.size != 1) return false
    if (isStartupWasm(a)) return true
    if (a.url != "${a.path}?h=${a.sha256}") return false
    if (a.mime == "text/javascript" && isStartupSwAsset(a)) return (a.role == "app-script" && a.path == "kodex-web.js") || (a.role == "mermaid-engine" && a.path == MERMAID_PATH)
    return a.mime == "font/ttf" && pageFontPathRegex.matches(a.path) && (isStartupSwAsset(a) || isLazySwAsset(a)) && a.role in PAGE_FONT_ROLES
}

internal suspend fun readExactBytes(response: JsResponse, label: String, expectedBytes: Int, expectedSha256: String? = null, signal: JsAbortSignal? = null, onReceivedBytes: ((Int) -> Unit)? = null): JsArrayBuffer {
    if (hasFn(response.body, "getReader")) {
        val bytes = JsUint8Array(expectedBytes)
        var received = 0
        readBodyStream(response.body) { chunk ->
            if (chunk.byteLength == 0) return@readBodyStream
            if (received + chunk.byteLength > expectedBytes) throw JsRangeError("Oversized static asset: $label").asThrowable()
            bytes.set(chunk, received)
            received += chunk.byteLength
            if (signal?.aborted != true) onReceivedBytes?.invoke(received)
        }
        checkNotAborted(signal)
        if (expectedSha256 != null) {
            if (received != expectedBytes || sha256Hex(bytes) != expectedSha256) throw nativeErrorWithCode("Integrity check failed: $label", "INTEGRITY").asThrowable()
        } else if (received != expectedBytes || received <= 0) throw JsRangeError("$label: Length mismatch (expected $expectedBytes, got $received).").asThrowable()
        return bytes.buffer
    }
    if (expectedSha256 != null) throw JsError("Missing response body: $label").asThrowable()
    val buf = response.arrayBuffer().await()
    checkNotAborted(signal)
    if (buf.byteLength != expectedBytes || buf.byteLength <= 0) throw JsRangeError("$label: Length mismatch (expected $expectedBytes, got ${buf.byteLength}).").asThrowable()
    onReceivedBytes?.invoke(buf.byteLength)
    return buf
}

internal suspend fun GateState.fetchVerifiedAssetBytes(url: String, cache: String = "default", signal: JsAbortSignal? = null, onReceivedBytes: ((Int) -> Unit)? = null): JsArrayBuffer {
    val valid = assetsByUrl[url]?.takeIf { isPageStaticObject(it) && verifiedModel() } ?: throw JsError("Invalid static asset metadata").asThrowable()
    suspend fun download(target: String, timeoutMs: Int): JsArrayBuffer {
        val init = json("mode" to "cors", "credentials" to "omit", "redirect" to "error", "cache" to cache, "referrerPolicy" to "strict-origin").apply { combineSignals(signal, timeoutSignalOrNull(timeoutMs))?.let { this["signal"] = it } }
        val resp = fetch(target, init).await()
        if (!isDirectOk(resp, target) || resp.body == null || !mimeMatches(headerGet(resp, "Content-Type"), valid.mime)) {
            cancelBody(resp)
            throw JsError("Unexpected ${valid.path} response (HTTP ${resp.status})").asThrowable()
        }
        return readExactBytes(resp, valid.path, valid.bytes.toInt(), valid.sha256, signal, onReceivedBytes).also { if (signal?.aborted == true) signal.throwIfAborted() }
    }
    val isMermaid = valid.role == "mermaid-engine"
    val origin = staticOrigin
    if (origin != null && !isControlledByOwnScope()) {
        try { return download("$origin/web/${valid.sha256}/${valid.path}", if (isMermaid) 4_000 else 30_000) } catch (e: Throwable) {
            if (signal?.aborted == true) throw e
            onReceivedBytes?.invoke(0)
        }
    }
    return download(url, if (isMermaid) 10_000 else 60_000)
}

internal fun GateState.fetchFontBytes(url: String, expectedDecodedBytes: Int, strictExpectedBytes: Boolean, cacheReload: Boolean, signal: JsAbortSignal?, onReceivedBytes: ((Int) -> Unit)?): Promise<JsArrayBuffer>? {
    if (!isProductionManifest) return if (assetMode == "production" || manifestCorrupted) Promise.reject(JsError("Invalid production shell manifest.").asThrowable()) else null
    return jsPromise {
        checkNotAborted(signal)
        val asset = assetsByUrl[url]?.takeIf { it.mime == "font/ttf" && (isStartupSwAsset(it) || isLazySwAsset(it)) } ?: throw JsError("Invalid font asset metadata: $url").asThrowable()
        val assetBytes = asset.bytes.toInt()
        if (strictExpectedBytes && expectedDecodedBytes > 0 && assetBytes != expectedDecodedBytes) throw JsRangeError("$url: Font length mismatch (expected $expectedDecodedBytes, manifest $assetBytes).").asThrowable()
        val cacheMode = if (cacheReload) "reload" else "default"
        if (!isControlledByOwnScope()) return@jsPromise fetchVerifiedAssetBytes(url, cacheMode, signal, onReceivedBytes)
        if (!cacheReload) {
            try {
                val objCache: Any? = openCacheIfExists(cacheNames.objects)
                val cached = if (objCache != null) callMethod(objCache, "match", url).unsafeCast<Promise<JsResponse?>>().await() else null
                if (cached != null) {
                    val buf = cached.arrayBuffer().await()
                    checkNotAborted(signal)
                    if (buf.byteLength != assetBytes || buf.byteLength <= 0) throw JsRangeError("$url: Cached font length mismatch (expected $assetBytes, got ${buf.byteLength}).").asThrowable()
                    onReceivedBytes?.invoke(buf.byteLength)
                    return@jsPromise buf
                }
            } catch (err: Throwable) {
                if (errorNameOf(err) == "AbortError" || (err as Any?) is JsRangeError) throw err
            }
        }
        val resp = sameOriginGet(url, signal = signal, cache = cacheMode).await()
        if (!isDirectOk(resp, url)) {
            val reqId = headerGet(resp, "X-Request-Id")
            cancelBody(resp)
            throw JsError("$url: HTTP ${resp.status}${if (!reqId.isNullOrEmpty()) " requestId: $reqId" else ""}").asThrowable()
        }
        readExactBytes(resp, url, assetBytes, null, signal, onReceivedBytes)
    }
}

internal fun GateState.showWasmProgress() {
    if (authAdmitted && !appMounted && moduleFailure == null && startupWasms.size == 2) callBootGuard("showDownload", startupWasms.values.sumOf { it.loaded }, startupWasms.values.sumOf { it.bytes })
}

internal fun GateState.startupWasmBytes(url: String, asset: StartupWasmEntry): Promise<JsArrayBuffer> =
    asset.download ?: jsPromise {
        fetchVerifiedAssetBytes(url, if (isRecoveringEntry) "reload" else "default") { r ->
            asset.loaded = r
            showWasmProgress()
        }
    }.also { asset.download = it }

internal fun GateState.fetchStartupAsset(resource: Any, options: Any?): Promise<JsResponse> {
    fun passthrough() = if (options == null) fetch(resource) else fetch(resource, options.unsafeCast<Json>())
    if (startupWasms.size != 2 || (optStr(options, "method") ?: optStr(resource, "method") ?: "GET") != "GET") return passthrough()
    val raw = if (jsTypeOf(resource) == "string") resource.unsafeCast<String>() else optStr(resource, "href") ?: optStr(resource, "url")
    val url = raw?.let { tryOrNull { JsUrl(it, scopeHref).href } } ?: return passthrough()
    val asset = startupWasms[url] ?: return passthrough()
    if (asset.download != null || !isControlledByOwnScope()) return startupWasmBytes(url, asset).then { JsResponse(it, json("headers" to json("Content-Type" to "application/wasm"))) }
    val respPromise = fetch(resource, JsObject.assign(json(), options, json("credentials" to "omit", "redirect" to "error")).unsafeCast<Json>())
    if (jsTypeOf(JsReflect.get(jsGlobal, "TransformStream")) != "function") return respPromise
    val attempt = StartupWasmEntry(asset.bytes).also { startupWasms[url] = it }
    showWasmProgress()
    return respPromise.then { result ->
        if (!result.ok || !hasFn(result.body, "pipeThrough")) return@then result
        JsResponse(
            callMethod(
                result.body, "pipeThrough",
                JsTransformStream(json("transform" to { chunk: JsUint8Array, ctrl: dynamic ->
                    callMethod(ctrl, "enqueue", chunk)
                    if (startupWasms[url] === attempt) {
                        attempt.loaded += chunk.byteLength
                        showWasmProgress()
                    }
                })),
            ),
            result,
        )
    }
}

internal suspend fun GateState.importAppModule(): dynamic {
    val url = JsUrl(optStr(app?.dataset, "module") ?: throw JsError("Missing Kodex app module attribute").asThrowable(), scopeHref).href
    if (!isProductionManifest || isControlledByOwnScope()) return importModule(url).await()
    if (startupWasms.size != 2 || url != optStr(resolveAssetMeta("kodex-web.js"), "url")) throw JsError("Invalid Kodex startup assets").asThrowable()
    val conn = navigator?.connection
    if (conn == null || (optBool(conn, "saveData") != true && optStr(conn, "effectiveType") !in setOf("slow-2g", "2g"))) {
        for ((k, a) in startupWasms) startupWasmBytes(k, a).catch { Unit }
    }
    val blobUrl = JsUrl.createObjectURL(JsBlob(arrayOf(fetchVerifiedAssetBytes(url, if (isRecoveringEntry) "reload" else "default")), json("type" to "text/javascript")))
    return try { importModule(blobUrl).await() } finally { JsUrl.revokeObjectURL(blobUrl) }
}

private class MermaidInfo(val url: String, val bytes: Int, val sha256: String)

internal suspend fun GateState.readMermaidEngine(): JsArrayBuffer {
    val subtle = cryptoSubtle()
    val asset = when {
        !hasFn(subtle, "digest") -> null
        assetMode == "development" && !isProductionManifest && !manifestCorrupted -> {
            val resp = sameOriginGet(JsUrl("kodex-mermaid.dev.json", scopeHref)).await()
            if (!resp.ok) null else {
                val d = resp.json().await()
                val b = optInt(d, "bytes")
                val s = optStr(d, "sha256")
                if (b != null && b > 0 && isHex64(s)) MermaidInfo(JsUrl(MERMAID_PATH, scopeHref).href, b, s!!) else null
            }
        }
        assetMode == "production" && isProductionManifest -> assetsByPath[MERMAID_PATH]?.takeIf { isPageStaticObject(it) && verifiedModel() }
            ?.let { e -> canonicalAssetUrl(e.url, scopeHref)?.let { MermaidInfo(it, e.bytes.toInt(), e.sha256) } }
        else -> null
    } ?: throw JsError("Missing or invalid Mermaid asset metadata").asThrowable()
    suspend fun isValid(buf: JsArrayBuffer) = buf.byteLength == asset.bytes && sha256Hex(buf) == asset.sha256
    suspend fun readCached(): JsArrayBuffer? = if (!isProductionManifest) null else tryOrNull {
        val objCache: Any? = openCacheIfExists(cacheNames.objects)
        val resp = if (objCache != null) callMethod(objCache, "match", asset.url).unsafeCast<Promise<JsResponse?>>().await() else null
        if (resp != null && resp.status == 200) resp.arrayBuffer().await() else null
    }
    suspend fun fetchFresh(cache: String): JsArrayBuffer {
        if (isProductionManifest) return fetchVerifiedAssetBytes(asset.url, cache)
        val resp = sameOriginGet(asset.url, signal = timeoutSignalOrNull(10_000), cache = cache).await()
        if (resp.status != 200) throw JsError("Mermaid HTTP ${resp.status}").asThrowable()
        return readExactBytes(resp, MERMAID_PATH, asset.bytes, asset.sha256)
    }
    var buffer = readCached()
    val warm = swWarmPromise
    if (buffer == null && warm != null) {
        waitBriefly(warm)
        buffer = readCached()
    }
    if (buffer == null) return fetchFresh("default")
    if (isValid(buffer)) return buffer
    val repaired = requestAssetRepair(asset.url)
    buffer = if (optBool(repaired, "repaired") == true && optBool(repaired, "reloadDirect") != true) readCached() ?: return fetchFresh("default")
    else return fetchFresh("reload")
    if (!isValid(buffer)) throw nativeErrorWithCode("Mermaid integrity check failed", "INTEGRITY").asThrowable()
    return buffer
}

internal fun GateState.loadMermaidEngine(): Promise<JsArrayBuffer> = jsPromise {
    val active = mermaidLoad ?: jsPromise { try { readMermaidEngine() } finally { mermaidLoad = null } }.also { mermaidLoad = it }
    try { active.await().slice(0) } catch (cause: Throwable) {
        if (jsTypeOf(cause) == "object" && JsReflect.get(cause, "code") == "INTEGRITY") throw cause
        throw nativeErrorWithCode("Mermaid engine unavailable", "ASSET_UNAVAILABLE", cause).asThrowable()
    }
}
