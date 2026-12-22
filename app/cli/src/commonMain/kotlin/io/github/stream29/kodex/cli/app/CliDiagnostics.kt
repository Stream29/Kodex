package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.encodeURLParameter
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonPrimitive

/** Keeps the original cause; only the rendered diagnostic may leave the CLI. */
internal open class CliCredentialFailure(message: String, cause: Exception?, val credential: String?) :
    IllegalStateException(message, cause)

internal inline fun <T> withCliCredentialDiagnostics(message: String, credential: String, block: () -> T): T =
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw CliCredentialFailure(message, failure, credential)
    }

private val CredentialHeader = Regex(
    """(?im)(\b(?:proxy-authorization|authorization|cookie|set-cookie)["']?[ \t]*:[ \t]*)("(?:\\.|[^"\\\r\n])*"|'[^'\r\n]*')|(\b(?:cookie|set-cookie)[ \t]*:[ \t]*|^[ \t]*(?:proxy-authorization|authorization)[ \t]*:[ \t]*)[^\r\n]+""",
)
private val CloudCredentialField = Regex(
    """(?i)(\b(?:device[_-]?code|poll[_-]?code|user[_-]?code|private[_-]?key|ticket|x-kodex-connect-csrf|(?:agent|client|enrollment|access|refresh)[_-]?token|client[_-]?secret|code[_-]?verifier|api[_-]?key)["']?\s*[:=]\s*)(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s&,;}\]<>]+)""",
)
private val IssuedCloudCredential =
    Regex("""\b(?:kdx_(?:cli_)?[A-Za-z0-9_-]{43}|kdex_enr_[A-Za-z0-9_-]{32})(?![A-Za-z0-9_-])""")

internal fun String.redactCliDiagnostic(credentials: List<String> = emptyList()): String {
    val known = credentials.filter(String::isNotEmpty).flatMap {
        listOf(
            it, JsonPrimitive(it).toString().removeSurrounding("\""),
            it.encodeURLParameter(), it.encodeURLParameter(spaceToPlus = true),
        )
    }.distinct().sortedByDescending(String::length)
    val safe = if (known.isEmpty()) this else
        Regex(known.joinToString("|", transform = Regex::escape)).replace(this) { "<redacted>" }
    val headers = CredentialHeader.replace(safe) {
        if (it.groupValues[3].isNotEmpty()) "${it.groupValues[3]}<redacted>"
        else "${it.groupValues[1]}${it.groupValues[2].first()}<redacted>${it.groupValues[2].last()}"
    }
    val fields = CloudCredentialField.replace(headers) {
        val value = it.value.substring(it.groupValues[1].length)
        val quote = value.first().takeIf { ch -> ch == '"' || ch == '\'' }
        it.groupValues[1] + if (quote == null) "<redacted>" else "$quote<redacted>$quote"
    }
    return redactMcpDiagnostic(IssuedCloudCredential.replace(fields, "<redacted>"))
        .replace("\u0000", "\\u0000")
}

internal fun Throwable.cliDiagnostic(credential: String? = null, stack: Boolean = false): String {
    val seen = mutableListOf<Throwable>()
    val credentials = mutableListOf<String>()
    credential?.let(credentials::add)
    val summary = buildString {
        fun appendFailure(failure: Throwable, prefix: String?) {
            if (seen.any { it === failure }) return
            seen += failure
            (failure as? CliCredentialFailure)?.credential?.let(credentials::add)
            val type = failure::class.simpleName ?: "Throwable"
            val message = failure.message?.takeIf(String::isNotBlank)
            if (prefix != null) {
                append('\n').append(prefix).append(type)
                if (message != null) append(": ")
            }
            if (message != null) append(message) else if (prefix == null) append(type)
            failure.cause?.let { appendFailure(it, "Caused by: ") }
            failure.suppressedExceptions.forEach { appendFailure(it, "Suppressed: ") }
        }
        appendFailure(this@cliDiagnostic, null)
    }
    return (if (stack) stackTraceToString() else summary).redactCliDiagnostic(credentials)
}

private const val CliDiagnosticBodyLimit = 64 * 1024L

// Read only the bounded diagnostic, never surface a partial body that may cut through a secret.
internal suspend fun HttpResponse.readCliDiagnosticBody(): String {
    val bytes = bodyAsChannel().readBuffer(CliDiagnosticBodyLimit + 1).readByteArray()
    check(bytes.size.toLong() <= CliDiagnosticBodyLimit) {
        "Response body exceeds the $CliDiagnosticBodyLimit-byte diagnostic limit."
    }
    return bytes.decodeToString(throwOnInvalidSequence = true)
}

internal fun String.withCliResponseDetail(body: String, credential: String?): String {
    val detail = body.redactCliDiagnostic(listOfNotNull(credential))
    return if (detail.isBlank()) this else "$this\n$detail"
}
