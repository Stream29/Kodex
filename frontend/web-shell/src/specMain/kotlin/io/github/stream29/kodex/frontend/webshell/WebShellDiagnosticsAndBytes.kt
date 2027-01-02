package io.github.stream29.kodex.frontend.webshell

/** Normalized reply outcome for a bounded MessagePort exchange. */
public data class BoundedPortReply<T>(
    public val ok: Boolean,
    public val timedOut: Boolean,
    public val value: T?,
)

public expect fun appendBoundedChunk(currentTotal: Int, chunkSize: Int, maxBytes: Int): Int
public expect fun concatBoundedChunks(chunks: List<ByteArray>, maxBytes: Int): ByteArray
public expect fun bytesToHexLower(bytes: ByteArray): String
public expect fun isSecretFieldName(name: String): Boolean
public expect fun redactDiagnosticText(text: String, secrets: Set<String> = emptySet()): String

public expect fun formatDiagnosticDetail(
    title: String,
    httpStatus: Int? = null,
    requestId: String? = null,
    reason: String? = null,
    secrets: Set<String> = emptySet(),
): String

public expect fun <T> resolveBoundedPortReply(timedOut: Boolean, raw: T?): BoundedPortReply<T>
