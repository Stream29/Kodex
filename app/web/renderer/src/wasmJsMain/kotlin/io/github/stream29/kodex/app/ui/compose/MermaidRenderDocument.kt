package io.github.stream29.kodex.app.ui.compose

// Only the random 24-byte nonce and compiled `:app-web-diagram` classic bundle are placed in the srcdoc.
// Diagram text and verified engine bytes travel exclusively over the private MessagePort.
internal fun buildMermaidRenderSrcdoc(nonce: String): String = buildString(EmbeddedMermaidDiagramScript.length + 512) {
    append("<!doctype html><html><head><meta charset=\"utf-8\">\n")
    append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'nonce-")
    append(nonce)
    append("'; style-src 'unsafe-inline'; img-src data:; connect-src 'none'; font-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'\">\n")
    append("<style>html,body{margin:0;width:1024px;font-family:system-ui,sans-serif}</style>\n")
    append("</head><body><script nonce=\"")
    append(nonce)
    append("\" data-kodex-diagram=\"render\">\n")
    append(EmbeddedMermaidDiagramScript)
    append("\n</script></body></html>\n")
}
