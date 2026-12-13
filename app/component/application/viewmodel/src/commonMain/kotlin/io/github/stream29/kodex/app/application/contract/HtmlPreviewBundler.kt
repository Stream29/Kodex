package io.github.stream29.kodex.app.application.contract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.io.encoding.Base64

internal object HtmlPreviewBundler {
    internal const val CSP = "default-src 'none'; script-src 'unsafe-inline' blob: data:; " +
        "style-src 'unsafe-inline' blob: data:; img-src data: blob:; font-src data: blob:; " +
        "media-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none';"
    private const val Meta = """<meta http-equiv="Content-Security-Policy" content="$CSP"><meta name="referrer" content="no-referrer">"""

    suspend fun bundle(
        environmentId: String,
        rootDirectory: String,
        htmlPath: String,
        htmlText: String,
        port: WorkspaceFilesPort,
        maxAssets: Int = 64,
        maxBytes: Long = 8L * 1024 * 1024,
    ): HtmlPreviewBundle {
        require(maxAssets >= 0 && maxBytes in 0..Int.MAX_VALUE.toLong())
        val context = BundleContext(environmentId, rootDirectory, port, maxAssets, maxBytes)
        val processed = context.rewriteHtml(htmlPath, htmlText)
        // A doctype must be first to preserve standards mode. Placing the meta before all
        // author content makes it active even for documents without a well-formed <head>.
        val doctypeEnd = leadingDoctype.find(processed)?.range?.last?.plus(1) ?: 0
        return HtmlPreviewBundle(processed.substring(0, doctypeEnd) + Meta + processed.substring(doctypeEnd), context.warnings())
    }

    private class BundleContext(
        private val environmentId: String,
        rootDirectory: String,
        private val port: WorkspaceFilesPort,
        private val maxAssets: Int,
        private var bytesLeft: Long,
    ) {
        private val root = WorkspacePath.parse(rootDirectory)
        private val assets = mutableMapOf<String, WorkspaceFilePayload?>()
        private val warnings = linkedSetOf<String>()
        // Each use is charged separately, so repeated imports/URLs cannot expand without limit
        // even if the raw per-path fetch cache only charged the original file once.
        private var inlineLeft = bytesLeft * 2
        private var usesLeft = maxAssets.toLong() * 16

        fun warnings(): List<String> = warnings.toList()

        private fun warn(reference: String, detail: String) {
            if (warnings.size < 120) warnings += "${reference.take(160)}: ${detail.take(240)}"
            else warnings += "Additional asset warnings omitted."
        }

        private fun resolve(referrer: String, reference: String): String? =
            root?.resolve(reference, referencingFile = referrer)
                .also { if (it == null) warn(reference, "external, invalid, or outside the workspace root") }

        private suspend fun read(path: String): WorkspaceFilePayload? {
            currentCoroutineContext().ensureActive()
            if (usesLeft <= 0) {
                warn(path, "asset use limit reached")
                return null
            }
            usesLeft--
            if (path in assets) return assets[path]
            if (assets.size >= maxAssets) {
                warn(path, "asset count limit reached")
                return null
            }
            if (bytesLeft <= 0) {
                warn(path, "asset byte budget exhausted")
                return null
            }
            val requestedBytes = bytesLeft
            val payload = try {
                port.readFile(environmentId, path, maxBytes = requestedBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                warn(path, failure.message?.let { "could not read asset ($it)" } ?: "could not read asset")
                null
            }
            val accepted = payload?.takeIf {
                val textBytes = it.textContent?.encodeToByteArray()?.size?.toLong() ?: 0
                val encoded = it.dataBase64
                val binaryBytes = if (encoded == null) 0L else encoded.length.toLong() * 3 / 4 -
                    if (encoded.endsWith("==")) 2 else if (encoded.endsWith("=")) 1 else 0
                val size = maxOf(it.sizeBytes, textBytes + binaryBytes)
                bytesLeft = (bytesLeft - size.coerceIn(0, bytesLeft)).coerceAtLeast(0)
                val canonical = WorkspacePath.parse(it.canonicalPath)
                when {
                    canonical == null || root == null || canonical !in root -> {
                        warn(path, "canonical asset path is outside the workspace root")
                        false
                    }
                    it.kind == WorkspaceFileKind.TooLarge || size > requestedBytes -> {
                        warn(path, "asset exceeds the remaining byte budget")
                        false
                    }
                    textBytes == 0L && it.textContent == null && encoded.isNullOrEmpty() -> {
                        warn(path, it.reason ?: "asset has no previewable content")
                        false
                    }
                    else -> true
                }
            }
            assets[path] = accepted
            return accepted
        }

        private fun bounded(ref: String, value: String): String? {
            val bytes = value.encodeToByteArray().size
            if (bytes > inlineLeft) {
                warn(ref, "inline byte budget exhausted")
                return null
            }
            inlineLeft -= bytes
            return value
        }

        private suspend fun binary(referrer: String, rawReference: String): String? {
            val reference = rawReference.trim()
            // Embedded URLs require no port call; the CSP still limits where they can execute.
            if (reference.startsWith("data:", ignoreCase = true) || reference.startsWith('#')) return reference
            val path = resolve(referrer, reference) ?: return null
            val payload = read(path) ?: return null
            val mime = payload.mimeType?.substringBefore(';')?.trim()?.lowercase()
            val permitted = mime?.takeIf { binaryMime.matches(it) }
                ?: mimeByExtension[path.substringAfterLast('.').lowercase()]
            val encoded = payload.dataBase64 ?: payload.textContent
                ?.takeIf { permitted == "image/svg+xml" }
                ?.let { Base64.encode(it.encodeToByteArray()) }
            if (permitted == null || encoded == null || !base64Characters.matches(encoded)) {
                warn(path, payload.reason ?: "unsupported image, font, or media asset")
                return null
            }
            val fragment = reference.substringAfter('#', "")
                .takeIf { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch in "-_." } }
            return bounded(path, "data:$permitted;base64,$encoded" + (fragment?.let { "#$it" } ?: ""))
        }

        private suspend fun stylesheet(referrer: String, reference: String, stack: Set<String>): String? {
            val path = resolve(referrer, reference) ?: return null
            if (path in stack) {
                warn(path, "stylesheet import cycle")
                return null
            }
            val payload = read(path) ?: return null
            val css = payload.textContent ?: run {
                warn(path, payload.reason ?: "stylesheet was not readable as text")
                return null
            }
            return bounded(path, rewriteCss(path, css, stack + path))
        }

        private suspend fun rewriteCss(referrer: String, css: String, stack: Set<String>): String =
            cssTokens.replaceSuspending(css) { token ->
                when {
                    token.named("importref") != null || token.named("importurl") != null -> {
                        val ref = (token.named("importref") ?: token.named("importurl"))!!.trim()
                            .removeSurrounding("\"").removeSurrounding("'")
                        val contents = stylesheet(referrer, ref, stack).orEmpty()
                        val condition = token.named("condition").orEmpty().trim()
                        if (contents.isEmpty()) "" else if (condition.isEmpty()) contents else {
                            // Keep the browser's import grammar (media, layer, supports) unchanged.
                            val encoded = Base64.encode(contents.encodeToByteArray())
                            bounded(ref, """@import url("data:text/css;base64,$encoded") $condition;""").orEmpty()
                        }
                    }
                    token.named("url") != null -> {
                        val ref = token.named("url")!!.trim().removeSurrounding("\"").removeSurrounding("'")
                        binary(referrer, ref)?.let { """url("${escapeCss(it)}")""" } ?: "url(\"\")"
                    }
                    else -> token.value // comment or ordinary CSS string
                }
            }

        suspend fun rewriteHtml(path: String, html: String): String =
            htmlTokens.replaceSuspending(html) { token ->
                val tag = token.named("rawtag") ?: token.named("tag")
                if (tag == null) token.value else {
                    val name = tag.lowercase()
                    val raw = token.named("rawbody")
                    val opening = token.named("rawopen") ?: token.value
                    val attrs = parseAttributes(opening, tag)
                    when {
                        name == "base" || name == "meta" && attrs["http-equiv"]?.trim()?.equals("refresh", true) == true -> ""
                        name == "style" && raw != null ->
                            renderTag(tag, attrs) + escapeRawEndTag(rewriteCss(path, raw, emptySet()), "style") +
                                token.value.drop(opening.length + raw.length)
                        name == "link" && attrs["rel"]?.split(htmlSpace)?.any { it.equals("stylesheet", true) } == true -> {
                            val reference = attrs["href"]
                            val css = reference?.let { stylesheet(path, it, emptySet()) }
                            val media = attrs["media"]?.let { """ media="${escapeAttribute(it)}"""" }.orEmpty()
                            css?.let { "<style$media>${escapeRawEndTag(it, "style")}</style>" }.orEmpty()
                        }
                        name == "script" && raw != null && "src" in attrs -> {
                            val ref = attrs["src"]
                            val scriptPath = ref?.let { resolve(path, it) }
                            val payload = scriptPath?.let { read(it) }
                            val js = payload?.textContent
                            if (js == null) {
                                if (payload != null) warn(scriptPath, payload.reason ?: "script was not readable as text")
                                ""
                            } else {
                                // A data URL embeds the exact script and retains defer/async/module semantics,
                                // including scripts whose source contains a literal closing HTML script tag.
                                val source = bounded(scriptPath, "data:text/javascript;base64," + Base64.encode(js.encodeToByteArray()))
                                if (source == null) "" else {
                                    attrs["src"] = source
                                    attrs.remove("integrity")
                                    attrs.remove("crossorigin")
                                    renderTag(tag, attrs) + "</script>"
                                }
                            }
                        }
                        else -> {
                            var changed = false
                            if (name == "a" || name == "area") {
                                for (attribute in listOf("href", "xlink:href", "target", "ping", "download")) {
                                    if (attribute in attrs && !(attribute.endsWith("href") && attrs[attribute]?.startsWith('#') == true)) {
                                        if (attribute.endsWith("href")) attrs[attribute]?.let { warn(it, "navigation disabled in preview") }
                                        attrs.remove(attribute)
                                        changed = true
                                    }
                                }
                            }
                            if (name in setOf("form", "input", "button")) {
                                for (attribute in listOf("action", "formaction", "target", "formtarget")) {
                                    if (attribute in attrs) {
                                        attrs.remove(attribute)
                                        changed = true
                                    }
                                }
                            }
                            attrs["style"]?.let {
                                attrs["style"] = rewriteCss(path, it, emptySet())
                                changed = true
                            }
                            if (name in setOf("img", "source", "video", "audio", "track")) {
                                for (attribute in listOf("src", "poster")) attrs[attribute]?.let {
                                    val replacement = binary(path, it)
                                    if (replacement == null) attrs.remove(attribute) else attrs[attribute] = replacement
                                    changed = true
                                }
                                if ("srcset" in attrs) {
                                    attrs.remove("srcset")?.let { warn(name, "srcset candidates are not bundled; using src when present") }
                                    changed = true
                                }
                            }
                            if (!changed) token.value else renderTag(tag, attrs) + token.value.drop(opening.length)
                        }
                    }
                }
            }
    }

    private fun MatchResult.named(name: String): String? = (groups as MatchNamedGroupCollection)[name]?.value

    private fun parseAttributes(opening: String, tag: String): MutableMap<String, String?> {
        val offset = opening.indexOf(tag) + tag.length
        val result = linkedMapOf<String, String?>()
        for (attr in attributeTokens.findAll(opening, offset)) {
            val name = attr.groupValues[1].lowercase()
            if (name !in result) result[name] = (attr.groups[2] ?: attr.groups[3] ?: attr.groups[4])
                ?.value?.let(::decodeEntities)
        }
        return result
    }

    private fun renderTag(name: String, attrs: Map<String, String?>): String = buildString {
        append('<').append(name)
        attrs.forEach { (key, value) ->
            append(' ').append(key)
            if (value != null) append("=\"").append(escapeAttribute(value)).append('"')
        }
        append('>')
    }

    private fun decodeEntities(text: String): String = entities.replace(text) {
        when (val entity = it.groupValues[1]) {
            "amp" -> "&"
            "quot" -> "\""
            "apos" -> "'"
            "lt" -> "<"
            "gt" -> ">"
            else -> {
                val code = if (entity.startsWith("#x", true)) entity.drop(2).toIntOrNull(16)
                    else entity.drop(1).toIntOrNull()
                if (code == null || code !in 1..0x10ffff || code in 0xd800..0xdfff) it.value
                else if (code <= 0xffff) code.toChar().toString()
                else {
                    val supplementary = code - 0x10000
                    (0xd800 + (supplementary shr 10)).toChar().toString() +
                        (0xdc00 + (supplementary and 0x3ff)).toChar()
                }
            }
        }
    }

    private fun escapeAttribute(value: String): String = value.replace("&", "&amp;").replace("\"", "&quot;")
        .replace("<", "&lt;").replace(">", "&gt;")

    private fun escapeCss(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\a ").replace("\r", "\\d ")

    private fun escapeRawEndTag(value: String, tag: String): String =
        Regex("</$tag", RegexOption.IGNORE_CASE).replace(value) { "\\3c " + it.value.drop(1) }

    private suspend fun Regex.replaceSuspending(text: String, replace: suspend (MatchResult) -> String): String {
        val result = StringBuilder(text.length)
        var index = 0
        for (token in findAll(text)) {
            currentCoroutineContext().ensureActive()
            result.append(text, index, token.range.first).append(replace(token))
            index = token.range.last + 1
        }
        return result.append(text, index, text.length).toString()
    }

    private val leadingDoctype = Regex("""^\s*<!doctype\s+[^>]*>""", RegexOption.IGNORE_CASE)
    private val htmlSpace = Regex("""[\t\n\f\r ]+""")
    private const val Attributes = """(?:[^<>"']|"[^"]*"|'[^']*')*"""
    private val htmlTokens = Regex(
        """<!--[\s\S]*?(?:-->|$)|(?<rawopen><(?<rawtag>script|style|textarea|title|xmp|iframe|noembed|noframes)(?=[\s/>])$Attributes>)(?<rawbody>[\s\S]*?)(?:</\k<rawtag>\s*>|$)|<(?<tag>[a-z][a-z0-9:-]*)(?=[\s/>])$Attributes>""",
        RegexOption.IGNORE_CASE,
    )
    private val attributeTokens = Regex("""([^\s"'<>/=`]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?""")
    private val entities = Regex("""&(amp|quot|apos|lt|gt|#[0-9]+|#[xX][0-9a-fA-F]+);""")
    private const val CssRef = """"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\s)'";]+"""
    private val cssTokens = Regex(
        """/\*[\s\S]*?(?:\*/|$)|@import\s+(?:url\(\s*(?<importurl>$CssRef)\s*\)|(?<importref>"[^"]*"|'[^']*'))(?<condition>[^;{}]*);|(?<![\w-])url\(\s*(?<url>$CssRef)\s*\)|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'""",
        RegexOption.IGNORE_CASE,
    )
    private val binaryMime = Regex("""(?:image|font|video|audio)/[a-z0-9.+-]+""")
    private val base64Characters = Regex("""[a-zA-Z0-9+/]*={0,2}""")
    private val mimeByExtension = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "gif" to "image/gif", "webp" to "image/webp", "avif" to "image/avif", "svg" to "image/svg+xml",
        "ico" to "image/x-icon", "bmp" to "image/bmp", "woff" to "font/woff", "woff2" to "font/woff2",
        "ttf" to "font/ttf", "otf" to "font/otf",
    )
}
