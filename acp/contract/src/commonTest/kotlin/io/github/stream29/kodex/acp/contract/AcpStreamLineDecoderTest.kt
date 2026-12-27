package io.github.stream29.kodex.acp.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AcpStreamLineDecoderTest {
    @Test
    fun limitCountsBytesAcrossFragmentsBeforeStrippingCr() {
        val bytes = "界\r\n\nnext\n".encodeToByteArray()
        for (cut in 0..bytes.size) {
            val decoder = AcpStreamLineDecoder(4)
            assertEquals(listOf("界", "next"), decoder.feed(bytes.copyOf(cut)) + decoder.feed(bytes.copyOfRange(cut, bytes.size)))
        }
        val short = AcpStreamLineDecoder(3)
        short.feed("界".encodeToByteArray())
        assertFailsWith<AcpStreamLineDecoder.LineTooLongException> { short.feed("\r\n".encodeToByteArray()) }
    }

    @Test
    fun reassemblesChunkedLinesCrLfAndSplitUtf8Sequences() {
        val decoder = AcpStreamLineDecoder(64)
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
        val decoder = AcpStreamLineDecoder(64)
        assertEquals(emptyList(), decoder.feed("partial".encodeToByteArray()))
        decoder.reset()
        assertEquals(listOf("fresh"), decoder.feed("fresh\n".encodeToByteArray()))
    }
}
