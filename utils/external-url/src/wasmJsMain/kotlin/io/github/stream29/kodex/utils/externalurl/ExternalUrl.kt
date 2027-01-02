@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.externalurl

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.w3c.dom.Window
import org.w3c.dom.url.URL

@JsName("globalThis")
private external object ExternalUrlGlobalThis : JsAny {
    val window: Window?
}

@JsName("Reflect")
private external object ExternalUrlReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
private external class ExternalUrlJsFunction : JsAny

@JsName("Object")
private external object ExternalUrlObjectStatics : JsAny {
    @JsName("is")
    fun isSame(a: JsAny?, b: JsAny?): Boolean
}

@OptIn(ExperimentalWasmJsInterop::class)
internal interface BrowserExternalUrlHost {
    fun parseHttpOrHttps(url: String): String?
    fun openBlankTab(): BrowserTabHandle?
}

@OptIn(ExperimentalWasmJsInterop::class)
internal interface BrowserTabHandle {
    fun clearOpener(): Boolean
    fun navigate(url: String)
    fun closeQuietly()
}

private object DomBrowserExternalUrlHost : BrowserExternalUrlHost {
    override fun parseHttpOrHttps(url: String): String? = try {
        val parsed = URL(url)
        if (parsed.protocol != "http:" && parsed.protocol != "https:") null else parsed.href
    } catch (_: Throwable) {
        null
    }

    override fun openBlankTab(): BrowserTabHandle? {
        return try {
            val win = ExternalUrlGlobalThis.window ?: return null
            if (ExternalUrlReflect.get(win, "open") !is ExternalUrlJsFunction) return null
            val opened = win.open("", "_blank") ?: return null
            DomBrowserTabHandle(opened)
        } catch (_: Throwable) {
            null
        }
    }
}

@OptIn(ExperimentalWasmJsInterop::class)
private class DomBrowserTabHandle(
    private val tab: Window,
) : BrowserTabHandle {
    override fun clearOpener(): Boolean = try {
        tab.opener = null
        ExternalUrlObjectStatics.isSame(tab.opener, null)
    } catch (_: Throwable) {
        false
    }

    override fun navigate(url: String) {
        tab.location.replace(url)
    }

    override fun closeQuietly() {
        try {
            tab.close()
        } catch (_: Throwable) {
        }
    }
}

public actual suspend fun openExternalUrl(url: String): OpenExternalUrlResult =
    openExternalUrlInBrowser(url, DomBrowserExternalUrlHost)

internal suspend fun openExternalUrlInBrowser(
    url: String,
    host: BrowserExternalUrlHost,
): OpenExternalUrlResult {
    // Check cancellation synchronously without suspending so user activation reaches window.open.
    currentCoroutineContext().ensureActive()
    if (url.isBlank()) return OpenExternalUrlResult.Failed("The URL must not be blank.")
    if (url != url.trim() || url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
        return OpenExternalUrlResult.Failed("The browser only opens valid http:// or https:// URLs.")
    }
    val canonicalUrl = host.parseHttpOrHttps(url)
        ?: return OpenExternalUrlResult.Failed("The browser only opens valid http:// or https:// URLs.")
    val tab = host.openBlankTab()
        ?: return OpenExternalUrlResult.Failed("The browser blocked opening a new tab.")
    if (!tab.clearOpener()) {
        tab.closeQuietly()
        return OpenExternalUrlResult.Failed("The browser could not isolate the new tab.")
    }
    return try {
        tab.navigate(canonicalUrl)
        OpenExternalUrlResult.Started
    } catch (_: Throwable) {
        tab.closeQuietly()
        OpenExternalUrlResult.Failed("The browser could not open the URL.")
    }
}
