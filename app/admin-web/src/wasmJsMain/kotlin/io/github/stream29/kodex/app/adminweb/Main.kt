@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.ui.window.ComposeViewport
import io.github.stream29.kodex.app.ui.browser.BrowserTheme
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlinx.browser.document
import org.w3c.dom.HTMLElement

private external interface AdminBootHandle : JsAny {
    fun markMounted()
}

@JsName("globalThis")
private external object AdminGlobalThis {
    val __kodexAdminBoot: AdminBootHandle?
}

public actual fun main(args: Array<String>) {
    val container = document.getElementById("kodex-admin-app") as? HTMLElement
        ?: error("Missing #kodex-admin-app mount container.")
    AdminGlobalThis.__kodexAdminBoot?.markMounted()
    ComposeViewport(container) {
        BrowserTheme {
            AdminApp(GeneratedKodexApplicationVersion)
        }
    }
}
