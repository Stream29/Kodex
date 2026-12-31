package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic

private const val ReplacementChar: Char = '\uFFFD'
private const val InlineMediaPlaceholder: String = "[inline media redacted]"
private const val DataSchemePrefix: String = "data:"
private const val MaxDataUriHeaderLength: Int = 256

private val InlineMediaMajorTypes: Set<String> = setOf("image", "audio", "video", "font")
private val InlineMediaApplicationSubtypes: Set<String> = setOf(
    "octet-stream",
    "pdf",
    "zip",
    "gzip",
    "x-gzip",
    "ogg",
    "wasm",
)

public actual fun sanitizeContextInspectionText(text: String): String {
    if (text.isEmpty()) return ""
    val withoutControlsAndBadSurrogates = stripTerminalControlsAndReplaceUnpairedSurrogates(text)
    val withoutInlineMedia = rejectInlineMediaPayloads(withoutControlsAndBadSurrogates)
    return redactMcpDiagnostic(withoutInlineMedia).protectDiagnosticCredentials()
}

private fun stripTerminalControlsAndReplaceUnpairedSurrogates(text: String): String {
    val length = text.length
    var out: StringBuilder? = null
    var index = 0
    while (index < length) {
        val ch = text[index]
        val code = ch.code
        when {
            ch == '\u001B' -> {
                out = ensureBuilder(out, text, index)
                index = skipEscSequence(text, index)
            }
            code == 0x9B -> {
                out = ensureBuilder(out, text, index)
                index = skipCsiBody(text, index + 1)
            }
            code == 0x90 || code == 0x98 || code == 0x9D || code == 0x9E || code == 0x9F -> {
                out = ensureBuilder(out, text, index)
                index = skipControlStringBody(text, index + 1)
            }
            isDisallowedControlChar(code) -> {
                out = ensureBuilder(out, text, index)
                index += 1
            }
            ch.isHighSurrogate() -> {
                if (index + 1 < length && text[index + 1].isLowSurrogate()) {
                    out?.append(ch)?.append(text[index + 1])
                    index += 2
                } else {
                    val builder = ensureBuilder(out, text, index)
                    out = builder
                    builder.append(ReplacementChar)
                    index += 1
                }
            }
            ch.isLowSurrogate() -> {
                val builder = ensureBuilder(out, text, index)
                out = builder
                builder.append(ReplacementChar)
                index += 1
            }
            else -> {
                out?.append(ch)
                index += 1
            }
        }
    }
    return out?.toString() ?: text
}

private fun ensureBuilder(current: StringBuilder?, text: String, prefixEnd: Int): StringBuilder =
    current ?: StringBuilder(text.length).apply { append(text, 0, prefixEnd) }

private fun isDisallowedControlChar(code: Int): Boolean = when {
    code == 0x09 || code == 0x0A -> false
    code < 0x20 -> true
    code == 0x7F -> true
    code in 0x80..0x9F -> true
    else -> false
}

private fun skipEscSequence(text: String, escIndex: Int): Int {
    val length = text.length
    val nextIndex = escIndex + 1
    if (nextIndex >= length) return length
    val next = text[nextIndex]
    val nextCode = next.code
    return when (next) {
        '[' -> skipCsiBody(text, nextIndex + 1)
        ']', 'P', 'X', '^', '_' -> skipControlStringBody(text, nextIndex + 1)
        else -> when {
            nextCode in 0x20..0x2F -> {
                var i = nextIndex + 1
                while (i < length && text[i].code in 0x20..0x2F) i += 1
                if (i < length && text[i].code in 0x30..0x7E) i + 1 else i
            }
            nextCode in 0x30..0x7E -> nextIndex + 1
            else -> nextIndex
        }
    }
}

private fun skipCsiBody(text: String, startIndex: Int): Int {
    val length = text.length
    var i = startIndex
    while (i < length && text[i].code in 0x30..0x3F) i += 1
    while (i < length && text[i].code in 0x20..0x2F) i += 1
    if (i < length && text[i].code in 0x40..0x7E) i += 1
    return i
}

private fun skipControlStringBody(text: String, startIndex: Int): Int {
    val length = text.length
    var i = startIndex
    while (i < length) {
        val ch = text[i]
        when (ch) {
            '\u0007', '\u009C', '\u0018', '\u001A' -> return i + 1
            '\u001B' -> return if (i + 1 < length && text[i + 1] == '\\') i + 2 else i
            '\n', '\r' -> return i
            else -> i += 1
        }
    }
    return length
}

private data class DataUriHeaderMatch(
    val commaIndex: Int,
    val isBase64: Boolean,
)

private fun rejectInlineMediaPayloads(text: String): String {
    val length = text.length
    var out: StringBuilder? = null
    var index = 0
    while (index < length) {
        val ch = text[index]
        if (
            (ch == 'd' || ch == 'D') &&
            isDataSchemeBoundary(text, index) &&
            text.regionMatches(index, DataSchemePrefix, 0, DataSchemePrefix.length, ignoreCase = true)
        ) {
            val header = parseInlineMediaDataUriHeader(text, index + DataSchemePrefix.length)
            if (header != null) {
                val builder = ensureBuilder(out, text, index)
                out = builder
                builder.append(InlineMediaPlaceholder)
                index = skipInlineMediaPayload(text, index, header)
                continue
            }
        }
        out?.append(ch)
        index += 1
    }
    return out?.toString() ?: text
}

private fun isDataSchemeBoundary(text: String, index: Int): Boolean {
    if (index == 0) return true
    val prev = text[index - 1]
    return !(prev.isLetterOrDigit() || prev == '_' || prev == '-')
}

private fun parseInlineMediaDataUriHeader(text: String, headerStart: Int): DataUriHeaderMatch? {
    val length = text.length
    val scanLimit = minOf(length, headerStart + MaxDataUriHeaderLength)
    var commaIndex = -1
    var i = headerStart
    while (i < scanLimit) {
        val ch = text[i]
        if (ch == ',') {
            commaIndex = i
            break
        }
        if (!isDataHeaderChar(ch)) return null
        i += 1
    }
    if (commaIndex < 0) return null

    val header = text.substring(headerStart, commaIndex)
    if (header.isEmpty()) return null
    val parts = header.split(';')
    val mediaTypePart = parts[0]
    var isMediaType = false
    if (mediaTypePart.isNotEmpty()) {
        val slash = mediaTypePart.indexOf('/')
        if (slash <= 0 || slash >= mediaTypePart.lastIndex || mediaTypePart.indexOf('/', slash + 1) >= 0) {
            return null
        }
        val major = mediaTypePart.substring(0, slash).lowercase()
        val minor = mediaTypePart.substring(slash + 1).lowercase()
        if (!isMimeToken(major) || !isMimeToken(minor)) return null
        isMediaType = major in InlineMediaMajorTypes ||
            (major == "application" && minor in InlineMediaApplicationSubtypes)
    }

    var isBase64 = false
    for (partIndex in 1 until parts.size) {
        val param = parts[partIndex].trim()
        if (param.isEmpty()) return null
        val eq = param.indexOf('=')
        if (eq < 0) {
            if (!isMimeToken(param)) return null
            if (param.equals("base64", ignoreCase = true)) {
                isBase64 = true
            }
        } else {
            val name = param.substring(0, eq).trim()
            val value = param.substring(eq + 1).trim()
            if (!isMimeToken(name) || !isMimeToken(value)) return null
        }
    }

    if (!isMediaType && !isBase64) return null
    return DataUriHeaderMatch(commaIndex = commaIndex, isBase64 = isBase64)
}

private fun skipInlineMediaPayload(
    text: String,
    schemeStart: Int,
    header: DataUriHeaderMatch,
): Int {
    val length = text.length
    val payloadStart = header.commaIndex + 1
    if (header.isBase64) {
        var i = payloadStart
        while (i < length && isBase64PayloadChar(text[i])) i += 1
        return i
    }

    val enclosingQuote = if (schemeStart > 0 && (text[schemeStart - 1] == '"' || text[schemeStart - 1] == '\'')) {
        text[schemeStart - 1]
    } else {
        null
    }
    if (enclosingQuote != null) {
        var i = payloadStart
        while (i < length && text[i] != enclosingQuote && text[i] != '\n') {
            if (enclosingQuote == '"' && text[i] == '\\' && i + 1 < length && text[i + 1] == '"') {
                i += 2
            } else {
                i += 1
            }
        }
        return i
    }

    if (text.regionMatches(payloadStart, "<svg", 0, 4, ignoreCase = true)) {
        val lineEnd = text.indexOf('\n', payloadStart).let { if (it < 0) length else it }
        val closeTag = text.indexOf("</svg>", payloadStart, ignoreCase = true)
        return if (closeTag in payloadStart until lineEnd) closeTag + 6 else lineEnd
    }

    var i = payloadStart
    while (i < length && isUnquotedDataPayloadChar(text[i])) i += 1
    return i
}

private fun isDataHeaderChar(ch: Char): Boolean =
    isMimeTokenChar(ch) || ch == '/' || ch == ';' || ch == '=' || ch == ' '

private fun isMimeToken(value: String): Boolean =
    value.isNotEmpty() && value.all(::isMimeTokenChar)

private fun isMimeTokenChar(ch: Char): Boolean =
    ch in 'a'..'z' ||
        ch in 'A'..'Z' ||
        ch in '0'..'9' ||
        ch == '!' || ch == '#' || ch == '$' || ch == '&' ||
        ch == '^' || ch == '_' || ch == '.' || ch == '+' || ch == '-'

private fun isBase64PayloadChar(ch: Char): Boolean =
    ch in 'a'..'z' ||
        ch in 'A'..'Z' ||
        ch in '0'..'9' ||
        ch == '+' || ch == '/' || ch == '=' ||
        ch == '_' || ch == '-' || ch == '%'

private fun isUnquotedDataPayloadChar(ch: Char): Boolean =
    !ch.isWhitespace() &&
        ch != '"' && ch != '\'' && ch != '`' &&
        ch != ')' && ch != ']' && ch != '}' &&
        ch != '<' && ch != '>'
