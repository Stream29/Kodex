package io.github.stream29.kodex.acp.backend

import kotlin.test.Test
import kotlin.test.assertEquals

class AcpStreamLineDecoderTest {
    @Test
    fun reassemblesChunkedLinesCrLfAndSplitUtf8Sequences() {
        val decoder = AcpStreamLineDecoder()
        val utf8Line = """{"text":"你好世界🚀"}"""
        val bytes = "$utf8Line\r\nsecond\n".encodeToByteArray()

        // Split right through a multi-byte UTF-8 sequence and \r\n boundary.
        val first = decoder.feed(bytes.copyOfRange(0, 11))
        assertEquals(emptyList(), first)

        val second = decoder.feed(bytes.copyOfRange(11, bytes.size - 3))
        assertEquals(listOf(utf8Line), second)

        val third = decoder.feed(bytes.copyOfRange(bytes.size - 3, bytes.size))
        assertEquals(listOf("second"), third)

        assertEquals(emptyList(), decoder.feed(ByteArray(0)))
    }

    @Test
    fun resetDiscardsBufferedPartialLine() {
        val decoder = AcpStreamLineDecoder()
        assertEquals(emptyList(), decoder.feed("partial".encodeToByteArray()))
        decoder.reset()
        assertEquals(listOf("fresh"), decoder.feed("fresh\n".encodeToByteArray()))
    }
}
