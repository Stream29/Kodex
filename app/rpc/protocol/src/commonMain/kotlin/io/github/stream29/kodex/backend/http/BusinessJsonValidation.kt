@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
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
        if (!take('"')) invalidJson()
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
                        val key = readString()
                        if (key in members || !take(':')) invalidJson()
                        members[key] = callRecursive(Unit)
                    } while (take(','))
                    if (!take('}')) invalidJson()
                }
                JsonObject(members)
            }
            '[' -> {
                index++
                val items = mutableListOf<JsonElement>()
                if (!take(']')) {
                    do items.add(callRecursive(Unit)) while (take(','))
                    if (!take(']')) invalidJson()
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
                    else -> if (isJsonNumber(literal)) JsonUnquotedLiteral(literal) else invalidJson()
                }
            }
        }
    }
    return readElement(Unit).also { if (peek() != null) invalidJson() }
}

/** Renders opaque trees without recursive JsonElement.toString() or numeric conversions. */
internal fun renderBusinessTree(element: JsonElement): String = buildString {
    val render = DeepRecursiveFunction<JsonElement, Unit> { value ->
        when (value) {
            is JsonObject -> {
                append('{')
                var comma = false
                for ((key, child) in value) {
                    if (comma) append(',')
                    append(JsonPrimitive(key)).append(':')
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
            is JsonPrimitive -> append(value)
        }
    }
    render(element)
}

private fun scanString(text: String, start: Int, decoded: StringBuilder): Int {
    var index = start
    var high = false
    while (index < text.length) {
        val raw = text[index++]
        if (raw == '"') {
            if (high) invalidJson()
            return index
        }
        val ch = if (raw == '\\') {
            if (index == text.length) invalidJson()
            when (val escape = text[index++]) {
                '\\', '"', '/' -> escape
                'b' -> '\b'
                'f' -> '\u000c'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (text.length - index < 4) invalidJson()
                    var code = 0
                    repeat(4) {
                        val digit = when (val hex = text[index++]) {
                            in '0'..'9' -> hex - '0'
                            in 'a'..'f' -> hex - 'a' + 10
                            in 'A'..'F' -> hex - 'A' + 10
                            else -> invalidJson()
                        }
                        code = code * 16 + digit
                    }
                    code.toChar()
                }
                else -> invalidJson()
            }
        } else {
            if (raw < ' ') invalidJson()
            raw
        }
        if (high != (ch in '\uDC00'..'\uDFFF')) invalidJson()
        high = ch in '\uD800'..'\uDBFF'
        decoded.append(ch)
    }
    invalidJson()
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

private fun invalidJson(): Nothing = throw SerializationException("Malformed or ambiguous JSON")
