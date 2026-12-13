package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpBinaryFrameTest {
    @Test
    fun fixedBigEndianVectorEncodesAndDecodesExactly() {
        val generation = ConnectionGeneration(0x0102_0304_0506_0708L)
        val bridgeId = "b-1"
        val payload = byteArrayOf(0x7B, 0x7D, 0x0A)
        val expectedWire = byteArrayOf(
            // magic "KACP"
            0x4B, 0x41, 0x43, 0x50,
            // version = 1
            0x01,
            // encoding = 1 (zlib)
            0x01,
            // flags = 0x0000
            0x00, 0x00,
            // generation (big-endian int64)
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
            // N = 3 (big-endian uint16)
            0x00, 0x03,
            // bridgeId "b-1"
            0x62, 0x2D, 0x31,
            // payload
            0x7B, 0x7D, 0x0A,
        )

        val encoded = encodeAcpBinaryFrame(generation, bridgeId, AcpBinaryEncoding.Zlib, payload)
        assertContentEquals(expectedWire, encoded)

        val decoded = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(expectedWire))
        assertEquals(expectedWire.size.toLong(), decoded.wireBytes)
        assertEquals(generation, decoded.frame.generation)
        assertEquals(bridgeId, decoded.frame.bridgeId)
        assertEquals(AcpBinaryEncoding.Zlib, decoded.frame.encoding)
        assertContentEquals(payload, decoded.frame.payload)
    }

    @Test
    fun enforcesBridgeIdLengthGenerationAndPayloadBoundaries() {
        val payload = byteArrayOf(0x0A)

        // N = 1 and N = 128 valid; generation = 1 and Long.MAX_VALUE valid.
        for (gen in listOf(ConnectionGeneration(1L), ConnectionGeneration(Long.MAX_VALUE))) {
            for (bridgeId in listOf("a", "b".repeat(128), "桥".repeat(42) + "ab")) {
                assertTrue(bridgeId.encodeToByteArray().size in 1..128)
                val wire = encodeAcpBinaryFrame(gen, bridgeId, AcpBinaryEncoding.Identity, payload)
                val valid = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(wire))
                assertEquals(gen, valid.frame.generation)
                assertEquals(bridgeId, valid.frame.bridgeId)
                assertContentEquals(payload, valid.frame.payload)
            }
        }

        // Exact max payload (65,536 B) + max bridgeId (128 B) = 65,682 B valid.
        val maxBridgeId = "x".repeat(128)
        val maxPayload = ByteArray(AcpStreamMaxChunkBytes) { (it and 0x7F).toByte() }
        val maxWire = encodeAcpBinaryFrame(ConnectionGeneration(42L), maxBridgeId, AcpBinaryEncoding.Identity, maxPayload)
        assertEquals(AcpBinaryFrameMaxMessageBytes, maxWire.size)
        val maxDecoded = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(maxWire))
        assertContentEquals(maxPayload, maxDecoded.frame.payload)

        // Encode-side rejections
        assertFailsWith<IllegalArgumentException> {
            encodeAcpBinaryFrame(ConnectionGeneration(1L), "", AcpBinaryEncoding.Identity, payload)
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAcpBinaryFrame(ConnectionGeneration(1L), "y".repeat(129), AcpBinaryEncoding.Identity, payload)
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAcpBinaryFrame(ConnectionGeneration(1L), "b1", AcpBinaryEncoding.Identity, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAcpBinaryFrame(ConnectionGeneration(1L), "b1", AcpBinaryEncoding.Identity, ByteArray(AcpStreamMaxChunkBytes + 1))
        }
    }

    @Test
    fun rejectsUnroutableHeadersBeforeInspectingFlagsEncodingOrPayload() {
        val valid = encodeAcpBinaryFrame(ConnectionGeneration(5L), "bridge-ok", AcpBinaryEncoding.Identity, byteArrayOf(0x41))

        // Truncated fixed header (0..17 bytes)
        for (len in listOf(0, 1, 4, 17)) {
            val res = assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(valid.copyOf(len)))
            assertEquals(AcpBinaryFrameErrorKind.TruncatedHeader, res.kind)
        }

        // Bad magic (even with bad flags and unknown encoding, must be Unroutable first)
        val badMagic = valid.copyOf().also {
            it[0] = 0x00
            it[5] = 0x7F
            it[6] = 0xFF.toByte()
        }
        assertEquals(
            AcpBinaryFrameErrorKind.InvalidMagic,
            assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(badMagic)).kind,
        )

        // Unsupported version
        for (ver in listOf(0x00, 0x02, 0xFF)) {
            val badVer = valid.copyOf().also { it[4] = ver.toByte() }
            assertEquals(
                AcpBinaryFrameErrorKind.UnsupportedVersion,
                assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(badVer)).kind,
            )
        }

        // Non-positive generation (0, -1, Long.MIN_VALUE)
        for (badGen in listOf(0L, -1L, Long.MIN_VALUE)) {
            val frame = valid.copyOf().also {
                for (i in 0 until 8) {
                    it[8 + i] = ((badGen ushr (56 - i * 8)) and 0xFFL).toByte()
                }
            }
            assertEquals(
                AcpBinaryFrameErrorKind.InvalidGeneration,
                assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(frame)).kind,
            )
        }

        // N = 0 and N = 129
        for (badN in listOf(0, 129, 256, 65535)) {
            val frame = ByteArray(18 + 200).also {
                valid.copyInto(it, endIndex = 16)
                it[16] = ((badN ushr 8) and 0xFF).toByte()
                it[17] = (badN and 0xFF).toByte()
            }
            assertEquals(
                AcpBinaryFrameErrorKind.InvalidBridgeIdLength,
                assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(frame)).kind,
            )
        }

        // Truncated bridgeId
        val truncatedId = valid.copyOf(18 + "bridge-ok".length - 1)
        assertEquals(
            AcpBinaryFrameErrorKind.TruncatedBridgeId,
            assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(truncatedId)).kind,
        )

        // Strict UTF-8 rejections in bridgeId (lone continuation, truncated sequence, overlong, surrogate, 0xFF)
        val invalidUtf8Sequences = listOf(
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xE4.toByte(), 0xB8.toByte()),
            byteArrayOf(0xC0.toByte(), 0x80.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xFF.toByte()),
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
        )
        for (badUtf8 in invalidUtf8Sequences) {
            val frame = ByteArray(18 + badUtf8.size + 1)
            valid.copyInto(frame, endIndex = 16)
            frame[16] = 0
            frame[17] = badUtf8.size.toByte()
            badUtf8.copyInto(frame, destinationOffset = 18)
            frame[frame.lastIndex] = 0x41
            assertEquals(
                AcpBinaryFrameErrorKind.InvalidBridgeIdUtf8,
                assertIs<AcpBinaryFrameDecodeResult.Unroutable>(decodeAcpBinaryFrame(frame)).kind,
            )
        }
    }

    @Test
    fun producesRoutedErrorsForFlagsEncodingEmptyAndOversizedPayloads() {
        val gen = ConnectionGeneration(9L)
        val bridgeId = "bridge-route-1"
        val valid = encodeAcpBinaryFrame(gen, bridgeId, AcpBinaryEncoding.Identity, byteArrayOf(0x41))
        val expectedRoute = AcpBinaryRoute(gen, bridgeId)

        // Non-zero flags
        for (flags in listOf(0x0001, 0x0100, 0x8000)) {
            val badFlags = valid.copyOf().also {
                it[6] = ((flags ushr 8) and 0xFF).toByte()
                it[7] = (flags and 0xFF).toByte()
            }
            val err = assertIs<AcpBinaryFrameDecodeResult.RoutedError>(decodeAcpBinaryFrame(badFlags))
            assertEquals(expectedRoute, err.route)
            assertEquals(AcpBinaryFrameErrorKind.NonZeroFlags, err.kind)
        }

        // Unknown encoding
        for (enc in listOf(0x02, 0x7F, 0xFF)) {
            val badEnc = valid.copyOf().also { it[5] = enc.toByte() }
            val err = assertIs<AcpBinaryFrameDecodeResult.RoutedError>(decodeAcpBinaryFrame(badEnc))
            assertEquals(expectedRoute, err.route)
            assertEquals(AcpBinaryFrameErrorKind.UnknownEncoding, err.kind)
        }

        // Empty payload (header complete, 0 payload bytes)
        val emptyPayload = valid.copyOf(valid.size - 1)
        val emptyErr = assertIs<AcpBinaryFrameDecodeResult.RoutedError>(decodeAcpBinaryFrame(emptyPayload))
        assertEquals(expectedRoute, emptyErr.route)
        assertEquals(AcpBinaryFrameErrorKind.EmptyPayload, emptyErr.kind)

        // Payload > 65,536 B (65,537 B)
        val oversized = ByteArray(18 + bridgeId.length + AcpStreamMaxChunkBytes + 1)
        valid.copyInto(oversized, endIndex = 18 + bridgeId.length)
        val oversizedErr = assertIs<AcpBinaryFrameDecodeResult.RoutedError>(decodeAcpBinaryFrame(oversized))
        assertEquals(expectedRoute, oversizedErr.route)
        assertEquals(AcpBinaryFrameErrorKind.PayloadTooLarge, oversizedErr.kind)
    }

    @Test
    fun fragmentAssemblerReassemblesAcrossHeaderBridgeIdAndPayloadAndBoundsOversizedMessages() {
        val assembler = AcpBinaryFragmentAssembler()
        assertFalse(assembler.hasPendingFragments)

        // Split right inside fixed header, mid-UTF-8 bridgeId, and payload.
        val gen = ConnectionGeneration(3L)
        val bridgeId = "桥-uuid-1234"
        val payload = ("""{"jsonrpc":"2.0","id":7,"result":"ok"}""" + "\n").encodeToByteArray()
        val wire = encodeAcpBinaryFrame(gen, bridgeId, AcpBinaryEncoding.Identity, payload)

        val splits = listOf(3, 10, 19, 21, 35, wire.size)
        var start = 0
        var assembled: AcpBinaryFrameDecodeResult? = null
        for ((index, end) in splits.withIndex()) {
            val fin = index == splits.lastIndex
            assembled = assembler.accept(wire.copyOfRange(start, end), fin = fin)
            if (!fin) {
                assertNull(assembled)
                assertTrue(assembler.hasPendingFragments)
            }
            start = end
        }
        assertFalse(assembler.hasPendingFragments)
        val valid = assertIs<AcpBinaryFrameDecodeResult.Valid>(assembled)
        assertEquals(gen, valid.frame.generation)
        assertEquals(bridgeId, valid.frame.bridgeId)
        assertContentEquals(payload, valid.frame.payload)

        // Oversized fragmented message (> 65,682 B): discards body beyond prefix, reports RoutedError on FIN.
        val headerPrefix = wire.copyOf(18 + bridgeId.encodeToByteArray().size)
        assertNull(assembler.accept(headerPrefix.copyOfRange(0, 10), fin = false))
        assertNull(assembler.accept(headerPrefix.copyOfRange(10, headerPrefix.size), fin = false))
        val bigChunk = ByteArray(40_000) { 0x61 }
        assertNull(assembler.accept(bigChunk, fin = false))
        val overflowResult = assembler.accept(bigChunk, fin = true)
        assertFalse(assembler.hasPendingFragments)
        val routedErr = assertIs<AcpBinaryFrameDecodeResult.RoutedError>(overflowResult)
        assertEquals(AcpBinaryRoute(gen, bridgeId), routedErr.route)
        assertEquals(AcpBinaryFrameErrorKind.PayloadTooLarge, routedErr.kind)
        assertEquals((headerPrefix.size + 80_000).toLong(), routedErr.wireBytes)

        // Subsequent normal message works cleanly after overflow reset.
        val single = assertIs<AcpBinaryFrameDecodeResult.Valid>(assembler.accept(wire, fin = true))
        assertContentEquals(payload, single.frame.payload)
    }
}
