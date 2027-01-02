package io.github.stream29.kodex.app.web.diagram

import kotlin.js.unsafeCast

internal const val SVG_NS: String = "http://www.w3.org/2000/svg"
internal const val HTML_NS: String = "http://www.w3.org/1999/xhtml"
private const val XMLNS_NS: String = "http://www.w3.org/2000/xmlns/"
private const val XLINK_NS: String = "http://www.w3.org/1999/xlink"
private const val XML_NS: String = "http://www.w3.org/XML/1998/namespace"

internal val PASSIVE_SVG_TAGS: Set<String> = (
    "svg g defs style title desc path polygon polyline line rect circle ellipse " +
        "text tspan textPath marker clipPath mask pattern linearGradient radialGradient stop symbol use foreignObject"
    ).split(' ').toSet()
internal val PASSIVE_HTML_TAGS: Set<String> = (
    "div span p b i strong em br small sub sup s u del ins mark code pre " +
        "blockquote hr ul ol li dl dt dd table thead tbody tfoot tr th td h1 h2 h3 h4 h5 h6 bdi bdo"
    ).split(' ').toSet()
private val PASSIVE_CSS_PROPS: Set<String> = (
    "fill fill-opacity fill-rule color background-color opacity stroke stroke-width stroke-opacity stroke-linecap " +
        "stroke-linejoin stroke-dasharray stroke-dashoffset stroke-miterlimit paint-order marker-start marker-mid " +
        "marker-end clip-path clip-rule mask stop-color stop-opacity vector-effect shape-rendering text-rendering " +
        "font-family font-size font-style font-weight font-stretch font-variant font-variant-caps " +
        "font-variant-ligatures font-variant-numeric font-variant-east-asian font-variant-alternates " +
        "font-variant-position font-variant-emoji font-kerning font-optical-sizing font-feature-settings " +
        "font-variation-settings font-size-adjust line-height text-decoration text-decoration-line " +
        "text-decoration-style text-decoration-color text-decoration-thickness text-underline-offset text-align " +
        "text-anchor dominant-baseline alignment-baseline baseline-shift vertical-align text-overflow text-transform " +
        "text-indent direction unicode-bidi writing-mode text-orientation white-space white-space-collapse text-wrap " +
        "text-wrap-mode text-wrap-style overflow-wrap word-break word-spacing letter-spacing hyphens tab-size display " +
        "visibility overflow overflow-x overflow-y box-sizing width height min-width min-height max-width max-height " +
        "flex-direction flex-wrap flex-grow flex-shrink flex-basis align-items align-content align-self justify-content " +
        "justify-items justify-self gap row-gap column-gap margin margin-top margin-bottom margin-left margin-right " +
        "padding padding-top padding-bottom padding-left padding-right border border-color border-width border-style " +
        "border-radius border-top-width border-right-width border-bottom-width border-left-width border-top-style " +
        "border-right-style border-bottom-style border-left-style border-top-color border-right-color " +
        "border-bottom-color border-left-color border-top-left-radius border-top-right-radius " +
        "border-bottom-right-radius border-bottom-left-radius border-collapse border-spacing table-layout " +
        "list-style-type list-style-position box-shadow text-shadow transform transform-origin rx ry"
    ).split(' ').toSet()
private val URL_REF_PROPS: Set<String> = setOf("marker-start", "marker-mid", "marker-end", "clip-path", "mask", "fill", "stroke")
private val PASSIVE_ATTRS: Set<String> = (
    "id class role aria-label aria-roledescription aria-describedby aria-labelledby aria-hidden title x y width " +
        "height viewBox preserveAspectRatio d points x1 x2 y1 y2 r rx ry cx cy dx dy fx fy fr transform " +
        "transform-origin refX refY orient markerWidth markerHeight markerUnits clipPathUnits maskUnits " +
        "maskContentUnits gradientUnits gradientTransform spreadMethod offset patternUnits patternContentUnits " +
        "patternTransform textLength lengthAdjust startOffset rotate pathLength colspan rowspan scope start reversed value lang"
    ).split(' ').toSet()
private val SVG_PRESENTATION_ATTRS: Set<String> = (
    "fill fill-opacity fill-rule color opacity stroke stroke-width stroke-opacity stroke-linecap stroke-linejoin " +
        "stroke-dasharray stroke-dashoffset stroke-miterlimit paint-order marker-start marker-mid marker-end " +
        "font-family font-size font-style font-weight font-stretch font-variant text-decoration text-anchor " +
        "dominant-baseline alignment-baseline baseline-shift direction unicode-bidi writing-mode letter-spacing " +
        "word-spacing display visibility overflow stop-color stop-opacity clip-path clip-rule mask vector-effect " +
        "shape-rendering text-rendering"
    ).split(' ').toSet()

private val CUSTOM_PROP = Regex("^--[A-Za-z0-9_-]+$")
private val LOCAL_URL = Regex("""^url\(\s*(['"]?)#([^\s'"()\\]+)\1\s*\)$""", RegexOption.IGNORE_CASE)
private val LOCAL_HASH = Regex("""^#([^\s'"()\\]+)$""")
private val ALLOWED_CSS_FN = Regex("^(?:rgb|rgba|hsl|hsla|hwb|lab|lch|oklab|oklch|color-mix|color|calc|min|max|clamp|translate(?:x|y|3d)?|scale(?:x|y)?|rotate|skew(?:x|y)?|matrix|var)$", RegexOption.IGNORE_CASE)
private val FORBIDDEN_SELECTOR = Regex("""(?::host(?:-context)?\b|::?(?:slotted|part)\b|url\s*\(|[\\@<]|expression\s*\(|(?:javascript|vbscript)\s*:)""", RegexOption.IGNORE_CASE)
private val FORBIDDEN_CSS_RAW = Regex("""(?:@(?:import|font-face|charset|namespace|keyframes|media|supports|layer|page|property|container)\b|:host(?:-context)?\b|::?(?:slotted|part)\b|(?:expression|image-set|cross-fade)\s*\(|(?:javascript|vbscript)\s*:|(?:behavior|-moz-binding)\s*:|[\\<])""", RegexOption.IGNORE_CASE)
private val SAFE_SVG_ID = Regex("""^[A-Za-z_][\w-]*$""")
private val CSS_BAD_CHARS = Regex("""[\\@{};<>]""")
private val CSS_URL_CALL = Regex("""url\s*\(""", RegexOption.IGNORE_CASE)
private val CSS_FN_CALL = Regex("""([\w-]+)\s*\(""")
private val CSS_VAR_REF = Regex("""\bvar\s*\(\s*([^,)]+)""", RegexOption.IGNORE_CASE)
private val DIR_VALUE = Regex("^(?:ltr|rtl|auto)$", RegexOption.IGNORE_CASE)
private val ROOT_PSEUDO = Regex(""":root\b""", RegexOption.IGNORE_CASE)
private val SCOPED_BOUNDARY = Regex("""[\s>+~.:[#]""")
private val WORD_OR_DASH = Regex("""[\w-]""")

internal data class VerifiedPassiveSvg(val node: DiagramNode, val width: Double, val height: Double)

internal fun isAllowedElement(node: DiagramNode): Boolean = when (node.namespaceURI) {
    SVG_NS -> node.localName in PASSIVE_SVG_TAGS
    HTML_NS -> node.localName in PASSIVE_HTML_TAGS && node.closest("foreignObject") != null
    else -> false
}

internal fun collectLocalIds(root: DiagramNode): Set<String> = buildSet {
    root.getAttribute("id")?.takeIf(String::isNotEmpty)?.let(::add)
    for (el in root.querySelectorAll("[id]").toList()) {
        el.getAttribute("id")?.takeIf(String::isNotEmpty)?.let(::add)
    }
}

private fun isAllowedCssProperty(name: String): Boolean = name in PASSIVE_CSS_PROPS || CUSTOM_PROP.matches(name)

internal fun passiveCssValue(prop: String, rawValue: String?, ids: Set<String>): Boolean {
    val value = rawValue.orEmpty().trim()
    if (value.isEmpty() || CSS_BAD_CHARS.containsMatchIn(value) || FORBIDDEN_CSS_RAW.containsMatchIn(value)) return false
    if (CSS_URL_CALL.containsMatchIn(value)) {
        return prop in URL_REF_PROPS && LOCAL_URL.matchEntire(value)?.groupValues?.get(2)?.let(ids::contains) == true
    }
    return CSS_FN_CALL.findAll(value).all { ALLOWED_CSS_FN.matches(it.groupValues[1]) } &&
        CSS_VAR_REF.findAll(value).all { CUSTOM_PROP.matches(it.groupValues[1].trim()) }
}

private fun splitSelectors(selectorText: String): List<String> {
    val list = mutableListOf<String>()
    var start = 0
    var paren = 0
    var bracket = 0
    var quote = '\u0000'
    var i = 0
    while (i < selectorText.length) {
        val ch = selectorText[i]
        if (quote != '\u0000') {
            if (ch == '\\') {
                i += 2
                continue
            }
            if (ch == quote) quote = '\u0000'
            i++
            continue
        }
        when {
            ch == '"' || ch == '\'' -> quote = ch
            ch == '(' -> paren++
            ch == ')' && paren > 0 -> paren--
            ch == '[' -> bracket++
            ch == ']' && bracket > 0 -> bracket--
            ch == ',' && paren == 0 && bracket == 0 -> {
                selectorText.substring(start, i).trim().takeIf(String::isNotEmpty)?.let(list::add)
                start = i + 1
            }
        }
        i++
    }
    selectorText.substring(start).trim().takeIf(String::isNotEmpty)?.let(list::add)
    return list
}

private fun normalizeSelector(selector: String, svgId: String): String? {
    val trimmed = selector.trim()
    if (trimmed.isEmpty() || FORBIDDEN_SELECTOR.containsMatchIn(trimmed)) return null
    val rootTarget = if (svgId.isNotEmpty() && SAFE_SVG_ID.matches(svgId)) "#$svgId" else "svg"
    var out = trimmed
    if (rootTarget.startsWith("#")) {
        val lower = out.lowercase()
        val scoped = "${rootTarget.lowercase()} :root"
        if (lower == scoped) out = rootTarget
        else if (lower.startsWith(scoped) && out.length > scoped.length && SCOPED_BOUNDARY.matches(out[scoped.length].toString())) {
            out = rootTarget + out.substring(scoped.length)
        }
    }
    out = ROOT_PSEUDO.replace(out) { rootTarget }
    return out.takeUnless(FORBIDDEN_SELECTOR::containsMatchIn)
}

private fun cleanDeclarations(style: DiagramCssStyle, ids: Set<String>): String = buildList {
    for (i in 0 until style.length) {
        val name = style.item(i)
        val value = style.getPropertyValue(name).trim()
        if (value.isEmpty() || !isAllowedCssProperty(name) || !passiveCssValue(name, value, ids)) continue
        val prio = style.getPropertyPriority(name)
        add(if (prio.isNotEmpty()) "$name:$value !$prio" else "$name:$value")
    }
}.joinToString(";")

private fun verifyDeclarations(style: DiagramCssStyle, ids: Set<String>): Boolean {
    for (i in 0 until style.length) {
        val name = style.item(i)
        val value = style.getPropertyValue(name).trim()
        if (value.isEmpty() || !isAllowedCssProperty(name) || !passiveCssValue(name, value, ids)) return false
    }
    return true
}

internal fun cleanStyleSheet(text: String?, svgId: String, ids: Set<String>): String {
    val sheet = DiagramCssStyleSheet().apply { replaceSync(text.orEmpty()) }
    return buildList {
        for (rule in sheet.cssRules.toList()) {
            val styleRule = rule as? DiagramCssStyleRule ?: continue
            val selectors = splitSelectors(styleRule.selectorText).mapNotNull { normalizeSelector(it, svgId) }
            val decls = cleanDeclarations(styleRule.style, ids)
            if (selectors.isNotEmpty() && decls.isNotEmpty()) add("${selectors.joinToString(",")}{$decls}")
        }
    }.joinToString("\n")
}

internal fun cleanInlineStyle(raw: String?, ids: Set<String>): String {
    val trimmed = raw.orEmpty().trim()
    if (trimmed.isEmpty()) return ""
    val sheet = DiagramCssStyleSheet().apply { replaceSync("x{$trimmed}") }
    return sheet.cssRules.toList().filterIsInstance<DiagramCssStyleRule>()
        .mapNotNull { cleanDeclarations(it.style, ids).takeIf(String::isNotEmpty) }.joinToString(";")
}

private fun verifyRawCssUrls(text: String, ids: Set<String>): Boolean {
    var pos = 0
    val lower = text.lowercase()
    while (true) {
        val idx = lower.indexOf("url", pos)
        if (idx == -1) return true
        if (idx > 0 && WORD_OR_DASH.matches(lower[idx - 1].toString())) {
            pos = idx + 3
            continue
        }
        var j = idx + 3
        while (j < text.length && text[j].isWhitespace()) j++
        if (j >= text.length || text[j] != '(') {
            pos = idx + 3
            continue
        }
        val end = text.indexOf(')', j + 1)
        if (end == -1) return false
        val match = LOCAL_URL.matchEntire(text.substring(idx, end + 1)) ?: return false
        if (match.groupValues[2] !in ids) return false
        pos = end + 1
    }
}

private fun verifyCssText(raw: String?, ids: Set<String>, inline: Boolean): Boolean {
    val trimmed = raw.orEmpty().trim()
    if (trimmed.isEmpty()) return true
    if (FORBIDDEN_CSS_RAW.containsMatchIn(trimmed) || !verifyRawCssUrls(trimmed, ids)) return false
    val sheet = DiagramCssStyleSheet().apply { replaceSync(if (inline) "x{$trimmed}" else trimmed) }
    val rules = sheet.cssRules.toList()
    if (inline) {
        val single = rules.singleOrNull() as? DiagramCssStyleRule ?: return false
        return verifyDeclarations(single.style, ids)
    }
    return rules.all { r ->
        val sr = r as? DiagramCssStyleRule ?: return@all false
        val selectors = splitSelectors(sr.selectorText)
        selectors.isNotEmpty() && selectors.none(FORBIDDEN_SELECTOR::containsMatchIn) && verifyDeclarations(sr.style, ids)
    }
}

internal fun isAllowedAttribute(node: DiagramNode, attr: DiagramAttr, ids: Set<String>): Boolean {
    val ns = attr.namespaceURI
    val name = attr.name
    val local = attr.localName
    val value = attr.value.trim()
    return when (ns) {
        XMLNS_NS -> (name == "xmlns" && (value == SVG_NS || value == HTML_NS)) ||
            (name.startsWith("xmlns:") && (value == XLINK_NS || value == SVG_NS || value == HTML_NS))
        XML_NS -> (local == "space" && (value == "preserve" || value == "default")) || local == "lang"
        XLINK_NS -> local == "href" && node.namespaceURI == SVG_NS && LOCAL_HASH.matchEntire(value)?.groupValues?.get(1)?.let(ids::contains) == true
        null, "" -> when {
            name.lowercase().startsWith("on") -> false
            name == "href" -> node.namespaceURI == SVG_NS && LOCAL_HASH.matchEntire(value)?.groupValues?.get(1)?.let(ids::contains) == true
            name == "dir" -> DIR_VALUE.matches(value)
            name == "style" -> verifyCssText(attr.value, ids, inline = true)
            name in SVG_PRESENTATION_ATTRS -> node.namespaceURI == SVG_NS && passiveCssValue(name, value, ids)
            else -> name in PASSIVE_ATTRS
        }
        else -> false
    }
}

internal fun verifyPassiveSvg(svgText: String): VerifiedPassiveSvg {
    val doc = DiagramDomParser().parseFromString(svgText, "image/svg+xml")
    val root = doc.documentElement
    if (doc.doctype != null || doc.querySelector("parsererror") != null || root == null ||
        root.localName != "svg" || root.namespaceURI != SVG_NS
    ) throw DiagramError("INVALID_OUTPUT")
    if (doc.unsafeCast<DiagramNode>().childNodes.toList().any { it.nodeType == 7 || it.nodeType == 10 }) {
        throw DiagramError("INVALID_OUTPUT")
    }
    if (doc.createTreeWalker(root, 64).nextNode() != null) throw DiagramError("INVALID_OUTPUT")
    val ids = collectLocalIds(root)
    for (node in listOf(root) + root.querySelectorAll("*").toList()) {
        if (!isAllowedElement(node)) throw DiagramError("INVALID_OUTPUT")
        if (node.namespaceURI == SVG_NS && node.localName == "style" && !verifyCssText(node.textContent, ids, inline = false)) {
            throw DiagramError("INVALID_OUTPUT")
        }
        if (node.attributes.toList().any { !isAllowedAttribute(node, it, ids) }) throw DiagramError("INVALID_OUTPUT")
    }
    val box = root.viewBox?.baseVal ?: throw DiagramError("INVALID_OUTPUT")
    if (!box.x.isFinite() || !box.y.isFinite() || !box.width.isFinite() || !box.height.isFinite() ||
        box.width <= 0.0 || box.height <= 0.0
    ) throw DiagramError("INVALID_OUTPUT")
    return VerifiedPassiveSvg(diagramDocument.importNode(root, true), box.width, box.height)
}
