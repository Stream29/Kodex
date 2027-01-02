package io.github.stream29.kodex.app.web.gate
import kotlin.js.Promise
internal fun gateModuleUrl(): String = js("import.meta.url")
internal fun importModule(url: String): Promise<dynamic> = js("import(url)")
