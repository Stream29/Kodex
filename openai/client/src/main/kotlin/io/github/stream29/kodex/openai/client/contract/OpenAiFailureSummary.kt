package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.ktor.client.plugins.ResponseException
import java.util.Collections
import java.util.IdentityHashMap

/** Formats an exception chain for diagnostics without copying authentication material. */
public fun openAiFailureSummary(failure: Throwable, bearerToken: String? = null): String =
    OpenAiDiagnosticText(bearerToken).summary(failure)

internal class OpenAiDiagnosticText(private val bearerToken: String? = null) {
    fun clean(text: String): String {
        val withoutToken = bearerToken?.takeIf(String::isNotEmpty)?.let { text.replace(it, "[redacted]") } ?: text
        return CredentialToken.replace(AuthSchemeValue.replace(AuthValue.replace(UrlCredentials.replace(withoutToken, "$1[redacted]@")) {
            "${it.groupValues[1]}[redacted]"
        }, "$1[redacted]"), "[redacted]")
    }

    fun exceptionMessage(failure: Throwable): String? =
        failure.message?.let { message ->
            // kotlinx.serialization appends the input (not just the parser location).
            val detail = if (failure is ResponseException) message.substringBefore(". Text:") else message
            clean(detail.substringBefore("\nJSON input:").substringBefore("\nJSON input at "))
        }

    fun exceptionType(failure: Throwable): String =
        if (failure is DiagnosticCause) failure.originalType else failure::class.java.name

    /** Keep the original cause when it contains no credential or raw decoder payload. */
    fun cause(failure: Throwable): Throwable = cause(failure, Collections.newSetFromMap(IdentityHashMap()))

    private fun cause(failure: Throwable, seen: MutableSet<Throwable>): Throwable {
        if (!seen.add(failure)) return IllegalStateException("Repeated exception in cause chain.")
        val nested = failure.cause?.let { cause(it, seen) }
        val suppressed = failure.suppressed.map { cause(it, seen) }
        val message = exceptionMessage(failure)
        if (message == failure.message && nested === failure.cause &&
            suppressed.zip(failure.suppressed).all { (safe, original) -> safe === original }
        ) return failure
        return DiagnosticCause(failure::class.java.name, message, nested).apply {
            stackTrace = failure.stackTrace
            suppressed.forEach(::addSuppressed)
        }
    }

    fun summary(failure: Throwable): String {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return generateSequence(failure) { it.cause }.takeWhile(seen::add).joinToString("; caused by ") {
            val type = exceptionType(it)
            val message = exceptionMessage(it)?.takeIf(String::isNotEmpty)
            if (message == null) type else "$type: ${escapeOpenAiDiagnosticText(message)}"
        }
    }
}

private class DiagnosticCause(
    val originalType: String,
    message: String?,
    cause: Throwable?,
) : RuntimeException(message, cause) {
    override fun toString(): String = message?.let { "$originalType: $it" } ?: originalType
}

private val AuthSchemeValue = Regex("""(?i)(\b(?:bearer|basic)[ \t]+)[^\s<>"',;\[\]]+""")
private val CredentialToken = Regex("""\b(?:sk-(?:proj-)?[A-Za-z0-9_-]{16,}|eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)""")
private val AuthValue = Regex(
    """(?im)(\b(?:proxy-authorization|authorization|set-cookie|cookie|x-api-key|openai_api_key|api[_-]key|access[_-]token|refresh[_-]token|id[_-]token|client[_-]secret|code[_-]verifier|authorization[_-]code|password)["']?\s*[:=][ \t]*)(?:"(?:\\.|[^"\\])*"?|'(?:\\.|[^'\\])*'?|[^\r\n<>,}&]+)""",
)
private val UrlCredentials = Regex("""(?i)(https?://)[^\s/?#<>]+@""")
