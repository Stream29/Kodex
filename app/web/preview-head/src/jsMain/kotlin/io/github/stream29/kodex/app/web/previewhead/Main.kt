package io.github.stream29.kodex.app.web.previewhead

private external interface PreviewAttrs {
    val length: Int
    fun item(index: Int): Any?
}

private external interface PreviewNode {
    val attributes: PreviewAttrs
    val previousElementSibling: PreviewNode?
    val parentNode: PreviewNode?
    val content: PreviewNode?
    val firstElementChild: PreviewNode?
    fun removeAttributeNode(attr: Any): Any
    fun setAttributeNode(attr: Any): Any?
    fun remove()
}

@JsName("document")
private external object PreviewDocument {
    val currentScript: PreviewNode?
}

public actual fun main() {
    val script = PreviewDocument.currentScript ?: return
    val template = script.previousElementSibling
    val head = script.parentNode
    val content = template?.content
    if (template != null && content != null) {
        val carrier = content.firstElementChild
        if (head != null && carrier != null) {
            while (carrier.attributes.length > 0) {
                val attr = carrier.attributes.item(0) ?: break
                carrier.removeAttributeNode(attr)
                head.setAttributeNode(attr)
            }
        }
        template.remove()
    }
    script.remove()
}
