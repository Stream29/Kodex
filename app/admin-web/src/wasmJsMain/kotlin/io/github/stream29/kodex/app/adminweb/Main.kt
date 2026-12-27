@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.ui.window.ComposeViewport
import io.github.stream29.kodex.app.ui.browser.BrowserTheme
import kotlinx.browser.document
import org.w3c.dom.HTMLElement

@JsFun("() => globalThis.__kodexAdminBoot?.markMounted?.()")
private external fun markAdminBootMounted()

public actual fun main(args: Array<String>) {
    val container = document.getElementById("kodex-admin-app") as? HTMLElement
        ?: error("Missing #kodex-admin-app mount container.")
    markAdminBootMounted()
    ComposeViewport(container) {
        BrowserTheme {
            AdminApp(GeneratedKodexApplicationVersion)
        }
    }
}
