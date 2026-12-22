package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.ktor.client.plugins.ResponseException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Marks an [OpenAiFailureDiagnosticCarrier] whose own [Throwable.message] is already sanitized
 * and formatted with single-pass reversible escaping.
 *
 * Implementations must sanitize field values before escaping (for example via
 * [formatOpenAiFailureDiagnostic]) because [openAiFailureSummary] neither re-escapes that message
 * nor re-runs line-based credential regexes across escaped `;`-delimited fields. Set
 * [includesCauseSummary] to `true` only when the message already covers the relevant cause details
 * so [openAiFailureSummary] stops descending into redundant cause frames.
 */
public interface OpenAiSelfFormattedFailure : OpenAiFailureDiagnosticCarrier {
    public val includesCauseSummary: Boolean get() = false
}

/** Formats selected diagnostic fields after redacting credentials, escaping each value once. */
public fun formatOpenAiFailureDiagnostic(
    diagnostic: OpenAiFailureDiagnostic,
    retries: Int? = null,
    operationId: Long? = null,
    bearerToken: String? = null,
): String = OpenAiDiagnosticText(bearerToken).formatDiagnostic(diagnostic, retries, operationId)

/**
 * Formats an exception chain for diagnostics without copying authentication material.
 *
 * When [includeDiagnostics] is `true`, emits the outermost available structured diagnostic block
 * once and retains non-diagnostic causes without duplicating embedded diagnostics.
 */
public fun openAiFailureSummary(
    failure: Throwable,
    bearerToken: String? = null,
    includeDiagnostics: Boolean = true,
): String = OpenAiDiagnosticText(bearerToken).summary(failure, includeDiagnostics = includeDiagnostics)

internal class OpenAiDiagnosticText(private val bearerToken: String? = null) {
    fun clean(text: String): String {
        val withoutToken = bearerToken?.takeIf(String::isNotEmpty)?.let { text.replace(it, "[redacted]") } ?: text
        return CredentialToken.replace(AuthSchemeValue.replace(AuthValue.replace(UrlCredentials.replace(withoutToken, "$1[redacted]@")) {
            "${it.groupValues[1]}[redacted]"
        }, "$1[redacted]"), "[redacted]")
    }

    private fun redactExplicitToken(text: String): String {
        val token = bearerToken?.takeIf(String::isNotEmpty) ?: return text
        val withoutRaw = text.replace(token, "[redacted]")
        val escapedToken = escapeOpenAiDiagnosticText(token)
        return if (escapedToken != token) withoutRaw.replace(escapedToken, "[redacted]") else withoutRaw
    }

    fun formatDiagnostic(
        diagnostic: OpenAiFailureDiagnostic,
        retries: Int? = null,
        operationId: Long? = null,
    ): String = buildString {
        append(diagnostic.reason ?: diagnostic.termination)
        diagnostic.httpStatus?.let { append(" (HTTP $it)") }
        append('.')
        listOf(
            "code" to diagnostic.errorCode,
            "type" to diagnostic.errorType,
            "message" to diagnostic.errorMessage,
            "param" to diagnostic.errorParam,
            "incomplete reason" to diagnostic.incompleteReason,
            "request ID" to diagnostic.requestId,
            "response ID" to diagnostic.responseId,
            "OpenAI request ID" to diagnostic.oaiRequestId,
            "Cloudflare ray" to diagnostic.cfRay,
        ).forEach { (name, value) ->
            if (!value.isNullOrBlank()) append(" $name=${escapeOpenAiDiagnosticText(clean(value))};")
        }
        retries?.let { append(" retries=$it;") }
        operationId?.let { append(" operation ID=$it;") }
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

    fun summary(failure: Throwable, includeDiagnostics: Boolean = true): String =
        causeSummary(failure, escape = true, includeDiagnostics = includeDiagnostics)

    fun rawCauseSummary(failure: Throwable): String =
        causeSummary(failure, escape = false, includeDiagnostics = false)

    private fun causeSummary(
        failure: Throwable,
        escape: Boolean,
        includeDiagnostics: Boolean,
    ): String {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val parts = mutableListOf<String>()
        var diagnosticEmitted = !includeDiagnostics
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            val type = exceptionType(current)
            if (current is OpenAiSelfFormattedFailure) {
                val formattedMessage = current.message?.takeIf(String::isNotEmpty)?.let(::redactExplicitToken)
                if (!diagnosticEmitted && formattedMessage != null) {
                    if (current.failureDiagnostic != null) diagnosticEmitted = true
                    parts += "$type: $formattedMessage"
                    if (current.includesCauseSummary) break
                } else if (!diagnosticEmitted && current.failureDiagnostic != null) {
                    diagnosticEmitted = true
                    parts += "$type: ${formatDiagnostic(current.failureDiagnostic!!, current.retries, current.operationId)}"
                } else {
                    parts += type
                }
            } else {
                val rawMessage = exceptionMessage(current)?.takeIf(String::isNotEmpty)
                val renderedMessage = rawMessage?.let { if (escape) escapeOpenAiDiagnosticText(it) else it }
                val base = if (renderedMessage == null) type else "$type: $renderedMessage"
                val diagnostic = (current as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
                if (!diagnosticEmitted && diagnostic != null) {
                    diagnosticEmitted = true
                    parts += "$base ${formatDiagnostic(diagnostic, current.retries, current.operationId)}"
                } else {
                    parts += base
                }
            }
            current = current.cause
        }
        return parts.joinToString("; caused by ")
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
