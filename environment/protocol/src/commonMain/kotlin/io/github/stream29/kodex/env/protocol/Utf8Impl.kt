package io.github.stream29.kodex.env.protocol

public actual fun isStrictUtf8(bytes: ByteArray): Boolean = isStrictUtf8(bytes, 0, bytes.size)

/** Strict RFC 3629 UTF-8 validator (rejects overlongs, surrogates, > U+10FFFF, and truncated sequences). */
private fun isStrictUtf8(bytes: ByteArray, start: Int, end: Int): Boolean {
    var i = start
    while (i < end) {
        val b0 = bytes[i].toInt() and 0xFF
        when {
            b0 <= 0x7F -> i += 1
            b0 in 0xC2..0xDF -> {
                if (end - i < 2) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return false
                i += 2
            }
            b0 == 0xE0 -> {
                if (end - i < 3) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if (b1 !in 0xA0..0xBF || (b2 and 0xC0) != 0x80) return false
                i += 3
            }
            b0 in 0xE1..0xEC || b0 in 0xEE..0xEF -> {
                if (end - i < 3) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) return false
                i += 3
            }
            b0 == 0xED -> {
                // Reject UTF-16 surrogates U+D800..U+DFFF (second byte >= 0xA0).
                if (end - i < 3) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if (b1 !in 0x80..0x9F || (b2 and 0xC0) != 0x80) return false
                i += 3
            }
            b0 == 0xF0 -> {
                if (end - i < 4) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if (b1 !in 0x90..0xBF || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                i += 4
            }
            b0 in 0xF1..0xF3 -> {
                if (end - i < 4) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                i += 4
            }
            b0 == 0xF4 -> {
                // Cap at U+10FFFF (second byte <= 0x8F).
                if (end - i < 4) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if (b1 !in 0x80..0x8F || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                i += 4
            }
            else -> return false
        }
    }
    return true
}
