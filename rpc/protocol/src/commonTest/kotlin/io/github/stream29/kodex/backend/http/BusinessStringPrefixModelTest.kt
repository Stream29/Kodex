package io.github.stream29.kodex.backend.http

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BusinessStringPrefixModelTest {
    @Test
    fun escapedContentBytesMatchJsonAndUtf8ProtocolSamples() {
        // (input scalar, canonical JSON content without quotes, UTF-16 width)
        val samples = listOf(
            Triple("A", "A", 1),
            Triple("é", "é", 1),
            Triple("中", "中", 1),
            Triple("🙂", "🙂", 2),
            Triple("\"", "\\\"", 1),
            Triple("\\", "\\\\", 1),
            Triple("\b", "\\b", 1),
            Triple("\n", "\\n", 1),
            Triple("\r", "\\r", 1),
            Triple("\t", "\\t", 1),
            Triple("\u0000", "\\u0000", 1),
            Triple("\u000C", "\\u000c", 1),
            Triple("\u001F", "\\u001f", 1),
        )
        for ((input, jsonContent, utf16Width) in samples) {
            val bytes = jsonContent.encodeToByteArray().size.toLong()
            assertEquals(utf16Width, input.length)
            assertEquals(
                BusinessStringPrefix(0, 0L),
                BusinessJson.stringPrefix(input, 0, bytes - 1),
                "one byte below $jsonContent",
            )
            assertEquals(
                BusinessStringPrefix(utf16Width, bytes),
                BusinessJson.stringPrefix(input, 0, bytes),
                "exact budget for $jsonContent",
            )
            assertEquals(
                BusinessStringPrefix(utf16Width, bytes),
                BusinessJson.stringPrefix(input, 0, bytes + 1),
                "one byte above $jsonContent",
            )
        }
        assertEquals(BusinessStringPrefix(0, 0L), BusinessJson.stringPrefix("A", 0, -1))
        assertEquals(BusinessStringPrefix(0, 0L), BusinessJson.stringPrefix("A", 0, 0))
    }

    @Test
    fun longestPrefixAdvancesOnlyByWholeScalarsAndReportsEscapedBytes() {
        // UTF-16 widths: A=1, 中=1, 🙂=2, quote=1, backslash=1, LF=1, U+0001=1 (total 8).
        // Escaped UTF-8 content bytes: 1 + 3 + 4 + 2 + 2 + 2 + 6 = 20.
        val text = "A中🙂\"\\\n\u0001"
        assertEquals(8, text.length)
        assertEquals(BusinessStringPrefix(7, 14L), BusinessJson.stringPrefix(text, 0, 19))
        assertEquals(BusinessStringPrefix(8, 20L), BusinessJson.stringPrefix(text, 0, 20))
        assertEquals(BusinessStringPrefix(8, 20L), BusinessJson.stringPrefix(text, 0, 21))
        assertEquals(BusinessStringPrefix(8, 20L), BusinessJson.stringPrefix(text, 0, Long.MAX_VALUE))

        assertEquals(BusinessStringPrefix(2, 0L), BusinessJson.stringPrefix(text, 2, 3))
        assertEquals(BusinessStringPrefix(4, 4L), BusinessJson.stringPrefix(text, 2, 4))
        assertEquals(BusinessStringPrefix(5, 6L), BusinessJson.stringPrefix(text, 2, 6))
        assertEquals(BusinessStringPrefix(5, 2L), BusinessJson.stringPrefix(text, 4, 2))
        assertEquals(BusinessStringPrefix(8, 0L), BusinessJson.stringPrefix(text, 8, 10))
    }

    @Test
    fun rejectsUnpairedSurrogatesAndNonScalarStarts() {
        for (invalid in listOf("\uD800", "\uDC00", "a\uD800", "\uD800a", "a\uDC00b", "\uDC00\uD800")) {
            assertFailsWith<BusinessWireException> { BusinessJson.stringPrefix(invalid, 0, Long.MAX_VALUE) }
        }
        val paired = "A🙂B"
        assertFailsWith<IllegalArgumentException> { BusinessJson.stringPrefix(paired, -1, 10) }
        assertFailsWith<IllegalArgumentException> { BusinessJson.stringPrefix(paired, paired.length + 1, 10) }
        assertFailsWith<IllegalArgumentException> { BusinessJson.stringPrefix(paired, 2, 10) }
    }
}
