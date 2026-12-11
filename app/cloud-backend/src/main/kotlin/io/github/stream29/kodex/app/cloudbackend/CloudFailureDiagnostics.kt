package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessWireException
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.ExperimentalSerializationApi
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

private val credentialValue = Regex(
    """(?im)(\b(?:proxy-authorization|authorization|set-cookie|cookie|kodex_session|x-api-key|api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|device[_-]?token|client[_-]?token|enrollment[_-]?token|token|client[_-]?secret|code[_-]?verifier|authorization[_-]?code|password)["']?\s*[:=][ \t]*)(?:"(?:\\.|[^"\\])*"?|'(?:\\.|[^'\\])*'?|[^\r\n<>,}&]+)""",
)
private val authScheme = Regex("""(?i)(\b(?:bearer|basic)[ \t]+)[^\s<>"',;\[\]]+""")
private val credentialToken = Regex("""\b(?:sk-(?:proj-)?[A-Za-z0-9_+/-]{16,}={0,2}|eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)""")
private val urlUserInfo = Regex("""(?i)([a-z][a-z0-9+.-]*://)[^\s/?#<>]+@""")
private val authUrlQuery = Regex("""(?i)([?&#](?:code|state|session_state|code_challenge|device_auth_id|user_code)=)[^\s&<>"']+""")
private val offsetPattern = Regex("""\b(?:at )?offset (\d+)""")
private val pathPattern = Regex("""(?:at path|Path:) (\$(?:\.[a-zA-Z_][a-zA-Z_0-9]*|\[\d+])*)""")
private val sqlDiagnostics = Regex("""(?im)\r?\n[ \t]*(?:Detail|Where|Statement|SQL):.*""")
private val lineControl = Regex("""[\u0000-\u001f\u007f]""")

/** Secondary guard for diagnostic text; credential-bearing producers must not attach raw payloads. */
internal fun String.protectDiagnosticCredentials(): String =
    credentialToken.replace(authScheme.replace(credentialValue.replace(
        authUrlQuery.replace(urlUserInfo.replace(this, "$1[redacted]@"), "$1[redacted]"),
    ) { "${it.groupValues[1]}[redacted]" }, "$1[redacted]"), "[redacted]")

internal fun String.singleLineDiagnostic(): String = lineControl.replace(this) {
    "\\u${it.value[0].code.toString(16).padStart(4, '0')}"
}

internal fun String.boundDiagnostic(maxChars: Int = 2048): String =
    if (length <= maxChars) this else take(maxChars - 24).trimEnd { it.isHighSurrogate() } + " [diagnostic truncated]"

/** Decoder messages can quote individual input values as well as a copy of the whole document. */
@OptIn(ExperimentalSerializationApi::class)
internal fun Throwable.serializationDiagnostic(): String {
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

private fun Throwable.diagnosticMessage(): String? = when {
    this is BusinessWireException -> message
    this is SerializationException -> serializationDiagnostic()
    // SQL detail/statement text can contain bound values. A wrapper's message can quote it too.
    this is SQLException && javaClass.name.startsWith("org.jetbrains.exposed.") ->
        "Database statement failed${sqlState?.let { " (SQLSTATE $it)" }.orEmpty()}"
    this is SQLException -> message?.substringBefore("SQL:")?.let { sqlDiagnostics.replace(it, "") }
    this is io.github.stream29.kodex.agentstorage.postgres.PostgresFailure ->
        message?.substringBefore("SQL:")?.let { sqlDiagnostics.replace(it, "") }
    this is io.ktor.client.plugins.ResponseException ->
        "Upstream HTTP ${response.status.value} ${response.status.description}"
    else -> message
}?.protectDiagnosticCredentials()

private fun Throwable.diagnosticType(): String =
    (this as? DiagnosticThrowable)?.originalType ?: javaClass.simpleName.ifEmpty { javaClass.name }

internal fun Throwable.businessDiagnostic(): String {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return buildString {
        fun add(failure: Throwable, relation: String, depth: Int) {
            if (depth == 12 || seen.size == 24) {
                append("; [additional causes omitted]")
                return
            }
            if (!seen.add(failure)) return
            append(relation).append(failure.diagnosticType())
            failure.diagnosticMessage()?.takeIf(String::isNotBlank)?.let { append(": ").append(it) }
            failure.cause?.let { add(it, "; caused by ", depth + 1) }
            failure.suppressed.take(4).forEach { add(it, "; suppressed ", depth + 1) }
        }
        add(this@businessDiagnostic, "", 0)
    }.boundDiagnostic()
}

/** Give the logger the original Throwable unless its messages need a credential-safe projection. */
internal fun Throwable.forDiagnosticLog(): Throwable {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    fun project(failure: Throwable, depth: Int): Throwable {
        if (depth == 32 || !seen.add(failure)) return IllegalStateException("Additional or repeated diagnostic cause")
        val nested = failure.cause?.let { project(it, depth + 1) }
        val suppressed = failure.suppressed.map { project(it, depth + 1) }
        val safe = failure.diagnosticMessage()?.singleLineDiagnostic()
        if (safe == failure.message && nested === failure.cause &&
            suppressed.zip(failure.suppressed).all { (a, b) -> a === b }
        ) return failure
        return DiagnosticThrowable(failure.diagnosticType(), safe, nested).apply {
            stackTrace = failure.stackTrace
            suppressed.forEach(::addSuppressed)
        }
    }
    return project(this, 0)
}

private class DiagnosticThrowable(val originalType: String, message: String?, cause: Throwable?) :
    RuntimeException(message, cause) {
    override fun toString(): String = message?.let { "$originalType: $it" } ?: originalType
}
