@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.backend.http

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * Strict reader before domain deserialization. It never collapses duplicate names, reinterprets
 * the spelling of an opaque number, or uses the call stack for deeply nested opaque arrays.
 */
internal fun readBusinessJson(text: String): JsonElement {
    var index = 0
    fun peek(): Char? {
        while (index < text.length && text[index] in " \n\r\t") index++
        return text.getOrNull(index)
    }
    fun take(c: Char): Boolean = (peek() == c).also { if (it) index++ }
    fun readString(): String {
        if (!take('"')) invalidJson(index, "Expected a quoted object member name", "string")
        val decoded = StringBuilder()
        index = scanString(text, index, decoded)
        return decoded.toString()
    }
    val readElement = DeepRecursiveFunction<Unit, JsonElement> {
        when (peek()) {
            '{' -> {
                index++
                val members = linkedMapOf<String, JsonElement>()
                if (!take('}')) {
                    do {
                        peek()
                        val keyOffset = index
                        val key = readString()
                        if (key in members) invalidJson(keyOffset, "Duplicate object member", category = "duplicate_member")
                        if (!take(':')) invalidJson(index, "Expected a colon after the object member name", ":")
                        members[key] = callRecursive(Unit)
                    } while (take(','))
                    if (!take('}')) invalidJson(index, "Expected an object delimiter", ", or }")
                }
                JsonObject(members)
            }
            '[' -> {
                index++
                val items = mutableListOf<JsonElement>()
                if (!take(']')) {
                    do items.add(callRecursive(Unit)) while (take(','))
                    if (!take(']')) invalidJson(index, "Expected an array delimiter", ", or ]")
                }
                JsonArray(items)
            }
            '"' -> JsonPrimitive(readString())
            else -> {
                val start = index
                while (index < text.length && text[index] !in " \n\r\t,]}") index++
                when (val literal = text.substring(start, index)) {
                    "true" -> JsonPrimitive(true)
                    "false" -> JsonPrimitive(false)
                    "null" -> JsonNull
                    else -> if (isJsonNumber(literal)) JsonUnquotedLiteral(literal)
                    else invalidJson(start, "Expected a JSON value", "object, array, string, number, boolean, or null")
                }
            }
        }
    }
    return readElement(Unit).also { if (peek() != null) invalidJson(index, "Unexpected data after the JSON value", "end of input") }
}

private const val HEX_DIGITS: String = "0123456789abcdef"

/** Canonical JSON string escape classification shared by writing and prefix measurement. */
internal enum class BusinessJsonStringEscape(val escapedBytes: Int) {
    None(0),
    Quote(2),
    Backslash(2),
    Backspace(2),
    LineFeed(2),
    CarriageReturn(2),
    Tab(2),
    Control(6),
}

internal fun businessJsonStringEscape(ch: Char): BusinessJsonStringEscape = when (ch) {
    '"' -> BusinessJsonStringEscape.Quote
    '\\' -> BusinessJsonStringEscape.Backslash
    '\b' -> BusinessJsonStringEscape.Backspace
    '\n' -> BusinessJsonStringEscape.LineFeed
    '\r' -> BusinessJsonStringEscape.CarriageReturn
    '\t' -> BusinessJsonStringEscape.Tab
    else -> if (ch < ' ') BusinessJsonStringEscape.Control else BusinessJsonStringEscape.None
}

internal fun businessJsonScalarEnd(text: String, start: Int, field: String? = null): Int {
    val ch = text[start]
    if (ch in '\uD800'..'\uDBFF') {
        if (start + 1 < text.length && text[start + 1] in '\uDC00'..'\uDFFF') return start + 2
        invalidBusinessWire(
            "invalid_unicode",
            "Unpaired Unicode surrogate",
            field = field,
            offset = start + 1,
        )
    }
    if (ch in '\uDC00'..'\uDFFF') {
        invalidBusinessWire(
            "invalid_unicode",
            "Unpaired Unicode surrogate",
            field = field,
            offset = start,
        )
    }
    return start + 1
}

internal fun businessJsonScalarEncodedBytes(text: String, start: Int, endExclusive: Int): Int {
    if (endExclusive - start == 2) return 4
    val ch = text[start]
    val escape = businessJsonStringEscape(ch)
    if (escape != BusinessJsonStringEscape.None) return escape.escapedBytes
    val code = ch.code
    return when {
        code <= 0x7F -> 1
        code <= 0x7FF -> 2
        else -> 3
    }
}

/** Validates that a string contains only well-formed Unicode scalar values (no unpaired surrogates). */
internal fun validateBusinessString(text: String, field: String? = null) {
    var index = 0
    while (index < text.length) index = businessJsonScalarEnd(text, index, field)
}

/** Validates an opaque JSON tree without recursing on the call stack or reinterpreting numbers. */
internal fun validateBusinessElement(element: JsonElement, field: String? = null): JsonElement {
    val validate = DeepRecursiveFunction<JsonElement, Unit> { value ->
        when (value) {
            JsonNull -> Unit
            is JsonObject -> {
                for ((key, child) in value) {
                    validateBusinessString(key, field)
                    callRecursive(child)
                }
            }
            is JsonArray -> {
                for (child in value) callRecursive(child)
            }
            is JsonPrimitive -> if (value.isString) {
                validateBusinessString(value.content, field)
            } else {
                validateUnquotedLiteral(value.content, field)
            }
        }
    }
    validate(element)
    return element
}

/**
 * Renders opaque trees in one stack-safe pass while enforcing string Unicode validity,
 * JSON control-character escaping, and strict unquoted literal syntax without re-parsing.
 */
internal fun renderBusinessTree(element: JsonElement, sortMembers: Boolean = false): String = buildString {
    val render = DeepRecursiveFunction<JsonElement, Unit> { value ->
        when (value) {
            JsonNull -> append("null")
            is JsonObject -> {
                append('{')
                var comma = false
                val entries = if (sortMembers) value.entries.sortedBy { it.key } else value.entries
                for ((key, child) in entries) {
                    if (comma) append(',')
                    appendValidatedJsonString(key)
                    append(':')
                    callRecursive(child)
                    comma = true
                }
                append('}')
            }
            is JsonArray -> {
                append('[')
                for ((i, child) in value.withIndex()) {
                    if (i != 0) append(',')
                    callRecursive(child)
                }
                append(']')
            }
            is JsonPrimitive -> if (value.isString) {
                appendValidatedJsonString(value.content)
            } else {
                val raw = value.content
                validateUnquotedLiteral(raw)
                append(raw)
            }
        }
    }
    render(element)
}

private fun validateUnquotedLiteral(raw: String, field: String? = null) {
    if (raw != "true" && raw != "false" && raw != "null" && !isJsonNumber(raw)) {
        invalidBusinessWire(
            "json_syntax",
            "Invalid unquoted JSON literal",
            field = field,
            expected = "number, boolean, or null",
        )
    }
}

private fun StringBuilder.appendValidatedJsonString(text: String) {
    append('"')
    var index = 0
    while (index < text.length) {
        val scalarEnd = businessJsonScalarEnd(text, index)
        if (scalarEnd - index == 2) {
            append(text[index])
            append(text[index + 1])
        } else {
            val ch = text[index]
            when (businessJsonStringEscape(ch)) {
                BusinessJsonStringEscape.Quote -> append("\\\"")
                BusinessJsonStringEscape.Backslash -> append("\\\\")
                BusinessJsonStringEscape.Backspace -> append("\\b")
                BusinessJsonStringEscape.LineFeed -> append("\\n")
                BusinessJsonStringEscape.CarriageReturn -> append("\\r")
                BusinessJsonStringEscape.Tab -> append("\\t")
                BusinessJsonStringEscape.Control -> {
                    append("\\u00")
                    val code = ch.code
                    append(HEX_DIGITS[code ushr 4])
                    append(HEX_DIGITS[code and 0x0F])
                }
                BusinessJsonStringEscape.None -> append(ch)
            }
        }
        index = scalarEnd
    }
    append('"')
}

private fun scanString(text: String, start: Int, decoded: StringBuilder): Int {
    var index = start
    var high = false
    while (index < text.length) {
        val raw = text[index++]
        if (raw == '"') {
            if (high) invalidJson(index - 1, "Unpaired Unicode surrogate", category = "invalid_unicode")
            return index
        }
        val ch = if (raw == '\\') {
            if (index == text.length) invalidJson(index, "Incomplete JSON escape sequence", "escape character")
            when (val escape = text[index++]) {
                '\\', '"', '/' -> escape
                'b' -> '\b'
                'f' -> '\u000c'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (text.length - index < 4) invalidJson(index, "Incomplete Unicode escape", "four hex digits")
                    var code = 0
                    repeat(4) {
                        val digit = when (val hex = text[index++]) {
                            in '0'..'9' -> hex - '0'
                            in 'a'..'f' -> hex - 'a' + 10
                            in 'A'..'F' -> hex - 'A' + 10
                            else -> invalidJson(index - 1, "Invalid Unicode escape", "hex digit")
                        }
                        code = code * 16 + digit
                    }
                    code.toChar()
                }
                else -> invalidJson(index - 1, "Invalid JSON escape sequence", "valid escape character")
            }
        } else {
            if (raw < ' ') invalidJson(index - 1, "Unescaped control character in a string", "escaped character")
            raw
        }
        if (high != (ch in '\uDC00'..'\uDFFF')) invalidJson(index - 1, "Unpaired Unicode surrogate", category = "invalid_unicode")
        high = ch in '\uD800'..'\uDBFF'
        decoded.append(ch)
    }
    invalidJson(index, "Unterminated JSON string", "closing quote")
}

private fun isJsonNumber(text: String): Boolean {
    var i = if (text.startsWith('-')) 1 else 0
    if (i == text.length || text[i] !in '0'..'9') return false
    if (text[i++] != '0') while (i < text.length && text[i] in '0'..'9') i++
    if (i < text.length && text[i] == '.') {
        val start = ++i
        while (i < text.length && text[i] in '0'..'9') i++
        if (i == start) return false
    }
    if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
        i++
        if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
        val start = i
        while (i < text.length && text[i] in '0'..'9') i++
        if (i == start) return false
    }
    return i == text.length
}

private fun invalidJson(offset: Int, message: String, expected: String? = null, category: String = "json_syntax"): Nothing =
    invalidBusinessWire(category, message, offset = offset, expected = expected)
