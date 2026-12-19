package io.github.stream29.kodex.backend.http

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException

private val offsetPattern = Regex("""\b(?:at )?offset (\d+)""")
private val pathPattern = Regex("""(?:at path|Path:) (\$(?:\.[a-zA-Z_][a-zA-Z_0-9]*|\[\d+])*)""")
private val lineControl = Regex("""[\u0000-\u001f\u007f]""")

public fun String.singleLineDiagnostic(): String = lineControl.replace(this) {
    "\\u${it.value[0].code.toString(16).padStart(4, '0')}"
}

public fun String.boundDiagnostic(maxChars: Int = 2048): String =
    if (length <= maxChars) this else take(maxChars - 24).trimEnd { it.isHighSurrogate() } + " [diagnostic truncated]"

/** Decoder messages can quote individual input values as well as a copy of the whole document. */
@OptIn(ExperimentalSerializationApi::class)
public fun Throwable.serializationDiagnostic(): String {
    val raw = message.orEmpty()
    val category = when {
        this is MissingFieldException -> "Missing required field(s): ${missingFields.joinToString()}"
        "unknown key" in raw -> "Unknown JSON field"
        "Unexpected end" in raw || "EOF" in raw -> "Unexpected end of JSON"
        "expected" in raw.lowercase() -> "Unexpected JSON token or value type"
        "polymorphic" in raw || "discriminator" in raw -> "Invalid or missing JSON type discriminator"
        else -> "Invalid JSON syntax or value"
    }
    return buildString {
        append(category)
        offsetPattern.find(raw)?.groupValues?.get(1)?.let { append(" at offset ").append(it) }
        pathPattern.find(raw)?.groupValues?.get(1)?.let { append(" at path ").append(it) }
    }
}
