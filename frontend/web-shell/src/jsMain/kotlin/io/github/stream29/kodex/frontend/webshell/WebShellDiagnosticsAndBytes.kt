package io.github.stream29.kodex.frontend.webshell

private val secretFieldRegex = Regex(
    "^(?:authorization|proxy[-_]?authorization|(?:set[-_])?cookie|kodex_session|" +
        "(?:[a-z]+[-_])*(?:password|token|secret)|smtp[-_]?password|mac[-_]?key|" +
        "(?:email|verification)[-_]?code|email(?:[-_]?address)?|" +
        "(?:access|refresh|device|enrollment|client|id|bearer|api)token|(?:client|cookie)secret|" +
        "api[-_]?key|(?:authorization|bootstrap|device|user)[-_]?code|(?:pkce[-_]?)?code[-_]?verifier|" +
        "challenge|credential|rawId|clientDataJSON|attestationObject|authenticatorData|signature|userHandle)$",
    RegexOption.IGNORE_CASE,
)
private val emailCodeRegex = Regex("^[0-9]{8}$")
private val urlUserInfoRegex = Regex("""(\bhttps?://)[^/\s@]+@""", RegexOption.IGNORE_CASE)
private val headerSecretRegex = Regex("""(\b(?:proxy-authorization|authorization|set-cookie|cookie)\s*:\s*)[^\r\n]+""", RegexOption.IGNORE_CASE)
private val bearerBasicRegex = Regex("""(\b(?:Bearer|Basic)\s+)[A-Za-z0-9._~+/=-]+""", RegexOption.IGNORE_CASE)
private val kdxTokenRegex = Regex("""\bkdx_(?:cli_)?[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])""")
private val querySecretRegex = Regex(
    """([?&#](?:code|state|session_state|token|(?:access|refresh|id)_token|client_secret|code_verifier|device_code|user_code|email[-_]?code|verification[-_]?code|email)=)[^&#\s"'<>]+""",
    RegexOption.IGNORE_CASE,
)
private val labeledFieldRegex = Regex("""(^|[^\w/-])("?[\w-]+"?|'[\w-]+')(\s*[:=]\s*)("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^,;}\s&]+)""")
private val emailAddressRegex = Regex("""\b[A-Za-z0-9_+%-]+(?:\.[A-Za-z0-9_+%-]+)*@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+\b""")
private const val HEX_DIGITS = "0123456789abcdef"

public actual fun appendBoundedChunk(currentTotal: Int, chunkSize: Int, maxBytes: Int): Int {
    require(currentTotal >= 0 && chunkSize >= 0 && maxBytes >= 0) { "Negative byte bound" }
    check(chunkSize <= maxBytes - currentTotal) { "Response exceeds $maxBytes bytes" }
    return currentTotal + chunkSize
}

public actual fun concatBoundedChunks(chunks: List<ByteArray>, maxBytes: Int): ByteArray {
    var total = 0
    for (chunk in chunks) {
        total = appendBoundedChunk(total, chunk.size, maxBytes)
    }
    val out = ByteArray(total)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(out, destinationOffset = offset)
        offset += chunk.size
    }
    return out
}

public actual fun bytesToHexLower(bytes: ByteArray): String = buildString(bytes.size * 2) {
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        append(HEX_DIGITS[v ushr 4])
        append(HEX_DIGITS[v and 0x0F])
    }
}

public actual fun isSecretFieldName(name: String): Boolean = secretFieldRegex.matches(name)

public actual fun redactDiagnosticText(text: String, secrets: Set<String>): String {
    val variants = mutableSetOf<String>()
    for (secret in secrets) {
        if (secret.isEmpty()) continue
        variants.add(secret)
        val jsonEscaped = encodeCanonicalJsonString(secret).let { it.substring(1, it.length - 1) }
        if (jsonEscaped.isNotEmpty()) variants.add(jsonEscaped)
        val uriEncoded = encodeUriComponentUtf8(secret)
        if (uriEncoded.isNotEmpty()) variants.add(uriEncoded)
    }
    var safe = variants.sortedByDescending { it.length }.fold(text) { acc, s -> acc.replace(s, "[redacted]") }
    safe = urlUserInfoRegex.replace(safe, "$1[redacted]@")
    safe = headerSecretRegex.replace(safe, "$1[redacted]")
    safe = bearerBasicRegex.replace(safe, "$1[redacted]")
    safe = kdxTokenRegex.replace(safe, "[redacted]")
    safe = querySecretRegex.replace(safe, "$1[redacted]")
    safe = labeledFieldRegex.replace(safe) { m ->
        val before = m.groupValues[1]
        val label = m.groupValues[2]
        val assignment = m.groupValues[3]
        val rawValue = m.groupValues[4]
        val name = label.replace("\"", "").replace("'", "")
        val unquoted = rawValue.trim('"', '\'')
        if (isSecretFieldName(name) || (name.lowercase() == "code" && emailCodeRegex.matches(unquoted))) {
            "$before$label$assignment[redacted]"
        } else {
            m.value
        }
    }
    return emailAddressRegex.replace(safe, "[redacted]")
}

public actual fun formatDiagnosticDetail(
    title: String,
    httpStatus: Int?,
    requestId: String?,
    reason: String?,
    secrets: Set<String>,
): String {
    val parts = buildList {
        add(redactDiagnosticText(title, secrets))
        if (httpStatus != null) add("HTTP $httpStatus")
        if (!requestId.isNullOrBlank()) add("requestId=${redactDiagnosticText(requestId.trim(), secrets)}")
        if (!reason.isNullOrBlank()) add(redactDiagnosticText(reason.trim(), secrets))
    }
    return parts.joinToString(" | ")
}

public actual fun <T> resolveBoundedPortReply(timedOut: Boolean, raw: T?): BoundedPortReply<T> =
    if (timedOut) BoundedPortReply(ok = false, timedOut = true, value = null)
    else BoundedPortReply(ok = raw != null, timedOut = false, value = raw)
