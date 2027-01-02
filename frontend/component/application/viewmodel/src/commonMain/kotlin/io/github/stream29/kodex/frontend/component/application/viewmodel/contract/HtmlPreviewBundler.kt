package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.io.encoding.Base64

internal object HtmlPreviewBundler {
    internal const val CSP = "default-src 'none'; script-src 'unsafe-inline' blob: data:; " +
        "style-src 'unsafe-inline' blob: data:; img-src data: blob:; font-src data: blob:; " +
        "media-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none';"
    private const val Meta = """<meta http-equiv="Content-Security-Policy" content="$CSP"><meta name="referrer" content="no-referrer">"""
    // Match the active target's default encodeToByteArray() replacement width for lone surrogates
    // (1 byte on JVM, 3 bytes on WasmJs) without allocating during per-string measurement.
    private val unpairedSurrogateBytes = Char(0xD800).toString().encodeToByteArray().size.toLong()

    private fun utf8ByteCount(text: String): Long {
        var i = 0
        var bytes = 0L
        while (i < text.length) {
            val ch = text[i++]
            bytes += when {
                ch.code < 0x80 -> 1L
                ch.code < 0x800 -> 2L
                ch.code in 0xD800..0xDBFF -> if (i < text.length && text[i].code in 0xDC00..0xDFFF) {
                    i++
                    4L
                } else {
                    unpairedSurrogateBytes
                }
                ch.code in 0xDC00..0xDFFF -> unpairedSurrogateBytes
                else -> 3L
            }
        }
        return bytes
    }

    internal fun resolveAssetReference(
        root: EnvironmentPath?,
        referencingFile: String,
        reference: String,
    ): String? = root?.resolve(reference, referencingFile = referencingFile)

    private data class CssText(val body: String, val leadingBom: Boolean)

    private data class ModuleKey(val scriptPath: String, val address: String)

    internal data class AssetPayloadAdmission(
        val chargedBytes: Long,
        val rejection: AssetPayloadRejection?,
    ) {
        val admitted: Boolean get() = rejection == null
    }

    internal enum class AssetPayloadRejection {
        CanonicalOutsideRoot,
        ExceedsBudget,
        NoPreviewableContent,
    }

    internal fun admitAssetPayload(
        root: EnvironmentPath?,
        payload: EnvironmentFilePayload,
        requestedBytes: Long,
    ): AssetPayloadAdmission {
        val textBytes = payload.textContent?.let(::utf8ByteCount) ?: 0L
        val binaryBytes = payload.binaryContent?.size?.toLong() ?: 0
        val size = maxOf(payload.sizeBytes, textBytes + binaryBytes)
        val chargedBytes = if (payload.preflightLimitBytes != null) 0L else size
        val canonical = EnvironmentPath.parse(payload.canonicalPath)
        val rejection = when {
            canonical == null || root == null || canonical !in root ->
                AssetPayloadRejection.CanonicalOutsideRoot
            size > requestedBytes ->
                AssetPayloadRejection.ExceedsBudget
            payload.kind == EnvironmentFileKind.TooLarge || (payload.textContent == null && binaryBytes == 0L) ->
                AssetPayloadRejection.NoPreviewableContent
            else -> null
        }
        return AssetPayloadAdmission(chargedBytes, rejection)
    }

    suspend fun bundle(
        environmentId: String,
        htmlBundleRoot: String?,
        htmlPath: String,
        htmlText: String,
        port: EnvironmentFilesPort,
        maxAssets: Int = 64,
        maxBytes: Long = 8L * 1024 * 1024,
    ): HtmlPreviewBundle {
        require(maxAssets >= 0 && maxBytes in 0..Int.MAX_VALUE.toLong())
        val context = BundleContext(environmentId, htmlBundleRoot, port, maxAssets, maxBytes)
        val processed = context.rewriteHtml(htmlPath, htmlText)
        return HtmlPreviewBundle(
            injectPreviewPolicy(processed) { port.htmlHeadRestoreScript },
            context.warnings(),
            context.warningsTruncated,
        )
    }

    private class BundleContext(
        private val environmentId: String,
        htmlBundleRoot: String?,
        private val port: EnvironmentFilesPort,
        private val maxAssets: Int,
        private var bytesLeft: Long,
    ) {
        private val root = htmlBundleRoot?.let(EnvironmentPath::parse)
        private val assets = mutableMapOf<String, EnvironmentFilePayload?>()
        private val moduleIds = mutableMapOf<ModuleKey, Int>()
        private val warnings = linkedSetOf<String>()
        var warningsTruncated: Boolean = false
            private set
        // Each use is charged separately, so repeated imports/URLs cannot expand without limit
        // even if the raw per-path fetch cache only charged the original file once.
        private var inlineLeft = bytesLeft * 2
        private var usesLeft = maxAssets.toLong() * 16

        fun warnings(): List<String> = warnings.toList()

        private fun warn(reference: String, detail: String) {
            if (warningsTruncated) return
            val entry = "${reference.take(160)}: ${detail.take(240)}"
            if (warnings.size < 120) warnings += entry
            else if (entry !in warnings) warningsTruncated = true
        }

        private fun resolve(referrer: String, reference: String): String? =
            HtmlPreviewBundler.resolveAssetReference(root, referrer, reference)
                .also { if (it == null) warn(reference, "external, invalid, or outside the selected root") }

        private suspend fun read(path: String): EnvironmentFilePayload? {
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
                port.readFile(EnvironmentFileLocation(environmentId, path), maxBytes = requestedBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                warn(path, failure.message?.let { "could not read asset ($it)" } ?: "could not read asset")
                null
            }
            val accepted = payload?.let { candidate ->
                val admission = admitAssetPayload(root, candidate, requestedBytes)
                bytesLeft = (bytesLeft - admission.chargedBytes.coerceIn(0, bytesLeft)).coerceAtLeast(0)
                when (admission.rejection) {
                    AssetPayloadRejection.CanonicalOutsideRoot -> {
                        warn(path, "canonical asset path is outside the selected root")
                        null
                    }
                    AssetPayloadRejection.ExceedsBudget -> {
                        val reason = candidate.reason?.takeIf {
                            candidate.kind == EnvironmentFileKind.TooLarge && it.isNotBlank()
                        }
                        warn(
                            path,
                            if (reason != null) "asset exceeds the remaining byte budget ($reason)"
                            else "asset exceeds the remaining byte budget",
                        )
                        null
                    }
                    AssetPayloadRejection.NoPreviewableContent -> {
                        val detail = if (candidate.kind == EnvironmentFileKind.TooLarge) {
                            candidate.reason?.takeIf { it.isNotBlank() } ?: "asset exceeds the preview limit"
                        } else {
                            candidate.reason ?: "asset has no previewable content"
                        }
                        warn(path, detail)
                        null
                    }
                    null -> candidate
                }
            }
            assets[path] = accepted
            return accepted
        }

        private fun charge(ref: String, bytes: Long): Boolean {
            if (bytes > inlineLeft) {
                warn(ref, "inline byte budget exhausted")
                return false
            }
            inlineLeft -= bytes
            return true
        }

        private inline fun inlineBase64(
            ref: String,
            prefix: String,
            suffix: String,
            rawByteCount: Long,
            bytes: () -> ByteArray,
        ): String? {
            val encodedBytes = 4L * ((rawByteCount + 2L) / 3L)
            val totalBytes = utf8ByteCount(prefix) + encodedBytes + utf8ByteCount(suffix)
            if (!charge(ref, totalBytes)) return null
            return prefix + Base64.encode(bytes()) + suffix
        }

        private suspend fun binary(referrer: String, rawReference: String): String? {
            val reference = rawReference.trim()
            // Embedded URLs require no port call; the CSP still limits where they can execute.
            if (reference.startsWith("data:", ignoreCase = true) || reference.startsWith('#')) return reference
            val path = resolve(referrer, reference) ?: return null
            val payload = read(path) ?: return null
            val mime = payload.mimeType?.substringBefore(';')?.trim()?.lowercase()
            val svgText = if (mime == "image/svg+xml") payload.textContent else null
            val binaryBytes = if (
                mime != "image/svg+xml" &&
                (payload.kind == EnvironmentFileKind.Image || mime?.startsWith("font/") == true)
            ) payload.binaryContent else null
            if (mime == null || !binaryMime.matches(mime) || (svgText == null && binaryBytes == null)) {
                warn(path, payload.reason ?: "unsupported image, font, or media asset")
                return null
            }
            val fragment = reference.substringAfter('#', "")
                .takeIf { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch in "-_." } }
            val prefix = "data:$mime;base64,"
            val suffix = fragment?.let { "#$it" }.orEmpty()
            // Only the isolated document needs self-contained URLs. The port carries raw bytes.
            return if (svgText != null) {
                inlineBase64(path, prefix, suffix, utf8ByteCount(svgText)) { svgText.encodeToByteArray() }
            } else {
                val raw = binaryBytes!!
                inlineBase64(path, prefix, suffix, raw.size.toLong()) { raw }
            }
        }

        private fun cssBomPrefix(leadingBom: Boolean, body: String): String =
            if (leadingBom || body.startsWith('\uFEFF')) "77u/" else ""

        private suspend fun <T> readAndRewriteStylesheet(
            referrer: String,
            reference: String,
            stack: Set<String>,
            output: MutableList<String>,
            beforeExpand: () -> Unit = {},
            trackOwnBytes: Boolean,
            finish: (path: String, entrySize: Int, ownBytes: Long, leadingBom: Boolean) -> T?,
        ): T? {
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
            // Flush the parent's pending buffer only after this sheet is confirmed readable,
            // so invalid or failed references do not split the parent's output segments.
            beforeExpand()
            val entrySize = output.size
            val body = css.removePrefix("\uFEFF")
            var ownBytes = 0L
            val leadingBom = rewriteCss(
                referrer = path,
                css = body,
                stack = stack + path,
                output = output,
                allowInlineImport = true,
                initialLeadingBom = body.length < css.length,
                onOwnSegment = if (trackOwnBytes) ({ ownBytes += utf8ByteCount(it) }) else null,
            )
            return finish(path, entrySize, ownBytes, leadingBom)
        }

        private suspend fun stylesheet(
            referrer: String,
            reference: String,
            stack: Set<String>,
            output: MutableList<String>,
            beforeExpand: () -> Unit = {},
        ): Boolean? = readAndRewriteStylesheet(
            referrer = referrer,
            reference = reference,
            stack = stack,
            output = output,
            beforeExpand = beforeExpand,
            trackOwnBytes = true,
        ) { path, entrySize, ownBytes, leadingBom ->
            if (!charge(path, ownBytes)) {
                // Roll back only this sheet and any descendants written after entrySize.
                while (output.size > entrySize) output.removeAt(output.lastIndex)
                null
            } else leadingBom
        }

        private suspend fun stylesheetDataUrl(
            referrer: String,
            reference: String,
        ): String? {
            val segments = mutableListOf<String>()
            return readAndRewriteStylesheet(
                referrer = referrer,
                reference = reference,
                stack = emptySet(),
                output = segments,
                trackOwnBytes = false,
            ) { path, _, _, leadingBom ->
                val body = joinSegments(segments)
                // UTF-8 BOM (EF BB BF) encodes to the complete 4-char Base64 group "77u/".
                val bomPrefix = cssBomPrefix(leadingBom, body)
                inlineBase64(
                    ref = path,
                    prefix = "data:text/css;charset=utf-8;base64,$bomPrefix",
                    suffix = "",
                    rawByteCount = utf8ByteCount(body),
                ) { body.encodeToByteArray() }
            }
        }

        private fun isUnchangedBinaryUrl(reference: String, replacement: String?): Boolean =
            replacement != null && replacement == reference.trimAsciiControl()

        private suspend fun rewriteCssToken(
            referrer: String,
            css: String,
            token: MatchResult,
            stack: Set<String>,
            output: MutableList<String>,
            entrySize: Int,
            buffer: StringBuilder?,
            allowInlineImport: Boolean,
            firstImportAlreadyChecked: Boolean,
            preserveUnchangedUrls: Boolean,
            onOwnSegment: ((String) -> Unit)?,
            onExpandLeadingBom: (Boolean) -> Unit,
            onFirstImportChecked: () -> Unit,
        ): String? = when {
            token.isCssImport() -> {
                val ref = (token.named("importref") ?: token.named("importurl"))!!.trim()
                    .removeSurrounding("\"").removeSurrounding("'")
                val condition = token.named("condition").orEmpty()
                // Inline only a stylesheet's sole leading unconditional @import (preceded only by
                // CSS whitespace/comments and followed by no other recognized @import).
                val expand = allowInlineImport && !firstImportAlreadyChecked &&
                    hasOnlyCssTriviaBefore(css, token.range.first) &&
                    condition.all(::isCssWhitespace) &&
                    !hasLaterCssImport(css, token.range.last + 1)
                onFirstImportChecked()
                if (expand) {
                    val atOutputStart = output.size == entrySize && (buffer == null || buffer.isEmpty())
                    val childBom = stylesheet(
                        referrer = referrer,
                        reference = ref,
                        stack = stack,
                        output = output,
                        beforeExpand = { if (buffer != null) flushBuffer(buffer, output, onOwnSegment) },
                    )
                    if (childBom != null && atOutputStart && childBom) onExpandLeadingBom(true)
                    ""
                } else {
                    val childSegments = mutableListOf<String>()
                    val childBom = stylesheet(
                        referrer = referrer,
                        reference = ref,
                        stack = stack,
                        output = childSegments,
                    )
                    if (childBom == null) "" else {
                        val imported = CssText(joinSegments(childSegments), childBom)
                        // UTF-8 BOM (EF BB BF) encodes to the complete 4-char Base64 group "77u/".
                        // Keep the browser's import grammar (media, layer, supports) and raw condition unchanged.
                        val bomPrefix = cssBomPrefix(imported.leadingBom, imported.body)
                        inlineBase64(
                            ref = ref,
                            prefix = """@import url("data:text/css;base64,$bomPrefix""",
                            suffix = "\")$condition;",
                            rawByteCount = utf8ByteCount(imported.body),
                        ) { imported.body.encodeToByteArray() }.orEmpty()
                    }
                }
            }
            token.named("url") != null -> {
                val ref = token.named("url")!!.trim().removeSurrounding("\"").removeSurrounding("'")
                val replacement = binary(referrer, ref)
                if (preserveUnchangedUrls && isUnchangedBinaryUrl(ref, replacement)) null
                else replacement?.let { """url("${escapeCss(it)}")""" } ?: "url(\"\")"
            }
            else -> null // comment or ordinary CSS string
        }

        private fun flushBuffer(
            buffer: StringBuilder,
            output: MutableList<String>,
            onOwnSegment: ((String) -> Unit)?,
        ) {
            if (buffer.isEmpty()) return
            val segment = buffer.toString()
            buffer.setLength(0)
            output.add(segment)
            onOwnSegment?.invoke(segment)
        }

        private suspend fun rewriteCss(
            referrer: String,
            css: String,
            stack: Set<String>,
            output: MutableList<String>,
            allowInlineImport: Boolean,
            initialLeadingBom: Boolean = false,
            onOwnSegment: ((String) -> Unit)? = null,
        ): Boolean {
            val entrySize = output.size
            var leadingBom = initialLeadingBom
            var checkedFirstImport = false
            val tail = cssTokens.replaceSuspending(css) { token, buffer ->
                rewriteCssToken(
                    referrer = referrer,
                    css = css,
                    token = token,
                    stack = stack,
                    output = output,
                    entrySize = entrySize,
                    buffer = buffer,
                    allowInlineImport = allowInlineImport,
                    firstImportAlreadyChecked = checkedFirstImport,
                    preserveUnchangedUrls = false,
                    onOwnSegment = onOwnSegment,
                    onExpandLeadingBom = { if (it) leadingBom = true },
                    onFirstImportChecked = { checkedFirstImport = true },
                ) ?: token.value
            }
            if (tail.isNotEmpty()) {
                output.add(tail)
                onOwnSegment?.invoke(tail)
            }
            return leadingBom
        }

        private suspend fun rewriteStyleAttribute(path: String, rawAttr: RawAttribute): String? {
            val rawValue = rawAttr.value
            val quote = rawAttr.quote
            val escapeSingleQuote = quote == '\''
            val decoded = decodeEntities(rawValue)
            val entityMap = EntityMap(rawValue)
            val unusedOutput = mutableListOf<String>()
            var checkedFirstImport = false
            var rawCursor = 0
            var changed = false
            var result: StringBuilder? = null
            fun appendRawSlice(start: Int, end: Int, target: StringBuilder) {
                if (quote == null) {
                    var i = start
                    while (i < end) {
                        val ch = rawValue[i++]
                        if (ch == '"') target.append("&quot;") else target.append(ch)
                    }
                } else {
                    target.append(rawValue, start, end)
                }
            }
            for (token in cssTokens.findAll(decoded)) {
                currentCoroutineContext().ensureActive()
                val replacement = rewriteCssToken(
                    referrer = path,
                    css = decoded,
                    token = token,
                    stack = emptySet(),
                    output = unusedOutput,
                    entrySize = 0,
                    buffer = null,
                    allowInlineImport = false,
                    firstImportAlreadyChecked = checkedFirstImport,
                    preserveUnchangedUrls = true,
                    onOwnSegment = null,
                    onExpandLeadingBom = {},
                    onFirstImportChecked = { checkedFirstImport = true },
                ) ?: continue
                val rawStart = entityMap.rawIndex(token.range.first)
                val rawEnd = entityMap.rawIndex(token.range.last + 1)
                val out = result ?: StringBuilder(rawValue.length + replacement.length + 2).also {
                    it.append(quote ?: '"')
                    result = it
                }
                appendRawSlice(rawCursor, rawStart, out)
                out.append(escapeAttribute(replacement, escapeSingleQuote = escapeSingleQuote))
                rawCursor = rawEnd
                changed = true
            }
            if (!changed) return null
            val out = result!!
            appendRawSlice(rawCursor, rawValue.length, out)
            out.append(quote ?: '"')
            return out.toString()
        }

        suspend fun rewriteHtml(path: String, html: String): String =
            htmlTokens.replaceSuspending(html) { token, _ ->
                val tag = token.named("rawtag") ?: token.named("tag")
                if (tag == null) token.value else {
                    val name = tag.lowercase()
                    val raw = token.named("rawbody")
                    val opening = token.named("rawopen") ?: token.value
                    val attrs = OpeningTag(opening, tag)
                    when {
                        name == "base" || name == "meta" && attrs["http-equiv"]?.trim()?.equals("refresh", true) == true -> ""
                        name == "style" && raw != null -> {
                            val segments = mutableListOf<String>()
                            rewriteCss(path, raw, emptySet(), segments, allowInlineImport = true)
                            opening + escapeRawEndTag(joinSegments(segments), "style") +
                                token.value.drop(opening.length + raw.length)
                        }
                        name == "link" && attrs["rel"]?.split(htmlSpace)?.any { it.equals("stylesheet", true) } == true -> {
                            val reference = attrs["href"]
                            val href = reference?.let { stylesheetDataUrl(path, it) }
                            if (href == null) "" else {
                                attrs.replaceValue("href", href)
                                attrs.remove("integrity")
                                attrs.remove("crossorigin")
                                attrs.remove("imagesrcset")
                                attrs.render() + token.value.drop(opening.length)
                            }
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
                                val moduleKey = if (attrs["type"]?.isModuleScriptType() == true) {
                                    ModuleKey(scriptPath, port.htmlModuleAddress(path, ref))
                                } else null
                                val moduleId = moduleKey?.let { moduleIds[it] ?: moduleIds.size }
                                val suffix = moduleId?.let { "#$it" }.orEmpty()
                                val source = inlineBase64(
                                    ref = scriptPath,
                                    prefix = "data:text/javascript;base64,",
                                    suffix = suffix,
                                    rawByteCount = utf8ByteCount(js),
                                ) { js.encodeToByteArray() }
                                if (source == null) "" else {
                                    if (moduleKey != null && moduleId != null && moduleKey !in moduleIds) {
                                        moduleIds[moduleKey] = moduleId
                                    }
                                    attrs.replaceValue("src", source)
                                    attrs.remove("integrity")
                                    attrs.remove("crossorigin")
                                    val closing = token.value.drop(opening.length + raw.length)
                                    attrs.render() + closing.ifEmpty { "</script>" }
                                }
                            }
                        }
                        else -> {
                            if (name == "a" || name == "area") {
                                for (attribute in listOf("href", "xlink:href", "target", "ping", "download")) {
                                    if (attribute in attrs && !(attribute.endsWith("href") && attrs[attribute]?.startsWith('#') == true)) {
                                        if (attribute.endsWith("href")) attrs[attribute]?.let { warn(it, "navigation disabled in preview") }
                                        attrs.remove(attribute)
                                    }
                                }
                            }
                            if (name in setOf("form", "input", "button")) {
                                for (attribute in listOf("action", "formaction", "target", "formtarget")) {
                                    attrs.remove(attribute)
                                }
                            }
                            attrs.rawAttribute("style")?.let { rawStyle ->
                                attrs.replaceDelimitedValue("style", rewriteStyleAttribute(path, rawStyle))
                            }
                            if (name in setOf("img", "source", "video", "audio", "track")) {
                                for (attribute in listOf("src", "poster")) attrs[attribute]?.let {
                                    val replacement = binary(path, it)
                                    when {
                                        replacement == null -> attrs.remove(attribute)
                                        !isUnchangedBinaryUrl(it, replacement) -> attrs.replaceValue(attribute, replacement)
                                    }
                                }
                                if ("srcset" in attrs) {
                                    attrs.remove("srcset")
                                    warn(name, "srcset candidates are not bundled; using src when present")
                                }
                            }
                            attrs.render() + token.value.drop(opening.length)
                        }
                    }
                }
            }
    }

    private fun MatchResult.named(name: String): String? = (groups as MatchNamedGroupCollection)[name]?.value

    private fun MatchResult.isCssImport(): Boolean =
        named("importref") != null || named("importurl") != null

    private fun isCssWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000C'

    private fun hasOnlyCssTriviaBefore(css: String, end: Int): Boolean {
        var i = 0
        while (i < end) {
            when {
                isCssWhitespace(css[i]) -> i++
                css[i] == '/' && i + 1 < end && css[i + 1] == '*' -> {
                    val close = css.indexOf("*/", startIndex = i + 2)
                    if (close < 0 || close + 2 > end) return false
                    i = close + 2
                }
                else -> return false
            }
        }
        return true
    }

    private suspend fun hasLaterCssImport(css: String, startIndex: Int): Boolean {
        for (later in cssTokens.findAll(css, startIndex)) {
            currentCoroutineContext().ensureActive()
            if (later.isCssImport()) return true
        }
        return false
    }

    private class RawAttribute(val value: String, val quote: Char?)

    private fun MatchResult.valueGroup(): MatchGroup? = groups[2] ?: groups[3] ?: groups[4]

    private fun MatchResult.rawValue(): String? = valueGroup()?.value

    private fun String.asciiLowercase(): String {
        var changed = false
        for (ch in this) if (ch in 'A'..'Z') { changed = true; break }
        if (!changed) return this
        return buildString(length) {
            for (ch in this@asciiLowercase) append(if (ch in 'A'..'Z') ch + ('a' - 'A') else ch)
        }
    }

    private fun String.trimAsciiControl(): String = trim { it <= ' ' }

    private fun String.isModuleScriptType(): Boolean =
        trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '\u000C' }.asciiLowercase() == "module"

    private class OpeningTag(private val opening: String, tag: String) {
        private val offset = opening.indexOf(tag) + tag.length
        private val firstMatches = linkedMapOf<String, MatchResult>()
        private val edits = mutableMapOf<String, String?>()

        init {
            for (attr in attributeTokens.findAll(opening, offset)) {
                val key = attr.groupValues[1].asciiLowercase()
                if (key !in firstMatches) firstMatches[key] = attr
            }
        }

        operator fun contains(name: String): Boolean = name in firstMatches

        operator fun get(name: String): String? =
            firstMatches[name]?.rawValue()?.let(::decodeEntities)

        fun rawAttribute(name: String): RawAttribute? {
            val match = firstMatches[name] ?: return null
            return when {
                match.groups[2] != null -> RawAttribute(match.groups[2]!!.value, '"')
                match.groups[3] != null -> RawAttribute(match.groups[3]!!.value, '\'')
                match.groups[4] != null -> RawAttribute(match.groups[4]!!.value, null)
                else -> null
            }
        }

        fun remove(name: String) {
            if (name in firstMatches) edits[name] = null
        }

        fun replaceValue(name: String, value: String) {
            val raw = firstMatches[name]?.rawValue() ?: return
            if (decodeEntities(raw) == value) return
            edits[name] = "\"${escapeAttribute(value)}\""
        }

        fun replaceDelimitedValue(name: String, delimited: String?) {
            if (firstMatches[name]?.rawValue() == null || delimited == null) return
            edits[name] = delimited
        }

        fun render(): String {
            if (edits.isEmpty()) return opening
            val result = StringBuilder(opening.length)
            var cursor = 0
            val replaced = mutableSetOf<String>()
            for (attr in attributeTokens.findAll(opening, offset)) {
                val key = attr.groupValues[1].asciiLowercase()
                if (key !in edits) continue
                val replacement = edits[key]
                if (replacement == null) {
                    result.append(opening, cursor, attr.range.first)
                    cursor = attr.range.last + 1
                    if (cursor < opening.length && opening[cursor] == '>' && result.isNotEmpty() && result.last() == '/') {
                        result.append(' ')
                    }
                } else if (replaced.add(key)) {
                    val valueGroup = attr.valueGroup() ?: continue
                    val quoteCount = if (attr.groups[2] != null || attr.groups[3] != null) 2 else 0
                    val valueEnd = attr.range.last + 1
                    val valueStart = valueEnd - valueGroup.value.length - quoteCount
                    result.append(opening, cursor, valueStart).append(replacement)
                    cursor = valueEnd
                }
            }
            return result.append(opening, cursor, opening.length).toString()
        }
    }

    private class EntityMap(raw: String) {
        private val matches = entities.findAll(raw).iterator()
        private var pending: MatchResult? = if (matches.hasNext()) matches.next() else null
        private var rawMinusDecoded = 0

        fun rawIndex(decodedBoundary: Int): Int {
            while (true) {
                val match = pending ?: break
                val decodedStart = match.range.first - rawMinusDecoded
                val decodedLen = decodeEntity(match).length
                if (decodedStart + decodedLen > decodedBoundary) break
                rawMinusDecoded += (match.range.last + 1 - match.range.first) - decodedLen
                pending = if (matches.hasNext()) matches.next() else null
            }
            return decodedBoundary + rawMinusDecoded
        }
    }

    private fun decodeEntity(match: MatchResult): String = when (val entity = match.groupValues[1]) {
        "amp" -> "&"
        "quot" -> "\""
        "apos" -> "'"
        "lt" -> "<"
        "gt" -> ">"
        else -> {
            val code = if (entity.startsWith("#x", true)) entity.drop(2).toIntOrNull(16)
                else entity.drop(1).toIntOrNull()
            if (code == null || code !in 1..0x10ffff || code in 0xd800..0xdfff) match.value
            else if (code <= 0xffff) code.toChar().toString()
            else {
                val supplementary = code - 0x10000
                (0xd800 + (supplementary shr 10)).toChar().toString() +
                    (0xdc00 + (supplementary and 0x3ff)).toChar()
            }
        }
    }

    private fun decodeEntities(text: String): String = entities.replace(text, ::decodeEntity)

    private fun escapeAttribute(value: String, escapeSingleQuote: Boolean = false): String {
        val escaped = value.replace("&", "&amp;").replace("\"", "&quot;")
            .replace("<", "&lt;").replace(">", "&gt;")
        return if (escapeSingleQuote) escaped.replace("'", "&apos;") else escaped
    }

    private fun escapeCss(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\a ").replace("\r", "\\d ")

    private fun escapeRawEndTag(value: String, tag: String): String =
        Regex("</$tag", RegexOption.IGNORE_CASE).replace(value) { "\\3c " + it.value.drop(1) }

    private fun joinSegments(segments: List<String>): String = when (segments.size) {
        0 -> ""
        1 -> segments[0]
        else -> {
            var length = 0
            for (segment in segments) length += segment.length
            buildString(length) {
                for (segment in segments) append(segment)
            }
        }
    }

    private suspend fun Regex.replaceSuspending(
        text: String,
        replace: suspend (MatchResult, StringBuilder) -> String,
    ): String {
        val result = StringBuilder(text.length)
        var index = 0
        for (token in findAll(text)) {
            currentCoroutineContext().ensureActive()
            result.append(text, index, token.range.first)
            result.append(replace(token, result))
            index = token.range.last + 1
        }
        return result.append(text, index, text.length).toString()
    }

    private class HoistedAttr(val start: Int, val end: Int)

    private class StructureTag(
        val start: Int,
        val end: Int,
        val hoisted: List<HoistedAttr>,
    )

    private fun isHtmlWhitespace(ch: Char): Boolean =
        ch == '\t' || ch == '\n' || ch == '\u000C' || ch == '\r' || ch == ' '

    private fun matchesAsciiIgnoreCase(text: String, start: Int, lowerPattern: String): Boolean {
        if (start + lowerPattern.length > text.length) return false
        for (i in lowerPattern.indices) {
            val ch = text[start + i]
            val folded = if (ch in 'A'..'Z') ch + ('a' - 'A') else ch
            if (folded != lowerPattern[i]) return false
        }
        return true
    }

    private fun skipCommentEnd(html: String, startAfterOpen: Int): Int? {
        val len = html.length
        if (startAfterOpen < len && html[startAfterOpen] == '>') return startAfterOpen + 1
        if (html.startsWith("->", startAfterOpen)) return startAfterOpen + 2
        var i = startAfterOpen
        while (i < len) {
            if (html.startsWith("-->", i)) return i + 3
            if (html.startsWith("--!>", i)) return i + 4
            i++
        }
        return null
    }

    private fun skipWhitespaceCharRef(html: String, start: Int): Int? {
        val len = html.length
        if (html.startsWith("&Tab;", start)) return start + 5
        if (html.startsWith("&NewLine;", start)) return start + 9
        if (start + 2 >= len || html[start + 1] != '#') return null
        val isHex = html[start + 2] == 'x' || html[start + 2] == 'X'
        var i = if (isHex) start + 3 else start + 2
        val digitStart = i
        var value = 0
        while (i < len) {
            val ch = html[i]
            val digit = when {
                ch in '0'..'9' -> ch - '0'
                isHex && ch in 'a'..'f' -> ch - 'a' + 10
                isHex && ch in 'A'..'F' -> ch - 'A' + 10
                else -> break
            }
            // Cap above 0x20 so arbitrary leading zeros or huge digits cannot overflow.
            value = if (value > 0x20) 0x21 else value * (if (isHex) 16 else 10) + digit
            i++
        }
        if (i == digitStart || i >= len || html[i] != ';') return null
        return if (value == 0x09 || value == 0x0A || value == 0x0C || value == 0x0D || value == 0x20) {
            i + 1
        } else null
    }

    private fun skipPrologueTrivia(html: String, start: Int): Int {
        var cursor = start
        while (cursor < html.length) {
            when {
                isHtmlWhitespace(html[cursor]) -> cursor++
                html.startsWith("<!--", cursor) -> cursor = skipCommentEnd(html, cursor + 4) ?: break
                html[cursor] == '&' -> cursor = skipWhitespaceCharRef(html, cursor) ?: break
                else -> break
            }
        }
        return cursor
    }

    private fun skipDoctype(html: String, start: Int): Int? {
        if (start + 10 > html.length || html[start] != '<' || html[start + 1] != '!') return null
        if (!matchesAsciiIgnoreCase(html, start + 2, "doctype") || !isHtmlWhitespace(html[start + 9])) return null
        val gt = html.indexOf('>', startIndex = start + 10)
        return if (gt < 0) null else gt + 1
    }

    private fun parseStructureStartTag(html: String, start: Int, lowerTagName: String): StructureTag? {
        val len = html.length
        if (start >= len || html[start] != '<') return null
        val nameStart = start + 1
        val nameEnd = nameStart + lowerTagName.length
        if (nameEnd >= len || !matchesAsciiIgnoreCase(html, nameStart, lowerTagName)) return null
        var i = nameEnd
        val hoisted = mutableListOf<HoistedAttr>()
        while (true) {
            val leadStart = i
            while (i < len && isHtmlWhitespace(html[i])) i++
            if (i >= len || html[i] == '\u0000') return null
            if (html[i] == '>') return StructureTag(start, i + 1, hoisted)
            if (i == leadStart) return null

            val attrNameStart = i
            while (i < len) {
                val c = html[i]
                if (isHtmlWhitespace(c) || c == '=' || c == '>') break
                if (c == '\u0000' || c == '/' || c == '\'' || c == '"' || c == '<' || c.code < 0x20 || c.code == 0x7F) {
                    return null
                }
                i++
            }
            val attrNameEnd = i
            if (attrNameEnd == attrNameStart) return null

            var j = i
            while (j < len && isHtmlWhitespace(html[j])) j++
            if (j >= len || html[j] == '\u0000') return null

            val attrEnd: Int
            if (html[j] == '=') {
                j++
                while (j < len && isHtmlWhitespace(html[j])) j++
                if (j >= len || html[j] == '\u0000') return null
                val firstVal = html[j]
                if (firstVal == '"' || firstVal == '\'') {
                    j++
                    while (j < len && html[j] != firstVal) {
                        if (html[j] == '\u0000') return null
                        j++
                    }
                    if (j >= len) return null
                    attrEnd = j + 1
                } else {
                    val valStart = j
                    while (j < len) {
                        val c = html[j]
                        if (isHtmlWhitespace(c) || c == '>') break
                        if (c == '\u0000' || c == '\'' || c == '"' || c == '<' || c == '=' || c == '`') return null
                        j++
                    }
                    if (j == valStart) return null
                    attrEnd = j
                }
            } else {
                attrEnd = attrNameEnd
            }

            val attrNameLen = attrNameEnd - attrNameStart
            val isHoisted = (attrNameLen == 5 && matchesAsciiIgnoreCase(html, attrNameStart, "style")) ||
                (attrNameLen > 2 && matchesAsciiIgnoreCase(html, attrNameStart, "on"))
            if (isHoisted) hoisted.add(HoistedAttr(leadStart, attrEnd))
            i = attrEnd
        }
    }

    private fun appendWithoutHoisted(target: StringBuilder, html: String, tag: StructureTag) {
        var cursor = tag.start
        for (attr in tag.hoisted) {
            target.append(html, cursor, attr.start)
            cursor = attr.end
        }
        target.append(html, cursor, tag.end)
    }

    private fun hoistedAttributes(html: String, tag: StructureTag?): String {
        if (tag == null || tag.hoisted.isEmpty()) return ""
        return buildString {
            for (attr in tag.hoisted) append(html, attr.start, attr.end)
        }
    }

    internal fun validateHeadRestoreScript(script: String): String {
        require(script.isNotBlank()) { "HTML preview head restore script must not be blank." }
        require('\u0000' !in script) { "HTML preview head restore script contains forbidden NUL byte." }
        require('\r' !in script) { "HTML preview head restore script contains forbidden CR character." }
        require(!script.contains("</script", ignoreCase = true)) {
            "HTML preview head restore script contains forbidden '</script' sequence."
        }
        require("<!--" !in script) { "HTML preview head restore script contains forbidden '<!--' sequence." }
        require(!script.trimStart().startsWith("<script", ignoreCase = true)) {
            "HTML preview head restore script must be a tag-free script body."
        }
        return script
    }

    internal fun injectPreviewPolicy(
        processed: String,
        headRestoreScript: () -> String,
    ): String {
        var cursor = skipPrologueTrivia(processed, if (processed.startsWith('\uFEFF')) 1 else 0)
        val doctypeEnd = skipDoctype(processed, cursor)
        if (doctypeEnd != null) {
            cursor = skipPrologueTrivia(processed, doctypeEnd)
        }
        val htmlTag = parseStructureStartTag(processed, cursor, "html")
        if (htmlTag != null) {
            cursor = skipPrologueTrivia(processed, htmlTag.end)
        }
        val headTag = parseStructureStartTag(processed, cursor, "head")
        val prefixEnd = headTag?.end ?: cursor
        val htmlHoisted = hoistedAttributes(processed, htmlTag)
        val headHoisted = hoistedAttributes(processed, headTag)
        if (htmlHoisted.isEmpty() && headHoisted.isEmpty()) {
            return processed.substring(0, prefixEnd) + Meta + processed.substring(prefixEnd)
        }
        val restoreScriptBody = if (headHoisted.isNotEmpty()) validateHeadRestoreScript(headRestoreScript()) else null
        return buildString(processed.length + Meta.length + (restoreScriptBody?.length ?: 0) + 80) {
            var copyCursor = 0
            if (htmlTag != null && htmlHoisted.isNotEmpty()) {
                append(processed, copyCursor, htmlTag.start)
                appendWithoutHoisted(this, processed, htmlTag)
                copyCursor = htmlTag.end
            }
            if (headTag != null && headHoisted.isNotEmpty()) {
                append(processed, copyCursor, headTag.start)
                appendWithoutHoisted(this, processed, headTag)
                copyCursor = headTag.end
            }
            append(processed, copyCursor, prefixEnd)
            append(Meta)
            if (htmlHoisted.isNotEmpty()) {
                append("<html").append(htmlHoisted).append('>')
            }
            if (restoreScriptBody != null) {
                append("<template><div").append(headHoisted).append("></div></template>")
                append("<script>").append(restoreScriptBody).append("</script>")
            }
            append(processed, prefixEnd, processed.length)
        }
    }

    private val htmlSpace = Regex("""[\t\n\f\r ]+""")
    private const val Attributes = """(?:[^<>"']|"[^"]*"|'[^']*')*"""
    private val htmlTokens = Regex(
        """<!--[\s\S]*?(?:-->|$)|(?<rawopen><(?<rawtag>script|style|textarea|title|xmp|iframe|noembed|noframes)(?=[\s/>])$Attributes>)(?<rawbody>[\s\S]*?)(?:</\k<rawtag>\s*>|$)|<(?<tag>[a-z][a-z0-9:-]*)(?=[\s/>])$Attributes>""",
        RegexOption.IGNORE_CASE,
    )
    private val attributeTokens = Regex("""([^\t\n\f\r "'<>/=]+)(?:[\t\n\f\r ]*=[\t\n\f\r ]*(?:"([^"]*)"|'([^']*)'|([^\t\n\f\r >]+)))?""")
    private val entities = Regex("""&(amp|quot|apos|lt|gt|#[0-9]+|#[xX][0-9a-fA-F]+);""")
    private const val CssRef = """"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\s)'";]+"""
    private val cssTokens = Regex(
        """/\*[\s\S]*?(?:\*/|$)|@import\s+(?:url\(\s*(?<importurl>$CssRef)\s*\)|(?<importref>"[^"]*"|'[^']*'))(?<condition>[^;{}]*);|(?<![\w-])url\(\s*(?<url>$CssRef)\s*\)|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'""",
        RegexOption.IGNORE_CASE,
    )
    private val binaryMime = Regex("""(?:image|font|video|audio)/[a-z0-9.+-]+""")
}
