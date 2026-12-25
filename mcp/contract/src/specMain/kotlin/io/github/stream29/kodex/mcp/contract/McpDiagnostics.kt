package io.github.stream29.kodex.mcp.contract

private const val Redacted = "<redacted>"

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
    diagnosticCredentialValues(command)
        .flatMap { value ->
            val unquoted = value.removeSurrounding("\"").removeSurrounding("'")
            sequenceOf(unquoted, unquoted.replace(Regex("""\\(.)"""), "$1"))
        }
        .filter { it.isNotEmpty() && it != Redacted }
        .distinct()
        .toList()
