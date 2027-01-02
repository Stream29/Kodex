package io.github.stream29.kodex.app.browserboot

import kotlin.js.JSON
import kotlin.js.Json
import kotlin.js.Promise
import kotlin.js.json
import kotlin.js.jsTypeOf
import kotlin.js.unsafeCast
import kotlin.math.ceil
import kotlin.math.floor

private const val PROGRESS_DELAY_MS: Int = 300
private const val SW_RECOVERY_TIMEOUT_MS: Int = 400
private const val BYTES_PER_MIB: Double = 1048576.0

public actual fun main() {
    val doc = BootGlobal.document ?: return
    when {
        doc.getElementById("kodex-admin-boot") != null -> initAdminBoot(doc)
        doc.getElementById("kodex-boot-fallback") != null -> initWebBootGuard(doc)
        doc.getElementById("offline-retry") != null -> initOfflineRetryBoot(doc)
    }
}

private fun initAdminBoot(doc: BootDocument) {
    val boot = doc.getElementById("kodex-admin-boot")
    val app = doc.getElementById("kodex-admin-app")
    val messageEl = doc.getElementById("kodex-admin-boot-message")
    val reloadEl = doc.getElementById("kodex-admin-boot-reload")
    var mounted = false

    fun showError(text: String?) {
        if (mounted || boot == null || messageEl == null) return
        boot.hidden = false
        messageEl.setAttribute("role", "alert")
        messageEl.setAttribute("data-error", "true")
        messageEl.textContent = if (!text.isNullOrEmpty()) text else "无法加载管理控制台脚本，请检查网络或刷新重试。"
        reloadEl?.hidden = false
    }

    val docErrorListener: (BootEvent) -> Unit = { event ->
        if (event.target?.id == "kodex-admin-script") {
            showError("未能加载 kodex-admin-web.js，请确认静态资源已正确嵌入或挂载。")
        }
    }
    doc.addEventListener("error", docErrorListener, true)

    val win = BootGlobal.window
    val winErrorListener: (BootEvent) -> Unit = { event ->
        val msg = event.message
        if (!mounted && !msg.isNullOrEmpty()) showError("初始化失败：$msg")
    }
    val rejectionListener: (BootEvent) -> Unit = { event ->
        if (!mounted) {
            showError("启动异常：${extractRejectionReason(event.reason) ?: "未知错误"}")
        }
    }
    if (win != null) {
        win.addEventListener("error", winErrorListener)
        win.addEventListener("unhandledrejection", rejectionListener)
        onPageHide(win) { persisted ->
            if (!persisted) {
                doc.removeEventListener("error", docErrorListener, true)
                win.removeEventListener("error", winErrorListener)
                win.removeEventListener("unhandledrejection", rejectionListener)
            }
        }
    }

    BootGlobal.__kodexAdminBoot = BootObject.freeze(
        json(
            "markMounted" to {
                mounted = true
                boot?.hidden = true
                app?.hidden = false
            },
            "showError" to { rawText: Any? -> showError(coerceNonEmptyText(rawText)) },
        ),
    )
}

private fun initWebBootGuard(doc: BootDocument) {
    val fallback = doc.getElementById("kodex-boot-fallback")
    val messageEl = doc.getElementById("boot-fallback-message")
    val progress = doc.getElementById("boot-fallback-progress")
    val size = doc.getElementById("boot-fallback-size")
    val reloadLink = doc.getElementById("boot-fallback-reload")
    val loc = BootGlobal.location ?: return

    val currentUrl = BootUrl(loc.href)
    val isRecovering = currentUrl.searchParams.get("kodex-recover") == "1"
    val hasDevice = currentUrl.searchParams.has("device")
    val recoveryUrl = BootUrl(loc.href)
    if (recoveryUrl.pathname.endsWith("/invite")) recoveryUrl.hash = ""
    recoveryUrl.searchParams.set("kodex-recover", "1")
    if (reloadLink != null) reloadLink.href = recoveryUrl.href

    var gateReady = false
    var gateVisible = false
    var appMounted = false
    var moduleFailed = false
    var recoveryAttempted = false
    var progressAt: Double? = null
    var progressTimer: Int? = null
    var downloadLoaded: Double? = null
    var downloadTotal: Double? = null
    var frameId: Int? = null

    fun nowMs(): Double = BootGlobal.performance?.now() ?: 0.0

    fun paintDownload() {
        frameId = null
        val loaded = downloadLoaded ?: return
        val total = downloadTotal ?: return
        if (!loaded.isFinite() || !total.isFinite() || total <= 0.0) return
        if (progressTimer != null || appMounted || moduleFailed || gateVisible) return
        if (progress == null || size == null) return
        val ratio = 100.0 * loaded / total
        val percent = floor(ratio).toInt()
        val text = "${toFixedTenths(loaded / BYTES_PER_MIB)} MB / ${toFixedTenths(total / BYTES_PER_MIB)} MB ($percent%)"
        progress.style.setProperty("--loaded", "$ratio%")
        if (size.textContent != text) {
            size.textContent = text
            progress.setAttribute("aria-valuenow", percent.toString())
            progress.setAttribute("aria-valuetext", text)
        }
        size.hidden = false
        progress.hidden = false
    }

    fun showDownload(loaded: Double, total: Double) {
        if (appMounted || moduleFailed || gateVisible || !loaded.isFinite() || !total.isFinite() || total <= 0.0) return
        val prevLoaded = downloadLoaded
        if (messageEl != null && (prevLoaded == null || (prevLoaded == total) != (loaded == total))) {
            messageEl.textContent = if (loaded == total) "Initializing renderer…" else "Loading WebAssembly…"
        }
        downloadLoaded = loaded
        downloadTotal = total
        if (progressTimer == null && frameId == null) {
            if (hasBootFunction(BootGlobal, "requestAnimationFrame")) {
                frameId = BootGlobal.requestAnimationFrame { paintDownload() }
            } else {
                paintDownload()
            }
        }
    }

    fun showLoading(message: String? = null) {
        if (appMounted || moduleFailed) return
        gateVisible = false
        fallback?.hidden = false
        if (!message.isNullOrEmpty() && messageEl != null) {
            messageEl.setAttribute("role", "status")
            messageEl.textContent = message
        }
        if (progressAt != null) return
        progressAt = nowMs() + PROGRESS_DELAY_MS.toDouble()
        progressTimer = BootGlobal.setTimeout({ progressTimer = null; paintDownload() }, PROGRESS_DELAY_MS)
    }

    fun stopProgress() {
        progressTimer?.let { BootGlobal.clearTimeout(it) }
        progressTimer = null
        frameId?.let { id -> if (hasBootFunction(BootGlobal, "cancelAnimationFrame")) BootGlobal.cancelAnimationFrame(id) }
        frameId = null
        downloadLoaded = null
        downloadTotal = null
        size?.hidden = true
        progress?.hidden = true
        if (gateVisible) progressAt = null
    }

    showLoading()

    fun showFallbackError(text: String?) {
        if (fallback == null || appMounted) return
        stopProgress()
        fallback.hidden = false
        if (messageEl != null) {
            messageEl.setAttribute("role", "alert")
            messageEl.textContent = if (!text.isNullOrEmpty()) text else "Could not start Kodex."
        }
    }

    fun recoverOnce(reason: String?, badAssetUrl: String?): Boolean {
        if (isRecovering || hasDevice || appMounted || recoveryAttempted || !hasBootFunction(loc, "replace")) return false
        recoveryAttempted = true
        val navigate = { if (!appMounted) loc.replace(recoveryUrl.href) }
        val controller = BootGlobal.navigator?.serviceWorker?.controller
        if (controller == null) {
            navigate()
            return true
        }
        notifySwRevalidate(doc, controller, reason ?: "boot-recovery", badAssetUrl).then({ navigate() }, { navigate() })
        return true
    }

    fun handleEarlyFailure(reason: String, diagnostic: String?, badAssetUrl: String?) {
        if (appMounted || gateVisible) return
        if (!recoverOnce(reason, badAssetUrl)) {
            showFallbackError(diagnostic ?: "Could not load Kodex. Reload to try again.")
        }
    }

    val docErrorListener: (BootEvent) -> Unit = { event ->
        val target = event.target
        if (target != null && target.id == "kodex-gate-script") {
            handleEarlyFailure("gate-script-error", "Could not load Kodex sign-in script.", optionalNonEmptyString(target.src))
        }
    }
    doc.addEventListener("error", docErrorListener, true)

    val win = BootGlobal.window
    val winErrorListener: (BootEvent) -> Unit = { event ->
        if (!gateReady) {
            val src = event.filename ?: ""
            if (src.isEmpty() || "browser-auth.js" in src) {
                handleEarlyFailure("gate-runtime-error", "Could not initialize Kodex.", null)
            }
        }
    }
    if (win != null) {
        win.addEventListener("error", winErrorListener)
        onPageHide(win) { persisted ->
            stopProgress()
            if (!persisted) {
                doc.removeEventListener("error", docErrorListener, true)
                win.removeEventListener("error", winErrorListener)
            }
        }
    }

    BootGlobal.__kodexBootGuard = BootObject.freeze(
        json(
            "isRecovering" to { isRecovering },
            "hasDevice" to { hasDevice },
            "state" to {
                json(
                    "gateReady" to gateReady,
                    "gateVisible" to gateVisible,
                    "appMounted" to appMounted,
                    "moduleFailed" to moduleFailed,
                    "isRecovering" to isRecovering,
                )
            },
            "showLoading" to { rawMessage: Any? -> showLoading(coerceNonEmptyText(rawMessage)) },
            "showDownload" to { rawLoaded: Any?, rawTotal: Any? ->
                if (jsTypeOf(rawLoaded) == "number" && jsTypeOf(rawTotal) == "number") {
                    showDownload(rawLoaded.unsafeCast<Double>(), rawTotal.unsafeCast<Double>())
                }
            },
            "remainingProgressDelayMs" to {
                val remaining = ceil((progressAt ?: 0.0) - nowMs())
                if (remaining > 0.0) remaining else 0.0
            },
            "markGateReady" to { gateReady = true },
            "markGateVisible" to {
                gateReady = true
                gateVisible = true
                stopProgress()
                fallback?.hidden = true
            },
            "markModuleFailure" to { rawDiagnostic: Any? ->
                moduleFailed = true
                if (!gateVisible && !appMounted) {
                    showFallbackError(coerceNonEmptyText(rawDiagnostic) ?: "Could not start Kodex.")
                }
            },
            "markAppMounted" to {
                gateReady = true
                gateVisible = false
                appMounted = true
                stopProgress()
                fallback?.hidden = true
            },
            "recoverOnce" to { rawReason: Any?, _: Any?, rawBadAssetUrl: Any? ->
                recoverOnce(coerceNonEmptyText(rawReason), optionalNonEmptyString(rawBadAssetUrl))
            },
            "showFallbackError" to { rawText: Any? -> showFallbackError(coerceNonEmptyText(rawText)) },
        ),
    )
}

private fun initOfflineRetryBoot(doc: BootDocument) {
    val retryButton = doc.getElementById("offline-retry") ?: return
    val loc = BootGlobal.location ?: return
    val reloadHandler: (BootEvent) -> Unit = { _ -> loc.reload() }
    retryButton.addEventListener("click", reloadHandler)
    val win = BootGlobal.window ?: return
    win.addEventListener("online", reloadHandler, json("once" to true))
    onPageHide(win) { persisted ->
        if (!persisted) {
            retryButton.removeEventListener("click", reloadHandler)
            win.removeEventListener("online", reloadHandler)
        }
    }
}

private fun postSwMessageWithReply(controller: BootServiceWorker, message: Json, timeoutMs: Int): Promise<Unit> {
    if (!hasBootFunction(controller, "postMessage")) return Promise.resolve(Unit)
    if (jsTypeOf(BootGlobal.MessageChannel) != "function") {
        try { controller.postMessage(message) } catch (_: Throwable) {}
        return Promise.resolve(Unit)
    }
    return Promise { resolve, _ ->
        var settled = false
        var channel: BootMessageChannel? = null
        var timerId: Int? = null
        fun finish() {
            if (settled) return
            settled = true
            timerId?.let { BootGlobal.clearTimeout(it) }
            channel?.port1?.let { port ->
                port.onmessage = null
                port.onmessageerror = null
                try { port.close() } catch (_: Throwable) {}
            }
            resolve(Unit)
        }
        timerId = BootGlobal.setTimeout({ finish() }, timeoutMs)
        try {
            val created = BootMessageChannel()
            channel = created
            created.port1.onmessage = { finish() }
            created.port1.onmessageerror = { finish() }
            controller.postMessage(message, arrayOf(created.port2))
        } catch (_: Throwable) {
            try { channel?.port2?.close() } catch (_: Throwable) {}
            finish()
        }
    }
}

private fun readEmbeddedRelease(doc: BootDocument): String? = try {
    val raw = doc.getElementById("kodex-shell-manifest")?.textContent?.trim()
    val parsed = if (raw.isNullOrEmpty() || raw == "{}") null else JSON.parse<Any?>(raw)
    val release = if (parsed != null && jsTypeOf(parsed) == "object") parsed.unsafeCast<Json>()["release"] else null
    if (release is String && isHex64(release)) release else null
} catch (_: Throwable) {
    null
}

private fun notifySwRevalidate(
    doc: BootDocument,
    controller: BootServiceWorker,
    reason: String,
    badAssetUrl: String?,
): Promise<Unit> = try {
    val currentRelease = readEmbeddedRelease(doc)
    val revalidate = {
        val msg = json("type" to "revalidate-release", "reason" to reason, "currentRelease" to currentRelease)
        postSwMessageWithReply(controller, msg, SW_RECOVERY_TIMEOUT_MS)
    }
    if (badAssetUrl.isNullOrEmpty()) {
        revalidate()
    } else {
        Promise { resolve, _ ->
            val inv = postSwMessageWithReply(controller, json("type" to "invalidate-asset", "url" to badAssetUrl), SW_RECOVERY_TIMEOUT_MS)
            val next = { revalidate().then({ resolve(Unit) }, { resolve(Unit) }); Unit }
            inv.then({ next() }, { next() })
        }
    }
} catch (_: Throwable) {
    Promise.resolve(Unit)
}

private fun coerceNonEmptyText(raw: Any?): String? {
    if (raw == null) return null
    if (raw is String) return raw.ifEmpty { null }
    if (raw is Boolean && !raw) return null
    if (raw is Number) {
        val num = raw.toDouble()
        if (num == 0.0 || num.isNaN()) return null
    }
    return try { bootJsString(raw).ifEmpty { null } } catch (_: Throwable) { null }
}

private fun extractRejectionReason(reason: Any?): String? {
    if (reason == null) return null
    val type = jsTypeOf(reason)
    if (type == "object" || type == "function") {
        val msg = coerceNonEmptyText(reason.unsafeCast<Json>()["message"])
        if (msg != null) return msg
    }
    return coerceNonEmptyText(reason)
}
