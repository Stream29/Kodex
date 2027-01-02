package io.github.stream29.kodex.app.ui.compose

// Only the random 24-byte nonce and compiled `:app-web-diagram` classic bundle are placed in the srcdoc.
// Sanitized SVG output and viewport constants arrive exclusively over the private MessagePort.
internal fun buildMermaidViewerSrcdoc(nonce: String): String = buildString(EmbeddedMermaidDiagramScript.length + 640) {
    append("<!doctype html><html><head><meta charset=\"utf-8\">\n")
    append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'nonce-")
    append(nonce)
    append("'; style-src 'unsafe-inline'; img-src 'none'; connect-src 'none'; font-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'\">\n")
    append("<style>\n")
    append("html,body{margin:0;width:100%;height:100%;overflow:hidden;touch-action:none;user-select:none;cursor:grab;font-family:system-ui,sans-serif}\n")
    append("body:active{cursor:grabbing}\n")
    append("main{position:absolute;left:0;top:0;transform-origin:0 0;pointer-events:none;overflow:hidden}\n")
    append("</style></head><body><main></main><script nonce=\"")
    append(nonce)
    append("\" data-kodex-diagram=\"viewer\">\n")
    append(EmbeddedMermaidDiagramScript)
    append("\n</script></body></html>\n")
}
