package io.github.stream29.kodex.utils.zlib

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val GoldenHelloPayload: ByteArray =
    ("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""" + "\n").encodeToByteArray()

private val GoldenZlibEmpty: ByteArray = byteArrayOf(
    0x78.toByte(), 0x5e.toByte(), 0x03.toByte(), 0x00.toByte(),
    0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
)

private val GoldenZlibHello: ByteArray = byteArrayOf(
    0x78.toByte(), 0x5e.toByte(), 0xab.toByte(), 0x56.toByte(), 0xca.toByte(), 0x2a.toByte(),
    0xce.toByte(), 0xcf.toByte(), 0x2b.toByte(), 0x2a.toByte(), 0x48.toByte(), 0x56.toByte(),
    0xb2.toByte(), 0x52.toByte(), 0x32.toByte(), 0xd2.toByte(), 0x33.toByte(), 0x50.toByte(),
    0xd2.toByte(), 0x51.toByte(), 0xca.toByte(), 0x4c.toByte(), 0x51.toByte(), 0xb2.toByte(),
    0x32.toByte(), 0xd4.toByte(), 0x51.toByte(), 0xca.toByte(), 0x4d.toByte(), 0x2d.toByte(),
    0xc9.toByte(), 0xc8.toByte(), 0x07.toByte(), 0x32.toByte(), 0x95.toByte(), 0x32.toByte(),
    0xf3.toByte(), 0x32.toByte(), 0x4b.toByte(), 0x32.toByte(), 0x13.toByte(), 0x73.toByte(),
    0x32.toByte(), 0xab.toByte(), 0x52.toByte(), 0x95.toByte(), 0x6a.toByte(), 0xb9.toByte(),
    0x00.toByte(), 0x57.toByte(), 0x59.toByte(), 0x0e.toByte(), 0x9d.toByte(),
)

private val GoldenZlibPresetDict: ByteArray = byteArrayOf(
    0x78.toByte(), 0x7d.toByte(), 0x3e.toByte(), 0x0c.toByte(), 0x06.toByte(), 0xf7.toByte(),
    0x2b.toByte(), 0x40.toByte(), 0x17.toByte(), 0x50.toByte(), 0x28.toByte(), 0x48.toByte(),
    0xac.toByte(), 0xcc.toByte(), 0xc9.toByte(), 0x4f.toByte(), 0x4c.toByte(), 0x01.toByte(),
    0x00.toByte(), 0x82.toByte(), 0x9a.toByte(), 0x0a.toByte(), 0x01.toByte(),
)

private val GoldenGzipEmpty: ByteArray = byteArrayOf(
    0x1f.toByte(), 0x8b.toByte(), 0x08.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
    0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x13.toByte(), 0x03.toByte(), 0x00.toByte(),
    0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
    0x00.toByte(), 0x00.toByte(),
)

private val GoldenGzipHello: ByteArray = byteArrayOf(
    0x1f.toByte(), 0x8b.toByte(), 0x08.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
    0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x13.toByte(), 0xab.toByte(), 0x56.toByte(),
    0xca.toByte(), 0x2a.toByte(), 0xce.toByte(), 0xcf.toByte(), 0x2b.toByte(), 0x2a.toByte(),
    0x48.toByte(), 0x56.toByte(), 0xb2.toByte(), 0x52.toByte(), 0x32.toByte(), 0xd2.toByte(),
    0x33.toByte(), 0x50.toByte(), 0xd2.toByte(), 0x51.toByte(), 0xca.toByte(), 0x4c.toByte(),
    0x51.toByte(), 0xb2.toByte(), 0x32.toByte(), 0xd4.toByte(), 0x51.toByte(), 0xca.toByte(),
    0x4d.toByte(), 0x2d.toByte(), 0xc9.toByte(), 0xc8.toByte(), 0x07.toByte(), 0x32.toByte(),
    0x95.toByte(), 0x32.toByte(), 0xf3.toByte(), 0x32.toByte(), 0x4b.toByte(), 0x32.toByte(),
    0x13.toByte(), 0x73.toByte(), 0x32.toByte(), 0xab.toByte(), 0x52.toByte(), 0x95.toByte(),
    0x6a.toByte(), 0xb9.toByte(), 0x00.toByte(), 0x57.toByte(), 0x38.toByte(), 0xa4.toByte(),
    0x80.toByte(), 0x2f.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
)

private val GoldenGzipAllOptionalFields: ByteArray = byteArrayOf(
    0x1f.toByte(), 0x8b.toByte(), 0x08.toByte(), 0x1f.toByte(), 0x11.toByte(), 0x22.toByte(),
    0x33.toByte(), 0x44.toByte(), 0x02.toByte(), 0x00.toByte(), 0x06.toByte(), 0x00.toByte(),
    0x4b.toByte(), 0x44.toByte(), 0x02.toByte(), 0x00.toByte(), 0x4f.toByte(), 0x4b.toByte(),
    0x74.toByte(), 0x65.toByte(), 0x72.toByte(), 0x6d.toByte(), 0x2e.toByte(), 0x6c.toByte(),
    0x6f.toByte(), 0x67.toByte(), 0x00.toByte(), 0x67.toByte(), 0x7a.toByte(), 0x69.toByte(),
    0x70.toByte(), 0x20.toByte(), 0x63.toByte(), 0x6f.toByte(), 0x6d.toByte(), 0x6d.toByte(),
    0x65.toByte(), 0x6e.toByte(), 0x74.toByte(), 0x00.toByte(), 0x15.toByte(), 0x84.toByte(),
    0xcb.toByte(), 0x2f.toByte(), 0x28.toByte(), 0xc9.toByte(), 0xcc.toByte(), 0xcf.toByte(),
    0x4b.toByte(), 0xcc.toByte(), 0xd1.toByte(), 0x4d.toByte(), 0xcb.toByte(), 0x4c.toByte(),
    0xcd.toByte(), 0x49.toByte(), 0x29.toByte(), 0xd6.toByte(), 0x2d.toByte(), 0x48.toByte(),
    0xac.toByte(), 0xcc.toByte(), 0xc9.toByte(), 0x4f.toByte(), 0x4c.toByte(), 0x01.toByte(),
    0x00.toByte(), 0x35.toByte(), 0xb8.toByte(), 0x6c.toByte(), 0x76.toByte(), 0x17.toByte(),
    0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
)

private val GoldenRawDeflate: ByteArray = byteArrayOf(
    0xcb.toByte(), 0x2f.toByte(), 0x28.toByte(), 0xc9.toByte(), 0xcc.toByte(), 0xcf.toByte(),
    0x4b.toByte(), 0xcc.toByte(), 0xd1.toByte(), 0x4d.toByte(), 0xcb.toByte(), 0x4c.toByte(),
    0xcd.toByte(), 0x49.toByte(), 0x29.toByte(), 0xd6.toByte(), 0x2d.toByte(), 0x48.toByte(),
    0xac.toByte(), 0xcc.toByte(), 0xc9.toByte(), 0x4f.toByte(), 0x4c.toByte(), 0x01.toByte(),
    0x00.toByte(),
)

private fun deterministicPseudoRandom(size: Int, seed: Long = 0x5EED_1234_5678_9ABCL): ByteArray {
    var state = seed
    return ByteArray(size) {
        state = state * 6364136223846793005L + 1442695040888963407L
        ((state ushr 33) and 0xFFL).toByte()
    }
}

private fun compressibleText(size: Int): ByteArray {
    val pattern = """{"jsonrpc":"2.0","method":"session/update","params":{"text":"hello 世界\n"}}"""
        .encodeToByteArray()
    return ByteArray(size) { index -> pattern[index % pattern.size] }
}

val blockCodecTest by testSuite {
    test("decodes fixed cross-platform golden zlib and gzip vectors including optional gzip headers and OS variants") {
        assertContentEquals(ByteArray(0), decompressBlock(GoldenZlibEmpty, ZlibFormat.Zlib, maxOutputBytes = 0))
        assertContentEquals(GoldenHelloPayload, decompressBlock(GoldenZlibHello, ZlibFormat.Zlib, maxOutputBytes = GoldenHelloPayload.size))
        assertContentEquals(ByteArray(0), decompressBlock(GoldenGzipEmpty, ZlibFormat.Gzip, maxOutputBytes = 0))
        assertContentEquals(GoldenHelloPayload, decompressBlock(GoldenGzipHello, ZlibFormat.Gzip, maxOutputBytes = GoldenHelloPayload.size))
        assertContentEquals(
            "optional-fields-payload".encodeToByteArray(),
            decompressBlock(GoldenGzipAllOptionalFields, ZlibFormat.Gzip, maxOutputBytes = 64),
        )
        // Gzip header OS byte variations (Unix=0x03, FAT=0x00, Unknown=0xFF) must all decode cleanly.
        for (osByte in listOf(0x00, 0x03, 0x0B, 0xFF)) {
            val variant = GoldenGzipHello.copyOf().also { it[9] = osByte.toByte() }
            assertContentEquals(GoldenHelloPayload, decompressBlock(variant, ZlibFormat.Gzip, maxOutputBytes = 64))
        }
    }

    test("round-trips zlib and gzip across boundary sizes and respects 512 B threshold and no-gain fallback") {
        val sizes = listOf(0, 1, 511, 512, 513, 8191, 8192, 8193, 65_536, 131_072)
        for (format in ZlibFormat.entries) {
            for (size in sizes) {
                val input = compressibleText(size)
                val compressed = compressBlock(input, format)
                val decoded = decompressBlock(compressed, format, maxOutputBytes = size)
                assertContentEquals(input, decoded, "Round-trip failed for $format size=$size")
                if (size > 0) {
                    val exceeded = assertFailsWith<BlockCodecException> {
                        decompressBlock(compressed, format, maxOutputBytes = size - 1)
                    }
                    assertEquals(BlockCodecErrorKind.OutputLimitExceeded, exceeded.kind)
                }

                val selective = compressBlockIfBeneficial(input, format)
                if (size < DefaultBlockCompressionMinBytes) {
                    assertFalse(selective.compressed, "$format size=$size must stay uncompressed below 512 B")
                    assertContentEquals(input, selective.bytes)
                } else {
                    assertTrue(selective.compressed, "$format compressible size=$size should compress")
                    assertTrue(selective.bytes.size < input.size)
                    assertContentEquals(input, decompressBlock(selective.bytes, format, maxOutputBytes = size))
                }
            }

            // Incompressible payloads >= 512 B must fall back to original bytes.
            for (size in listOf(512, 513, 4096, 65_536)) {
                val randomBytes = deterministicPseudoRandom(size)
                val selective = compressBlockIfBeneficial(randomBytes, format)
                assertFalse(selective.compressed, "$format random size=$size must fall back to identity")
                assertContentEquals(randomBytes, selective.bytes)
            }
        }
    }

    test("rejects zip-bomb immediately at maxOutputBytes + 1 without exhausting memory") {
        val bombPlain = ByteArray(1024 * 1024) { 0x41.toByte() }
        for (format in ZlibFormat.entries) {
            val bombWire = compressBlock(bombPlain, format)
            assertTrue(bombWire.size < 8192, "Expected tiny compressed bomb for $format, got ${bombWire.size}")
            for (cap in listOf(0, 1, 8192, 65_536, 131_072)) {
                val ex = assertFailsWith<BlockCodecException> {
                    decompressBlock(bombWire, format, maxOutputBytes = cap)
                }
                assertEquals(BlockCodecErrorKind.OutputLimitExceeded, ex.kind)
            }
        }
    }

    test("rejects preset dictionary, mixed containers, raw deflate, concatenated streams, trailing bytes, truncation, and checksum corruption") {
        // Preset dictionary
        val dictEx = assertFailsWith<BlockCodecException> {
            decompressBlock(GoldenZlibPresetDict, ZlibFormat.Zlib, maxOutputBytes = 1024)
        }
        assertEquals(BlockCodecErrorKind.UnsupportedDictionary, dictEx.kind)

        // Container mix-up and raw deflate
        assertFailsWith<BlockCodecException> { decompressBlock(GoldenGzipHello, ZlibFormat.Zlib, maxOutputBytes = 1024) }
        assertFailsWith<BlockCodecException> { decompressBlock(GoldenZlibHello, ZlibFormat.Gzip, maxOutputBytes = 1024) }
        assertFailsWith<BlockCodecException> { decompressBlock(GoldenRawDeflate, ZlibFormat.Zlib, maxOutputBytes = 1024) }
        assertFailsWith<BlockCodecException> { decompressBlock(GoldenRawDeflate, ZlibFormat.Gzip, maxOutputBytes = 1024) }

        // Empty input
        for (format in ZlibFormat.entries) {
            val emptyEx = assertFailsWith<BlockCodecException> { decompressBlock(ByteArray(0), format, maxOutputBytes = 64) }
            assertEquals(BlockCodecErrorKind.TruncatedStream, emptyEx.kind)
        }

        // Trailing bytes & concatenated streams
        for ((format, valid) in listOf(ZlibFormat.Zlib to GoldenZlibHello, ZlibFormat.Gzip to GoldenGzipHello)) {
            val withTrailing = valid + byteArrayOf(0x00)
            assertEquals(
                BlockCodecErrorKind.TrailingData,
                assertFailsWith<BlockCodecException> { decompressBlock(withTrailing, format, maxOutputBytes = 1024) }.kind,
            )
            val concatenated = valid + valid
            assertEquals(
                BlockCodecErrorKind.TrailingData,
                assertFailsWith<BlockCodecException> { decompressBlock(concatenated, format, maxOutputBytes = 1024) }.kind,
            )
            // Truncated at every prefix
            for (cut in listOf(1, valid.size / 2, valid.size - 1)) {
                assertFailsWith<BlockCodecException>(
                    "Expected failure for $format truncated to $cut/${valid.size}",
                ) {
                    decompressBlock(valid.copyOf(cut), format, maxOutputBytes = 1024)
                }
            }
        }

        // Corrupted Adler-32 on zlib
        val badAdler = GoldenZlibHello.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertEquals(
            BlockCodecErrorKind.ChecksumMismatch,
            assertFailsWith<BlockCodecException> { decompressBlock(badAdler, ZlibFormat.Zlib, maxOutputBytes = 1024) }.kind,
        )

        // Corrupted CRC32 on gzip
        val badCrc = GoldenGzipHello.copyOf().also { it[it.size - 6] = (it[it.size - 6].toInt() xor 0x55).toByte() }
        assertEquals(
            BlockCodecErrorKind.ChecksumMismatch,
            assertFailsWith<BlockCodecException> { decompressBlock(badCrc, ZlibFormat.Gzip, maxOutputBytes = 1024) }.kind,
        )

        // Corrupted ISIZE on gzip
        val badIsize = GoldenGzipHello.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertEquals(
            BlockCodecErrorKind.LengthMismatch,
            assertFailsWith<BlockCodecException> { decompressBlock(badIsize, ZlibFormat.Gzip, maxOutputBytes = 1024) }.kind,
        )

        // Reserved FLG bits set in gzip header
        for (reservedBit in listOf(0x20, 0x40, 0x80)) {
            val badFlag = GoldenGzipHello.copyOf().also { it[3] = (it[3].toInt() or reservedBit).toByte() }
            assertEquals(
                BlockCodecErrorKind.InvalidHeader,
                assertFailsWith<BlockCodecException> { decompressBlock(badFlag, ZlibFormat.Gzip, maxOutputBytes = 1024) }.kind,
            )
        }

        // Corrupted FHCRC in gzip header (offset 40..41 in GoldenGzipAllOptionalFields)
        val badHcrc = GoldenGzipAllOptionalFields.copyOf().also { it[40] = (it[40].toInt() xor 0xFF).toByte() }
        assertEquals(
            BlockCodecErrorKind.ChecksumMismatch,
            assertFailsWith<BlockCodecException> { decompressBlock(badHcrc, ZlibFormat.Gzip, maxOutputBytes = 1024) }.kind,
        )
    }

    test("propagates cancellation during multi-chunk loops without masking and releases resources cleanly") {
        val large = compressibleText(65_536)
        for (format in ZlibFormat.entries) {
            val compressed = compressBlock(large, format)
            var decompressChecks = 0
            assertFailsWith<CancellationException> {
                decompressBlock(compressed, format, maxOutputBytes = large.size) {
                    decompressChecks += 1
                    if (decompressChecks >= 3) throw CancellationException("cancelled mid-decompress")
                }
            }
            assertTrue(decompressChecks >= 3)

            // Random 64 KiB produces multiple 8 KiB deflate output chunks.
            val incompressible = deterministicPseudoRandom(65_536)
            var compressChecks = 0
            assertFailsWith<CancellationException> {
                compressBlock(incompressible, format) {
                    compressChecks += 1
                    if (compressChecks >= 3) throw CancellationException("cancelled mid-compress")
                }
            }
            assertTrue(compressChecks >= 3)

            // Subsequent codec calls continue working cleanly after cancelled calls.
            assertContentEquals(large, decompressBlock(compressed, format, maxOutputBytes = large.size))
        }

        val compressedSuspending = compressBlockSuspending(large, ZlibFormat.Zlib)
        assertContentEquals(large, decompressBlockSuspending(compressedSuspending, ZlibFormat.Zlib, maxOutputBytes = large.size))

        val cancelledJob = Job().apply { cancel() }
        assertFailsWith<CancellationException> {
            withContext(cancelledJob) {
                compressBlockSuspending(large, ZlibFormat.Zlib)
            }
        }
        assertFailsWith<CancellationException> {
            withContext(cancelledJob) {
                decompressBlockSuspending(compressedSuspending, ZlibFormat.Zlib, maxOutputBytes = large.size)
            }
        }
    }
}
