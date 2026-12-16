package io.github.stream29.kodex.acp.backend

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Stateful byte-stream line reassembler for chunked ACP binary stream payloads.
 *
 * Splits strictly on `\n` (stripping optional trailing `\r`) so arbitrarily large
 * JSON-RPC lines or multi-byte UTF-8 characters split across chunk boundaries
 * reassemble losslessly without any single-frame size cap.
 */
public class AcpStreamLineDecoder(private val maxLineBytes: Int = Int.MAX_VALUE) {
    private val pending = ByteArrayOutputStream()

    public class LineTooLongException internal constructor() : IllegalArgumentException("ACP line exceeds the byte limit.")

    private fun append(bytes: ByteArray, start: Int, length: Int) {
        if (length > maxLineBytes - pending.size()) throw LineTooLongException()
        pending.write(bytes, start, length)
    }

    public fun feed(chunk: ByteArray): List<String> {
        if (chunk.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var start = 0
        for (i in chunk.indices) {
            if (chunk[i] == '\n'.code.toByte()) {
                if (i > start) {
                    append(chunk, start, i - start)
                }
                val raw = pending.toByteArray()
                pending.reset()
                val end = if (raw.isNotEmpty() && raw[raw.lastIndex] == '\r'.code.toByte()) {
                    raw.size - 1
                } else {
                    raw.size
                }
                if (end > 0) {
                    lines += String(raw, 0, end, StandardCharsets.UTF_8)
                }
                start = i + 1
            }
        }
        if (start < chunk.size) {
            append(chunk, start, chunk.size - start)
        }
        return lines
    }

    public fun reset() {
        pending.reset()
    }
}
