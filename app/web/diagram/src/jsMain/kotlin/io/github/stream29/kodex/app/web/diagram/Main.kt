package io.github.stream29.kodex.app.web.diagram

public actual fun main() {
    val script = diagramDocument.currentScript ?: return
    val mode = script.getAttribute("data-kodex-diagram")
    val nonce = script.nonce
    script.remove()
    when (mode) {
        "render" -> startDiagramRenderer(nonce)
        "viewer" -> startDiagramViewer()
    }
}
