package io.github.stream29.kodex.acp.contract

public actual class AcpStreamLineDecoder actual constructor(private val maxLineBytes: Int) {
    private var pending = ByteArray(0)
    private var size = 0

    init { require(maxLineBytes >= 0) }

    public actual class LineTooLongException internal constructor() : IllegalArgumentException("ACP line exceeds the byte limit.")

    private fun append(bytes: ByteArray, start: Int, length: Int) {
        if (length > maxLineBytes - size) throw LineTooLongException()
        val required = size + length
        if (required > pending.size) {
            val grown = minOf(pending.size.toLong() * 2, maxLineBytes.toLong()).toInt()
            pending = pending.copyOf(maxOf(required, grown))
        }
        bytes.copyInto(pending, size, start, start + length)
        size = required
    }

    public actual fun feed(chunk: ByteArray): List<String> {
        if (chunk.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var start = 0
        for (i in chunk.indices) {
            if (chunk[i] == '\n'.code.toByte()) {
                if (i > start) {
                    append(chunk, start, i - start)
                }
                val end = if (size > 0 && pending[size - 1] == '\r'.code.toByte()) size - 1 else size
                if (end > 0) lines += pending.decodeToString(endIndex = end)
                reset()
                start = i + 1
            }
        }
        if (start < chunk.size) {
            append(chunk, start, chunk.size - start)
        }
        return lines
    }

    public actual fun reset() {
        size = 0
        if (pending.size > 64 * 1024) pending = ByteArray(0)
    }
}
