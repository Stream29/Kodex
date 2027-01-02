package io.github.stream29.kodex.app.web.diagram

import kotlin.math.*

private data class ViewerVer(val gen: Double, val seq: Double, val bg: String)
private data class ViewerPt(val x: Double, val y: Double)
private class ViewerSurfaceHolder {
    var layer: DiagramNode? = null
    var shadow: DiagramNode? = null
}
private fun positiveOr(v: Double?, fallback: Double): Double = if (v != null && v.isFinite() && v > 0.0) v else fallback

internal fun startDiagramViewer() {
    val stage = diagramDocument.querySelector("main") ?: return
    val surface = ViewerSurfaceHolder()
    addEventListener("click", { e ->
        if (e.target?.closest("a,area") != null || e.composedPath().any { it?.localName == "a" || it?.localName == "area" }) {
            e.preventDefault()
        }
    }, true)

    lateinit var attach: (DiagramEvent) -> Unit
    attach = { event ->
        val init = event.data
        val initGen = init?.viewerGen
        val initSeq = init?.renderSeq
        val initBg = init?.themeBg
        if (event.source === diagramWindow.parent && init?.type == "attach" &&
            initGen != null && initSeq != null && initBg != null &&
            JsNumberObj.isSafeInteger(initGen) && JsNumberObj.isSafeInteger(initSeq) && event.ports.size == 1
        ) {
            removeEventListener("message", attach)
            val minScale = positiveOr(init.minScale, 0.05)
            val maxScale = positiveOr(init.maxScale, 32.0)
            val stepFactor = positiveOr(init.stepFactor, 1.25)
            val wheelDecay = positiveOr(init.wheelDecay, 500.0)
            val minUsable = positiveOr(init.minUsableViewportCssPx, 16.0)
            val wheelLinePx = positiveOr(init.wheelLinePx, 16.0)
            val port = event.ports[0]
            val pointers = linkedMapOf<Int, ViewerPt>()
            var current = ViewerVer(initGen, initSeq, initBg)
            var shown = 0.0
            var visible = false
            var fit = true
            var scale = 1.0
            var x = 0.0
            var y = 0.0
            var w = 0.0
            var h = 0.0
            var vw: Double? = null
            var vh: Double? = null
            var showId: Double? = null
            var reported: Boolean? = null

            fun send(type: String, ver: ViewerVer = current, extra: (DiagramPortMsg) -> Unit = {}) {
                port.postMessage(plainObj<DiagramPortMsg> { m ->
                    m.type = type
                    m.viewerGen = ver.gen
                    m.renderSeq = ver.seq
                    m.themeBg = ver.bg
                    m.scale = scale
                    if (type == "viewerError") m.code = "INVALID_OUTPUT"
                    extra(m)
                })
            }
            fun usable(): Boolean = visible && diagramWindow.innerWidth > minUsable && diagramWindow.innerHeight > minUsable
            fun release() {
                diagramDocument.body?.let { b -> pointers.keys.forEach { if (b.hasPointerCapture(it)) b.releasePointerCapture(it) } }
                pointers.clear()
            }
            fun paint() {
                if (!usable() || shown <= 0.0) return
                val iw = diagramWindow.innerWidth
                val ih = diagramWindow.innerHeight
                if (fit) {
                    scale = min(iw / w, ih / h)
                    x = (iw - w * scale) / 2.0
                    y = (ih - h * scale) / 2.0
                } else if (vw != null && vw != 0.0 && vh != null) {
                    x += (iw - vw!!) / 2.0
                    y += (ih - vh!!) / 2.0
                }
                vw = iw
                vh = ih
                stage.style.transform = "translate(${x}px,${y}px) scale($scale)"
            }
            fun transform(nextRaw: Double, ax: Double, ay: Double, bx: Double = ax, by: Double = ay) {
                if (!usable() || shown <= 0.0 || !nextRaw.isFinite() || nextRaw <= 0.0 || !scale.isFinite() || scale <= 0.0 ||
                    !ax.isFinite() || !ay.isFinite() || !bx.isFinite() || !by.isFinite()
                ) return
                fit = false
                val next = max(min(minScale, scale), min(max(maxScale, scale), nextRaw))
                x = bx + (x - ax) * next / scale
                y = by + (y - ay) * next / scale
                scale = next
                paint()
            }
            fun reportViewport() {
                if (!visible || shown <= 0.0) return
                val value = usable()
                if (reported == value) return
                reported = value
                send("viewport") { m ->
                    m.showId = showId
                    m.usable = value
                    m.scale = null
                }
            }
            fun repaint() {
                if (!usable() || (vw != null && vh != null && (diagramWindow.innerWidth != vw || diagramWindow.innerHeight != vh))) release()
                paint()
            }
            val resize = DiagramResizeObserver {
                reportViewport()
                repaint()
            }
            fun observeShown() {
                if (!visible || shown <= 0.0) return
                resize.disconnect()
                diagramDocument.body?.let(resize::observe)
                reported = null
                reportViewport()
            }
            addEventListener("wheel", { e: DiagramEvent ->
                e.preventDefault()
                if (usable() && shown > 0.0 && e.deltaY.isFinite() && e.deltaY != 0.0) {
                    val unit = when (e.deltaMode) {
                        1 -> wheelLinePx
                        2 -> diagramWindow.innerHeight
                        else -> 1.0
                    }
                    transform(scale * exp(-e.deltaY * unit / wheelDecay), e.clientX, e.clientY)
                }
            }, plainObj<DiagramFlagOpt> { it.passive = false })
            fun gesture(): Triple<Double, Double, Double> {
                val it = pointers.values.iterator()
                val a = it.next()
                val b = if (it.hasNext()) it.next() else a
                return Triple((a.x + b.x) / 2.0, (a.y + b.y) / 2.0, hypot(a.x - b.x, a.y - b.y))
            }
            addEventListener("pointerdown") { e ->
                if (usable() && e.button == 0 && pointers.size < 2) {
                    diagramDocument.body?.setPointerCapture(e.pointerId)
                    pointers[e.pointerId] = ViewerPt(e.clientX, e.clientY)
                }
            }
            addEventListener("pointermove") { e ->
                if (e.pointerId !in pointers) return@addEventListener
                val (ax, ay, a) = gesture()
                pointers[e.pointerId] = ViewerPt(e.clientX, e.clientY)
                val (bx, by, b) = gesture()
                if (ax != bx || ay != by || a != b) transform(if (a != 0.0 && b != 0.0) scale * b / a else scale, ax, ay, bx, by)
            }
            val dropPtr: (DiagramEvent) -> Unit = { pointers.remove(it.pointerId) }
            addEventListener("pointerup", dropPtr)
            addEventListener("lostpointercapture", dropPtr)
            val dropAll: (DiagramEvent) -> Unit = { release() }
            addEventListener("pointercancel", dropAll)
            addEventListener("blur", dropAll)
            addEventListener("pagehide", dropAll)
            addEventListener("keydown", { e ->
                if (usable() && e.key == "Escape" && !e.isComposing && e.keyCode != 229) {
                    e.preventDefault()
                    if (!e.repeat && !e.shiftKey && !e.ctrlKey && !e.altKey && !e.metaKey) send("requestClose")
                }
            }, true)
            port.onmessage = { msg ->
                val v = msg.data
                val seq = v?.renderSeq
                if (v != null && v.viewerGen == initGen && seq != null && JsNumberObj.isSafeInteger(seq) && seq >= shown) {
                    when (v.type) {
                        "setVisible" -> {
                            val was = visible
                            visible = v.visible == true
                            showId = v.showId
                            if (!visible) {
                                resize.disconnect()
                                release()
                            } else if (!was && shown > 0.0) {
                                repaint()
                                observeShown()
                            }
                        }
                        "display" -> if (seq > shown) {
                            val ver = ViewerVer(initGen, seq, v.themeBg ?: current.bg)
                            try {
                                val image = verifyPassiveSvg(v.svg ?: throw DiagramError("INVALID_OUTPUT"))
                                val layer = diagramDocument.createElement("div")
                                layer.style.cssText = "display:block;width:${image.width}px;height:${image.height}px;overflow:hidden;pointer-events:none;user-select:none"
                                val shadow = layer.attachShadow(plainObj { it.mode = "closed" })
                                shadow.appendChild(image.node)
                                diagramDocument.documentElement?.style?.backgroundColor = ver.bg
                                stage.style.width = "${image.width}px"
                                stage.style.height = "${image.height}px"
                                stage.replaceChildren(layer)
                                surface.layer = layer
                                surface.shadow = shadow
                                w = image.width
                                h = image.height
                                current = ver
                                shown = seq
                                repaint()
                                send("displayed")
                                observeShown()
                            } catch (_: Throwable) { send("viewerError", ver) }
                        }
                        "view" -> if (shown == seq && usable()) when (v.action) {
                            "fit" -> {
                                fit = true
                                paint()
                            }
                            "actual" -> transform(1.0, diagramWindow.innerWidth / 2.0, diagramWindow.innerHeight / 2.0)
                            "zoomIn" -> transform(scale * stepFactor, diagramWindow.innerWidth / 2.0, diagramWindow.innerHeight / 2.0)
                            "zoomOut" -> transform(scale / stepFactor, diagramWindow.innerWidth / 2.0, diagramWindow.innerHeight / 2.0)
                        }
                    }
                }
            }
            diagramDocument.documentElement?.style?.backgroundColor = initBg
            send("viewerReady")
        }
    }
    addEventListener("message", attach)
}
