package io.github.stream29.kodex.mcp.contract

private const val Redacted = "<redacted>"
private const val CredentialName =
    """(?:access[-_]?token|refresh[-_]?token|id[-_]?token|(?:device|enrollment|auth)[-_]?token|token|""" +
        """(?:client|consumer)[-_]?secret|secret|password|passwd|passphrase|api[-_]?key|authorization[-_]?code|""" +
        """code[-_]?verifier|pkce[-_]?verifier|cookie|set-cookie|registration[-_]?access[-_]?token)"""
private const val CredentialValue = """((?:"(?:\\.|[^"\\\r\n])*"|'(?:\\.|[^'\\\r\n])*'|\\.|[^\s,;&|<>()"'{}\\])+)"""
private val CredentialFields = Regex(
    """(^|[^A-Za-z0-9_-])((?:[A-Za-z0-9]+[-_])*$CredentialName["']?[ \t]*[:=][ \t]*)$CredentialValue""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)
private val CredentialFlag = Regex("""(--$CredentialName(?:[ \t]+|=))$CredentialValue""", RegexOption.IGNORE_CASE)
private val OAuthCallbackCode = Regex("""([?&#]code=)[^&#\s"'<>]+""")
private val Authorization = Regex("""\b((?:Bearer|Basic)[ \t]+)[A-Za-z0-9._~+/%=-]+""", RegexOption.IGNORE_CASE)
private val AuthHeaders = Regex(
    """(\b(?:proxy-authorization|authorization)\b["']?[ \t]*:[ \t]*)"(?:\\.|[^"\\])*"|(^[ \t]*(?:cookie|set-cookie)[ \t]*:[ \t]*)[^\r\n]+""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)
private val UrlPassword = Regex("""(://[^:/@\s]+:)[^/@\s]+(@)""")

/** Removes explicit credential values while retaining command, protocol and OS diagnostics. */
public fun redactMcpDiagnostic(text: String, knownSecrets: List<String> = emptyList()): String {
    var result = AuthHeaders.replace(text) { it.groupValues[1] + it.groupValues[2] + Redacted }
    result = UrlPassword.replace(result) { it.groupValues[1] + Redacted + it.groupValues[2] }
    result = OAuthCallbackCode.replace(result) { it.groupValues[1] + Redacted }
    result = Authorization.replace(result) { it.groupValues[1] + Redacted }
    result = CredentialFlag.replace(result) { it.groupValues[1] + it.groupValues[2].redactedCredential() }
    result = CredentialFields.replace(result) {
        it.groupValues[1] + it.groupValues[2] + it.groupValues[3].redactedCredential()
    }
    knownSecrets.filter(String::isNotEmpty).distinct().sortedByDescending(String::length).forEach { secret ->
        result = result.replace(secret, Redacted)
    }
    return result
}

private fun String.redactedCredential(): String {
    val quote = firstOrNull()
    return if ((quote == '"' || quote == '\'') && quote == lastOrNull()) "$quote$Redacted$quote" else Redacted
}

/** Byte-bounded tail for a single stream reader; snapshot after its final read. */
public class McpDiagnosticTail(maxBytes: Int = 8 * 1024) {
    init {
        require(maxBytes > 0)
    }

    private val buffer = ByteArray(maxBytes)
    private var end = 0
    private var size = 0
    private var truncated = false

    public fun append(bytes: ByteArray) {
        val count = minOf(bytes.size, buffer.size)
        val first = minOf(count, buffer.size - end)
        val start = bytes.size - count
        bytes.copyInto(buffer, end, start, start + first)
        bytes.copyInto(buffer, 0, start + first)
        end = (end + count) % buffer.size
        if (bytes.size > buffer.size - size) truncated = true
        size = minOf(size + count, buffer.size)
    }

    /** Decode only once, so UTF-8 split between process reads is preserved. */
    public fun render(knownSecrets: List<String> = emptyList()): String? {
        if (size == 0) return null
        val start = (end + buffer.size - size) % buffer.size
        val first = minOf(size, buffer.size - start)
        val bytes = ByteArray(size)
        buffer.copyInto(bytes, 0, start, start + first)
        buffer.copyInto(bytes, first, 0, size - first)
        var decoded = bytes.decodeToString()
        if (truncated) {
            // The beginning of a known credential may have fallen out of the ring.
            val clippedLength = knownSecrets.maxOfOrNull { secret ->
                (minOf(secret.length - 1, decoded.length) downTo 1).firstOrNull { length ->
                    decoded.regionMatches(0, secret, secret.length - length, length)
                } ?: 0
            } ?: 0
            if (clippedLength > 0) decoded = Redacted + decoded.drop(clippedLength)
        }
        val text = redactMcpDiagnostic(decoded, knownSecrets).trimEnd()
        return if (truncated) "[earlier output omitted]\n$text" else text.takeIf(String::isNotBlank)
    }
}

/** Explicit credential arguments and assignments whose values a subprocess may echo without their labels. */
public fun mcpCommandDiagnosticSecrets(command: String): List<String> =
    (CredentialFields.findAll(command).map { it.groupValues[3] } +
        CredentialFlag.findAll(command).map { it.groupValues[2] })
        .flatMap { value ->
            val unquoted = value.removeSurrounding("\"").removeSurrounding("'")
            sequenceOf(unquoted, unquoted.replace(Regex("""\\(.)"""), "$1"))
        }
        .filter { it.isNotEmpty() && it != Redacted }
        .distinct()
        .toList()

/** Formats the exception and its causes without exposing credentials or discarding non-secret details. */
public fun formatMcpDiagnostic(failure: Throwable, knownSecrets: List<String> = emptyList()): String {
    val seen = mutableListOf<Throwable>()
    fun StringBuilder.appendFailure(error: Throwable) {
        if (seen.any { it === error }) return
        seen += error
        append(error::class.simpleName ?: "Throwable")
        error.message?.takeIf(String::isNotBlank)?.let { append(": ").append(it) }
        error.cause?.takeUnless { cause -> seen.any { it === cause } }?.let { cause ->
            append("\nCaused by: ")
            appendFailure(cause)
        }
        for (suppressed in error.suppressedExceptions) {
            if (seen.any { it === suppressed }) continue
            append("\nSuppressed: ")
            appendFailure(suppressed)
        }
    }
    return redactMcpDiagnostic(buildString { appendFailure(failure) }, knownSecrets)
}
