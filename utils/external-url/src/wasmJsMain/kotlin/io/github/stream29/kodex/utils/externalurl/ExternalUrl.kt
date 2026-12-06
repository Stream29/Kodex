@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.externalurl

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    override fun parseHttpOrHttps(url: String): String? = parseBrowserHttpUrl(url)

    override fun openBlankTab(): BrowserTabHandle? {
        val raw = jsOpenBlankTab() ?: return null
        return DomBrowserTabHandle(raw)
    }
}

@OptIn(ExperimentalWasmJsInterop::class)
private class DomBrowserTabHandle(
    private val tab: JsAny,
) : BrowserTabHandle {
    override fun clearOpener(): Boolean = jsClearTabOpener(tab)
    override fun navigate(url: String) {
        jsNavigateTab(tab, url)
    }
    override fun closeQuietly() {
        jsCloseTabQuietly(tab)
    }
}

@OptIn(ExperimentalWasmJsInterop::class)
@JsFun(
    """(rawUrl) => {
        try {
            const parsed = new URL(rawUrl);
            if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
                return null;
            }
            return parsed.href;
        } catch (_) {
            return null;
        }
    }""",
)
private external fun parseBrowserHttpUrl(rawUrl: String): String?

@OptIn(ExperimentalWasmJsInterop::class)
@JsFun(
    """() => {
        try {
            if (typeof window === 'undefined' || typeof window.open !== 'function') {
                return null;
            }
            return window.open('', '_blank') || null;
        } catch (_) {
            return null;
        }
    }""",
)
private external fun jsOpenBlankTab(): JsAny?

@OptIn(ExperimentalWasmJsInterop::class)
@JsFun(
    """(tab) => {
        try {
            tab.opener = null;
            return tab.opener === null;
        } catch (_) {
            return false;
        }
    }""",
)
private external fun jsClearTabOpener(tab: JsAny): Boolean

@OptIn(ExperimentalWasmJsInterop::class)
@JsFun(
    """(tab, url) => {
        tab.location.replace(url);
    }""",
)
private external fun jsNavigateTab(tab: JsAny, url: String)

@OptIn(ExperimentalWasmJsInterop::class)
@JsFun(
    """(tab) => {
        try {
            tab.close();
        } catch (_) {}
    }""",
)
private external fun jsCloseTabQuietly(tab: JsAny)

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
