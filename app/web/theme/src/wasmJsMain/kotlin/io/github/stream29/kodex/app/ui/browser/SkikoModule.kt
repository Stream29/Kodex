@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
@file:JsModule("./skiko.mjs")

package io.github.stream29.kodex.app.ui.browser

import kotlin.js.JsAny
import kotlin.js.JsModule
import kotlin.js.Promise

internal external val loadedWasm: JsAny
internal external val awaitSkiko: Promise<JsAny?>
