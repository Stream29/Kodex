package io.github.stream29.kodex.app.web.diagram

import kotlin.js.Promise
import kotlin.js.unsafeCast
import kotlin.math.*

private const val RENDER_FONT: String = "system-ui, sans-serif"
private const val MAX_RASTER_SIDE: Int = 8192
private const val MAX_RASTER_AREA: Int = 4_194_304
private const val MAX_RASTER_BYTES: Double = 33_554_432.0
private val PURIFY_ATTRS: Array<String> = (
    "viewBox preserveAspectRatio markerWidth markerHeight markerUnits refX refY gradientUnits gradientTransform " +
        "spreadMethod patternUnits patternContentUnits patternTransform clipPathUnits maskUnits maskContentUnits " +
        "textLength lengthAdjust startOffset pathLength dir direction unicode-bidi writing-mode dominant-baseline " +
        "alignment-baseline baseline-shift paint-order stroke-miterlimit clip-rule text-rendering transform-origin " +
        "marker-start marker-mid marker-end xmlns:xlink xlink:href"
    ).split(' ').toTypedArray()
private val FORBID_TAGS: Array<String> = (
    "script iframe object embed image img audio video source track picture canvas meta link base form input button " +
        "select textarea option animate animateMotion animateTransform set mpath feImage portal slot template noscript"
    ).split(' ').toTypedArray()
private val PASSIVE_ADD_TAGS: Array<String> = (PASSIVE_SVG_TAGS + PASSIVE_HTML_TAGS).toTypedArray()
private val KNOWN_RENDER_ERRORS: Set<String> = setOf("SYNTAX", "INPUT_LIMIT", "RASTER_LIMIT", "RASTER", "INVALID_OUTPUT")
private val TRAILING_SEMICOLONS = Regex(";+$")

private class LayoutResetState(var resetOk: Boolean = true)
private data class SanitizedDiagram(val width: Double, val height: Double, val svg: String, val hasRichLabels: Boolean, val hasSurfaceBg: Boolean)
private data class RenderedOutput(val width: Double, val height: Double, val simplified: Boolean, val svg: String? = null, val bytes: Any? = null)

private fun installRenderBoundsProxy() {
    val proto = ElementCtor.prototype
    val original = JsReflect.get(proto, "getBoundingClientRect") ?: return
    JsReflect.set(
        proto,
        "getBoundingClientRect",
        JsProxy(original, plainObj { h ->
            h.apply = { target, thisArg, argArray ->
                val r = JsReflect.apply(target, thisArg, argArray).unsafeCast<DiagramDomRect>()
                val el = thisArg.unsafeCast<DiagramNode?>()
                val style = el?.style
                val maxW = if (style != null && style.whiteSpace == "nowrap") jsParseFloat(style.maxWidth) else Double.NaN
                if (el != null && maxW.isFinite() && abs(r.width - maxW) <= 1.0 && el.scrollWidth > r.width - 1.0) {
                    DiagramDomRect(r.x, r.y, maxW, r.height)
                } else r
            }
        }),
    )
}

internal fun startDiagramRenderer(nonce: String) {
    installRenderBoundsProxy()
    var baseSecure: List<String> = emptyList()
    var maxTextSize = 50_000.0
    var maxEdges = 500.0
    var baselineHead: List<DiagramNode> = emptyList()
    var baselineBody: List<DiagramNode> = emptyList()
    var tainted = false
    var foreignObjectTextSupported: Boolean? = null

    fun buildConfig(dark: Boolean, simplify: Boolean): MermaidConfigJs {
        val secure = linkedSetOf<String>().apply {
            addAll(baseSecure)
            addAll(listOf("secure", "startOnLoad", "securityLevel", "suppressErrorRendering", "dompurifyConfig", "maxTextSize", "maxEdges", "arrowMarkerAbsolute"))
            if (simplify) add("htmlLabels")
        }
        return plainObj { cfg ->
            cfg.startOnLoad = false
            cfg.securityLevel = "strict"
            cfg.suppressErrorRendering = true
            cfg.maxTextSize = maxTextSize
            cfg.maxEdges = maxEdges
            cfg.arrowMarkerAbsolute = false
            cfg.theme = if (dark) "dark" else "default"
            cfg.fontFamily = RENDER_FONT
            cfg.themeVariables = plainObj<MermaidThemeVars> { tv -> tv.fontFamily = RENDER_FONT }
            cfg.dompurifyConfig = plainObj<DomPurifyOptionsJs> { dp ->
                dp.HTML_INTEGRATION_POINTS = plainObj<DiagramFlagOpt> { it.foreignobject = true }
                dp.FORBID_TAGS = arrayOf("style")
            }
            if (simplify) {
                cfg.htmlLabels = false
                cfg.flowchart = plainObj<DiagramFlagOpt> { it.htmlLabels = false }
                cfg.classConfig = plainObj<DiagramFlagOpt> { it.htmlLabels = false }
            }
            cfg.secure = secure.toTypedArray()
        }
    }

    fun resetLayoutState(): Boolean = try {
        val body = diagramDocument.body ?: return false
        val head = diagramDocument.head ?: return false
        val docEl = diagramDocument.documentElement ?: return false
        body.childNodes.toList().forEach { if (!baselineBody.containsRef(it)) it.remove() }
        head.childNodes.toList().forEach { if (!baselineHead.containsRef(it)) it.remove() }
        docEl.removeAttribute("style")
        body.removeAttribute("style")
        val adopted = diagramDocument.adoptedStyleSheets
        if (adopted != null && JsArrayObj.isArray(adopted) && adopted.isNotEmpty()) diagramDocument.adoptedStyleSheets = emptyArray()
        val mermaid = diagramWindow.mermaid ?: return false
        val api = mermaid.mermaidAPI ?: return false
        api.globalReset?.invoke()
        api.reset?.invoke()
        val initFn = mermaid.initialize ?: return false
        initFn(buildConfig(dark = false, simplify = false))
        val after = api.getConfig?.invoke()
        val bodyNow = body.childNodes.toList()
        val headNow = head.childNodes.toList()
        bodyNow.size == baselineBody.size && headNow.size == baselineHead.size &&
            bodyNow.all(baselineBody::containsRef) && headNow.all(baselineHead::containsRef) &&
            after != null && after.securityLevel == "strict" && after.startOnLoad == false &&
            after.suppressErrorRendering == true && after.maxTextSize == maxTextSize &&
            after.maxEdges == maxEdges && after.theme == "default" && after.themeCSS.isNullOrEmpty()
    } catch (_: Throwable) {
        false
    }

    fun resolveSurfaceBackground(requestDark: Boolean, initial: MermaidConfigJs, effective: MermaidConfigJs): String? {
        val hostTheme = if (requestDark) "dark" else "default"
        val hostBg = (initial.themeVariables?.background?.toString() ?: if (requestDark) "#333" else "white").trim().lowercase()
        val effTheme = effective.theme?.takeIf(String::isNotEmpty) ?: hostTheme
        val effDark = effective.darkMode == true || effective.themeVariables?.darkMode == true || effTheme == "dark"
        val effBg = (effective.themeVariables?.background as? String)?.trim().orEmpty()
        if ((effTheme == hostTheme && effDark == requestDark) && (effBg.isEmpty() || effBg.lowercase() == hostBg)) return null
        if (effBg.lowercase() == "transparent") return null
        val candidate = if (effBg.isEmpty() || (effDark && effTheme == "base" && effBg.lowercase() == "#f4f4f4")) {
            if (effDark) "#333" else "#ffffff"
        } else effBg
        val probe = diagramDocument.createElement("div")
        probe.style.backgroundColor = candidate
        val resolved = probe.style.backgroundColor.trim()
        return if (resolved.isNotEmpty() && passiveCssValue("background-color", resolved, emptySet())) resolved
        else if (effDark) "rgb(51, 51, 51)" else "rgb(255, 255, 255)"
    }

    fun sanitize(raw: String, simplify: Boolean, surfaceBg: String?): SanitizedDiagram {
        val strict = DiagramDomParser().parseFromString(raw, "image/svg+xml").querySelector("parsererror") == null
        val purify = diagramWindow.DOMPurify?.sanitize ?: throw DiagramError("INVALID_OUTPUT")
        val tree = purify(raw, plainObj { opt ->
            opt.PARSER_MEDIA_TYPE = if (strict) "application/xhtml+xml" else "text/html"
            opt.HTML_INTEGRATION_POINTS = plainObj { it.foreignobject = true }
            opt.ADD_TAGS = PASSIVE_ADD_TAGS.copyOf()
            opt.ADD_ATTR = PURIFY_ATTRS.copyOf()
            opt.FORBID_TAGS = FORBID_TAGS.copyOf()
            opt.RETURN_DOM_FRAGMENT = true
        })
        val root = tree.firstElementChild
        if (root == null || root.localName != "svg" || root.namespaceURI != SVG_NS || tree.childElementCount != 1) {
            throw DiagramError("INVALID_OUTPUT")
        }
        for (anchor in root.querySelectorAll("a").toList().asReversed()) {
            val parentNode = anchor.parentNode ?: continue
            while (anchor.firstChild != null) parentNode.insertBefore(anchor.firstChild!!, anchor)
            anchor.remove()
        }
        root.querySelectorAll("*").toList().forEach { if (!isAllowedElement(it)) it.remove() }
        root.style.removeProperty("max-width")
        val ids = collectLocalIds(root)
        for (node in listOf(root) + root.querySelectorAll("*").toList()) {
            if (node.namespaceURI == SVG_NS && node.localName == "style") {
                val cleaned = cleanStyleSheet(node.textContent, root.id, ids)
                if (cleaned.isEmpty()) {
                    node.remove()
                    continue
                }
                node.textContent = cleaned
            }
            for (attr in node.attributes.toList()) {
                if (attr.namespaceURI.isNullOrEmpty() && attr.name == "style") {
                    val cleaned = cleanInlineStyle(attr.value, ids)
                    if (cleaned.isNotEmpty()) node.setAttribute("style", cleaned) else node.removeAttribute("style")
                    continue
                }
                if (attr.namespaceURI.isNullOrEmpty() && attr.name == "font-family" && node.namespaceURI == SVG_NS) {
                    val trimmed = TRAILING_SEMICOLONS.replace(attr.value.trim(), "").trim()
                    if (trimmed != attr.value) attr.value = trimmed
                }
                if (!isAllowedAttribute(node, attr, ids)) node.removeAttributeNode(attr)
            }
        }
        val hasRichLabels = root.querySelector("foreignObject") != null
        if (simplify && hasRichLabels) throw DiagramError("INVALID_OUTPUT")
        val box = root.viewBox?.baseVal ?: throw DiagramError("INVALID_OUTPUT")
        if (!box.x.isFinite() || !box.y.isFinite() || !box.width.isFinite() || !box.height.isFinite() || box.width <= 0.0 || box.height <= 0.0) {
            throw DiagramError("INVALID_OUTPUT")
        }
        root.setAttribute("width", box.width.toString())
        root.setAttribute("height", box.height.toString())
        if (surfaceBg != null) {
            val bgStyle = diagramDocument.createElementNS(SVG_NS, "style")
            bgStyle.textContent = "svg{background-color:$surfaceBg}"
            root.insertBefore(bgStyle, root.firstChild)
        }
        val svg = DiagramXmlSerializer().serializeToString(root)
        try { verifyPassiveSvg(svg) } catch (_: Throwable) { throw DiagramError("INVALID_OUTPUT") }
        return SanitizedDiagram(box.width, box.height, svg, hasRichLabels, surfaceBg != null)
    }

    suspend fun layout(request: DiagramPortMsg, simplify: Boolean, state: LayoutResetState): SanitizedDiagram {
        val mermaid = diagramWindow.mermaid ?: throw DiagramError("RENDER")
        val api = mermaid.mermaidAPI ?: throw DiagramError("RENDER")
        val dark = request.dark == true
        api.globalReset?.invoke()
        api.reset?.invoke()
        val hostConfig = buildConfig(dark, simplify)
        val initFn = mermaid.initialize ?: throw DiagramError("RENDER")
        initFn(hostConfig)
        val initialEffective = api.getConfig?.invoke() ?: hostConfig
        val root = diagramDocument.createElement("div")
        (diagramDocument.body ?: throw DiagramError("RENDER")).appendChild(root)
        try {
            val id = "kodex${request.requestId?.toLong() ?: 0L}${if (simplify) "s" else "r"}"
            val source = request.source as? String ?: throw DiagramError("SYNTAX")
            val rendered = (mermaid.render ?: throw DiagramError("RENDER")).invoke(id, source, root).await()
            val effective = api.getConfig?.invoke() ?: initialEffective
            return sanitize(rendered.svg ?: throw DiagramError("INVALID_OUTPUT"), simplify, resolveSurfaceBackground(dark, initialEffective, effective))
        } finally {
            root.remove()
            if (!resetLayoutState()) {
                state.resetOk = false
                tainted = true
            }
        }
    }

    suspend fun probeForeignObjectText(): Boolean {
        foreignObjectTextSupported?.let { return it }
        val probeSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"96\" height=\"32\" viewBox=\"0 0 96 32\">" +
            "<foreignObject x=\"0\" y=\"0\" width=\"96\" height=\"32\">" +
            "<div xmlns=\"http://www.w3.org/1999/xhtml\" style=\"margin:0;padding:0;background-color:transparent;color:#000;font-family:system-ui,sans-serif;font-size:16px;line-height:20px\">Aa中文</div>" +
            "</foreignObject></svg>"
        val img = DiagramImage()
        val canvas = diagramDocument.createElement("canvas")
        return try {
            img.src = "data:image/svg+xml;charset=utf-8," + jsEncodeUriComponent(probeSvg)
            img.decode().await()
            canvas.width = 96
            canvas.height = 32
            val ctx = canvas.getContext("2d", plainObj { it.willReadFrequently = true })
            var supported = false
            if (ctx != null) {
                ctx.drawImage(img, 0.0, 0.0, 96.0, 32.0)
                val raw = ctx.getImageData(0, 0, 96, 32).data
                val view = DiagramDataView(raw.buffer, raw.byteOffset, raw.byteLength)
                var i = 3
                while (i < view.byteLength) {
                    if (view.getUint8(i) > 0) {
                        supported = true
                        break
                    }
                    i += 4
                }
            }
            foreignObjectTextSupported = supported
            supported
        } catch (_: Throwable) {
            foreignObjectTextSupported = false
            false
        } finally {
            img.removeAttribute("src")
            canvas.width = 0
            canvas.height = 0
        }
    }

    suspend fun raster(image: SanitizedDiagram, dpr: Double, simplified: Boolean): RenderedOutput {
        val scale = minOf(dpr, 2.0, MAX_RASTER_SIDE / image.width, MAX_RASTER_SIDE / image.height, sqrt(MAX_RASTER_AREA / (image.width * image.height)))
        if (!scale.isFinite() || scale <= 0.0) throw DiagramError("RASTER_LIMIT")
        val w = max(1, floor(image.width * scale).toInt())
        val h = max(1, floor(image.height * scale).toInt())
        if (w > MAX_RASTER_SIDE || h > MAX_RASTER_SIDE || w.toLong() * h.toLong() > MAX_RASTER_AREA.toLong()) throw DiagramError("RASTER_LIMIT")
        if (image.hasRichLabels && !probeForeignObjectText()) throw DiagramError("RASTER_COMPAT")
        val rasterCode = if (image.hasRichLabels) "RASTER_COMPAT" else "RASTER"
        val img = DiagramImage()
        val canvas = diagramDocument.createElement("canvas")
        try {
            img.src = "data:image/svg+xml;charset=utf-8," + jsEncodeUriComponent(image.svg)
            try { img.decode().await() } catch (_: Throwable) { throw DiagramError(rasterCode) }
            canvas.width = w
            canvas.height = h
            val ctx = canvas.getContext("2d", plainObj { it.willReadFrequently = true }) ?: throw DiagramError("RASTER_LIMIT")
            val view = try {
                ctx.drawImage(img, 0.0, 0.0, w.toDouble(), h.toDouble())
                val raw = ctx.getImageData(0, 0, w, h).data
                DiagramDataView(raw.buffer, raw.byteOffset, raw.byteLength)
            } catch (_: Throwable) { throw DiagramError(rasterCode) }
            if (view.byteLength < 4) throw DiagramError(rasterCode)
            val r0 = view.getUint8(0)
            val g0 = view.getUint8(1)
            val b0 = view.getUint8(2)
            val a0 = view.getUint8(3)
            var hasVisible = false
            var hasContrast = false
            var i = 0
            while (i < view.byteLength) {
                val a = view.getUint8(i + 3)
                if (a > 0) hasVisible = true
                if (view.getUint8(i) != r0 || view.getUint8(i + 1) != g0 || view.getUint8(i + 2) != b0 || a != a0) {
                    hasContrast = true
                    break
                }
                i += 4
            }
            if (!hasVisible || ((image.hasSurfaceBg || a0 > 0) && !hasContrast)) throw DiagramError(rasterCode)
            val blob = try { Promise<DiagramBlob?> { res, _ -> canvas.toBlob(res, "image/png") }.await() } catch (_: Throwable) { throw DiagramError(rasterCode) }
            if (blob == null) throw DiagramError("RASTER")
            if (blob.size > MAX_RASTER_BYTES) throw DiagramError("RASTER_LIMIT")
            return RenderedOutput(image.width, image.height, simplified, bytes = blob.arrayBuffer().await())
        } finally {
            img.removeAttribute("src")
            canvas.width = 0
            canvas.height = 0
        }
    }

    suspend fun render(request: DiagramPortMsg, state: LayoutResetState): RenderedOutput {
        val source = (request.source as? String)?.takeIf(String::isNotBlank) ?: throw DiagramError("SYNTAX")
        if (source.length.toDouble() > maxTextSize) throw DiagramError("INPUT_LIMIT")
        val normal = layout(request, simplify = false, state = state)
        if (request.output == "svg") return RenderedOutput(normal.width, normal.height, false, svg = normal.svg)
        val dpr = request.dprBucket?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        return try {
            raster(normal, dpr, simplified = false)
        } catch (error: Throwable) {
            if ((error as? DiagramError)?.code != "RASTER_COMPAT" || !normal.hasRichLabels) throw error
            try {
                raster(layout(request, simplify = true, state = state), dpr, simplified = true)
            } catch (fallbackError: Throwable) {
                throw DiagramError(if ((fallbackError as? DiagramError)?.code == "RASTER_LIMIT") "RASTER_LIMIT" else "RASTER")
            }
        }
    }

    lateinit var attach: (DiagramEvent) -> Unit
    attach = { event ->
        val initial = event.data
        val gen = initial?.sandboxGen
        if (event.source === diagramWindow.parent && initial?.type == "attach" &&
            gen != null && JsNumberObj.isSafeInteger(gen) && event.ports.size == 1
        ) {
            removeEventListener("message", attach)
            val port = event.ports[0]
            var ready = false
            var busy = false
            fun sendError(reqId: Double?, phase: String, code: String, resetConfirmed: Boolean? = null) {
                port.postMessage(plainObj<DiagramPortMsg> { m ->
                    m.type = "error"
                    m.sandboxGen = gen
                    m.phase = phase
                    m.code = code
                    if (reqId != null) m.requestId = reqId
                    if (resetConfirmed != null) m.resetConfirmed = resetConfirmed
                })
            }
            port.onmessage = { msg ->
                val data = msg.data
                if (data != null && data.sandboxGen == gen && !busy) {
                    if (!ready && data.type == "engine") {
                        val script = diagramDocument.createElement("script")
                        var loaded = false
                        try {
                            script.nonce = nonce
                            script.textContent = DiagramTextDecoder("utf-8", plainObj { it.fatal = true }).decode(data.bytes)
                            (diagramDocument.head ?: throw DiagramError("BOOT")).appendChild(script)
                            val mermaid = diagramWindow.mermaid
                            val api = mermaid?.mermaidAPI
                            val purify = diagramWindow.DOMPurify
                            if (mermaid?.initialize == null || mermaid.render == null || api == null || purify?.sanitize == null) throw DiagramError("BOOT")
                            val rawDef = api.defaultConfig ?: api.getSiteConfig?.invoke() ?: api.getConfig?.invoke()
                            val rawSec = rawDef?.secure
                            baseSecure = if (rawSec != null && JsArrayObj.isArray(rawSec)) rawSec.toList() else emptyList()
                            maxTextSize = rawDef?.maxTextSize?.takeIf { JsNumberObj.isFinite(it) && it > 0.0 } ?: 50_000.0
                            maxEdges = rawDef?.maxEdges?.takeIf { JsNumberObj.isFinite(it) && it > 0.0 } ?: 500.0
                            api.globalReset?.invoke()
                            api.reset?.invoke()
                            mermaid.initialize?.invoke(buildConfig(dark = false, simplify = false))
                            loaded = true
                        } catch (_: Throwable) {
                            script.remove()
                            sendError(null, "engine", "BOOT")
                        }
                        if (loaded) {
                            script.remove()
                            baselineHead = diagramDocument.head?.childNodes?.toList().orEmpty()
                            baselineBody = diagramDocument.body?.childNodes?.toList().orEmpty()
                            ready = true
                            port.postMessage(plainObj<DiagramPortMsg> { m ->
                                m.type = "engineReady"
                                m.sandboxGen = gen
                            })
                        }
                    } else if (ready && data.type == "render") {
                        val reqId = data.requestId
                        if (tainted) {
                            sendError(reqId, "render", "RENDER", resetConfirmed = false)
                        } else {
                            busy = true
                            val state = LayoutResetState()
                            launchDiagramAsync {
                                try {
                                    val res = render(data, state)
                                    val reply = plainObj<DiagramPortMsg> { m ->
                                        m.type = "result"
                                        m.sandboxGen = gen
                                        m.requestId = reqId
                                        m.output = data.output
                                        m.resetConfirmed = state.resetOk && !tainted
                                        m.width = res.width
                                        m.height = res.height
                                        m.simplified = res.simplified
                                        if (res.svg != null) m.svg = res.svg
                                        if (res.bytes != null) m.bytes = res.bytes
                                    }
                                    if (res.bytes != null) port.postMessage(reply, arrayOf(res.bytes)) else port.postMessage(reply)
                                } catch (error: Throwable) {
                                    val errLike = error.unsafeCast<JsThrownErrorLike?>()
                                    val code = (error as? DiagramError)?.code?.takeIf { it in KNOWN_RENDER_ERRORS }
                                        ?: if (errLike?.hash != null || errLike?.name == "UnknownDiagramError" || errLike?.name == "YAMLException") "SYNTAX" else "RENDER"
                                    sendError(reqId, "render", code, resetConfirmed = state.resetOk && !tainted)
                                } finally { busy = false }
                            }
                        }
                    }
                }
            }
            port.postMessage(plainObj<DiagramPortMsg> { m ->
                m.type = "bootstrapReady"
                m.sandboxGen = gen
            })
        }
    }
    addEventListener("message", attach)
}
