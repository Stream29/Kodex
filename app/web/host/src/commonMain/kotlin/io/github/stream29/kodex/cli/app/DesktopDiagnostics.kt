package io.github.stream29.kodex.cli.app

import io.ktor.http.encodeURLParameter
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecodingException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val Redacted = "<redacted>"
// Match credential fields, not metadata such as token_label, business error codes or requestId.
private const val CredentialName =
    """(?:authorization|proxy[-_]authorization|cookie|set[-_]cookie|(?:[a-z]+[-_])*token|""" +
        """(?:access|refresh|device|enrollment|client|auth|id|plaintext)token|""" +
        """(?:[a-z]+[-_])*(?:password|secret|api[-_]?key|private[-_]?key)|clientsecret|passphrase|""" +
        """(?:authorization|device|poll)[-_]?code|code[-_]?verifier|pkce[-_]?verifier|ticket|x-kodex-connect-csrf)"""
private val CredentialKey = Regex(CredentialName, RegexOption.IGNORE_CASE)
private val CredentialHeader = Regex(
    """(?im)(\b(?:set-cookie|cookie)[ \t]*:[ \t]*)[^\r\n]+""",
)
private val CredentialValue = Regex(
    """(?i)(?<![a-z0-9_-])($CredentialName["']?[ \t]*[:=][ \t]*)(?:"(?:\\.|[^"\\\r\n])*(?:"|$)|'(?:\\.|[^'\\\r\n])*(?:'|$)|[^\s&#,;<>"'}]+)""",
)
private val AuthScheme = Regex("""(?i)(\b(?:Bearer|Basic)[ \t]+)[a-z0-9._~+/%=-]+""")
private val DeviceToken = Regex("""\bkdx_[A-Za-z0-9_-]{43}\b""")
private val UrlUserInfo = Regex("""(://)[^/\s@]+@""")
private val OAuthCode = Regex("""(?i)([?&#]code=)[^&#\s"'<>]+""")

@OptIn(ExperimentalSerializationApi::class)
internal val DesktopDiagnosticJson = Json { exceptionsWithDebugInfo = false }

internal fun String.redactDesktopCredentials(secrets: Collection<String> = emptyList()): String =
    CredentialRedactor(secrets).redact(this)

internal fun JsonObject.redactDesktopCredentials(secrets: Collection<String>): JsonObject =
    CredentialRedactor(secrets).redactObject(this)

private class CredentialRedactor(private val secrets: Collection<String>) {
    private val known = secrets.filter(String::isNotEmpty).flatMap {
        listOf(it, JsonPrimitive(it).toString().removeSurrounding("\""),
            it.encodeURLParameter(), it.encodeURLParameter(spaceToPlus = true))
    }.distinct().sortedByDescending(String::length).takeIf { it.isNotEmpty() }
        ?.let { Regex(it.joinToString("|") { variant -> Regex.escape(variant) }) }

    fun redact(text: String): String {
        // Replace all known values in one pass so the marker itself is never inspected as input.
        val knownSafe = known?.replace(text) { Redacted } ?: text
        val urlsSafe = OAuthCode.replace(UrlUserInfo.replace(knownSafe, "$1$Redacted@"), "$1$Redacted")
        val headersSafe = CredentialHeader.replace(AuthScheme.replace(urlsSafe, "$1$Redacted"), "$1$Redacted")
        return DeviceToken.replace(CredentialValue.replace(headersSafe, "$1$Redacted"), Redacted)
    }

    fun redactObject(root: JsonObject, depth: Int = 0): JsonObject = JsonObject(root.entries.associate { (key, value) ->
        redact(key) to if (CredentialKey.matches(key)) JsonPrimitive(Redacted) else redactElement(value, depth + 1)
    })

    private fun redactElement(value: JsonElement, depth: Int): JsonElement {
        check(depth <= 128) { "Diagnostic JSON exceeds the supported nesting depth of 128." }
        return when (value) {
            is JsonObject -> redactObject(value, depth)
            is JsonArray -> JsonArray(value.map { redactElement(it, depth + 1) })
            is JsonPrimitive -> when {
                value.isString -> JsonPrimitive(redact(value.content))
                value.content in secrets -> JsonPrimitive(Redacted)
                else -> value
            }
        }
    }
}

/** Render bounded structured diagnostics without dumping raw parser input. */
internal fun JsonElement.desktopDiagnosticText(): String =
    if (this is JsonPrimitive && isString) content else toString()

@OptIn(ExperimentalSerializationApi::class)
internal fun Throwable.desktopDiagnostic(secrets: Collection<String> = emptyList()): String = buildString {
    val redactor = CredentialRedactor(secrets)
    val seen = mutableListOf<Throwable>()
    fun appendFailure(failure: Throwable) {
        if (seen.any { it === failure }) return
        seen += failure
        append(failure::class.simpleName ?: "Exception")
        // Decoding messages can contain unlabelled fragments of the raw input even when
        // debug information is disabled. Use the parser category and offset, not those fragments.
        val message = if (failure is JsonDecodingException) {
            val reason = when {
                failure.shortMessage.startsWith("Unexpected end") || failure.shortMessage == "EOF" -> "unexpected end of JSON"
                failure.shortMessage.startsWith("Expected") -> "unexpected JSON token"
                failure.shortMessage.startsWith("Failed to parse") -> "invalid JSON literal"
                else -> "invalid JSON syntax"
            }
            reason + if (failure.offset >= 0) " (offset ${failure.offset})" else ""
        } else failure.message
        message?.takeIf(String::isNotBlank)?.let { append(": ").append(redactor.redact(it)) }
        failure.cause?.takeUnless { candidate -> seen.any { it === candidate } }?.let {
            append("; caused by ")
            appendFailure(it)
        }
        for (suppressed in failure.suppressedExceptions) {
            if (seen.any { it === suppressed }) continue
            append("; suppressed ")
            appendFailure(suppressed)
        }
    }
    appendFailure(this@desktopDiagnostic)
}

internal expect fun logDesktopDiagnostic(message: String)
