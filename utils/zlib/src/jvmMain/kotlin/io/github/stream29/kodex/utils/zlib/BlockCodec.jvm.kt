package io.github.stream29.kodex.utils.zlib

import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

private const val GzipId1: Int = 0x1F
private const val GzipId2: Int = 0x8B
private const val GzipMethodDeflate: Int = 0x08
private const val GzipFlagHcrc: Int = 0x02
private const val GzipFlagExtra: Int = 0x04
private const val GzipFlagName: Int = 0x08
private const val GzipFlagComment: Int = 0x10
private const val GzipFlagReservedMask: Int = 0xE0
private const val GzipFixedHeaderBytes: Int = 10
private const val GzipTrailerBytes: Int = 8

private val StandardGzipHeader: ByteArray = byteArrayOf(
    0x1F,
    0x8B.toByte(),
    0x08,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0xFF.toByte(),
)

internal actual fun platformCompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    level: Int,
    checkCancellation: () -> Unit,
): ByteArray = when (format) {
    ZlibFormat.Zlib -> compressZlibJvm(input, level, checkCancellation)
    ZlibFormat.Gzip -> compressGzipJvm(input, level, checkCancellation)
}

internal actual fun platformDecompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit,
): ByteArray = when (format) {
    ZlibFormat.Zlib -> decompressZlibJvm(input, maxOutputBytes, checkCancellation)
    ZlibFormat.Gzip -> decompressGzipJvm(input, maxOutputBytes, checkCancellation)
}

private fun compressZlibJvm(
    input: ByteArray,
    level: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    val deflater = Deflater(level, false)
    try {
        deflater.setInput(input)
        deflater.finish()
        return drainDeflater(deflater, checkCancellation)
    } finally {
        deflater.end()
    }
}

private fun compressGzipJvm(
    input: ByteArray,
    level: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    val crc = CRC32()
    crc.update(input)
    val deflater = Deflater(level, true)
    val deflatedBody = try {
        deflater.setInput(input)
        deflater.finish()
        drainDeflater(deflater, checkCancellation)
    } finally {
        deflater.end()
    }
    val out = ByteArray(StandardGzipHeader.size + deflatedBody.size + GzipTrailerBytes)
    StandardGzipHeader.copyInto(out, destinationOffset = 0)
    deflatedBody.copyInto(out, destinationOffset = StandardGzipHeader.size)
    val trailerOffset = StandardGzipHeader.size + deflatedBody.size
    writeLeUInt32(out, trailerOffset, crc.value)
    writeLeUInt32(out, trailerOffset + 4, input.size.toLong() and 0xFFFF_FFFFL)
    return out
}

private fun drainDeflater(
    deflater: Deflater,
    checkCancellation: () -> Unit,
): ByteArray {
    val buffer = ByteArray(BlockCodecBufferBytes)
    val chunks = ArrayList<ByteArray>()
    var totalOut = 0
    while (!deflater.finished()) {
        checkCancellation()
        val written = deflater.deflate(buffer)
        if (written > 0) {
            chunks.add(buffer.copyOf(written))
            totalOut += written
        } else if (!deflater.finished()) {
            throw BlockCodecException(
                BlockCodecErrorKind.CompressorFailure,
                "JVM Deflater made no progress before finishing",
            )
        }
    }
    return combineBlockChunks(chunks, totalOut)
}

private fun decompressZlibJvm(
    input: ByteArray,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    val inflater = Inflater(false)
    try {
        inflater.setInput(input)
        val buffer = ByteArray(BlockCodecBufferBytes)
        val chunks = ArrayList<ByteArray>()
        var totalOut = 0
        while (true) {
            checkCancellation()
            val remaining = maxOutputBytes.toLong() - totalOut.toLong()
            val requestLen = minOf(buffer.size.toLong(), remaining + 1L).toInt()
            val written = try {
                inflater.inflate(buffer, 0, requestLen)
            } catch (ex: DataFormatException) {
                throw classifyJvmDataFormatException("zlib", ex)
            }
            if (written.toLong() > remaining) {
                throw BlockCodecException(
                    BlockCodecErrorKind.OutputLimitExceeded,
                    "Decompressed zlib output exceeds maximum of $maxOutputBytes bytes",
                )
            }
            if (written > 0) {
                chunks.add(buffer.copyOf(written))
                totalOut += written
            } else {
                when {
                    inflater.finished() -> break
                    inflater.needsDictionary() -> throw BlockCodecException(
                        BlockCodecErrorKind.UnsupportedDictionary,
                        "Zlib preset dictionary is not supported",
                    )
                    inflater.needsInput() -> throw BlockCodecException(
                        BlockCodecErrorKind.TruncatedStream,
                        "Truncated zlib stream",
                    )
                    else -> throw BlockCodecException(
                        BlockCodecErrorKind.CorruptStream,
                        "Zlib inflater stalled without completing stream",
                    )
                }
            }
        }
        if (inflater.remaining != 0 || inflater.bytesRead != input.size.toLong()) {
            throw BlockCodecException(
                BlockCodecErrorKind.TrailingData,
                "Trailing bytes (${inflater.remaining}) after zlib stream",
            )
        }
        return combineBlockChunks(chunks, totalOut)
    } finally {
        inflater.end()
    }
}

private fun decompressGzipJvm(
    input: ByteArray,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    val bodyOffset = parseAndValidateGzipHeader(input)
    if (input.size - bodyOffset < GzipTrailerBytes) {
        throw BlockCodecException(
            BlockCodecErrorKind.TruncatedStream,
            "Truncated gzip stream: missing trailer",
        )
    }
    val crc = CRC32()
    val inflater = Inflater(true)
    try {
        inflater.setInput(input, bodyOffset, input.size - bodyOffset)
        val buffer = ByteArray(BlockCodecBufferBytes)
        val chunks = ArrayList<ByteArray>()
        var totalOut = 0
        while (true) {
            checkCancellation()
            val remaining = maxOutputBytes.toLong() - totalOut.toLong()
            val requestLen = minOf(buffer.size.toLong(), remaining + 1L).toInt()
            val written = try {
                inflater.inflate(buffer, 0, requestLen)
            } catch (ex: DataFormatException) {
                throw classifyJvmDataFormatException("gzip", ex)
            }
            if (written.toLong() > remaining) {
                throw BlockCodecException(
                    BlockCodecErrorKind.OutputLimitExceeded,
                    "Decompressed gzip output exceeds maximum of $maxOutputBytes bytes",
                )
            }
            if (written > 0) {
                crc.update(buffer, 0, written)
                chunks.add(buffer.copyOf(written))
                totalOut += written
            } else {
                when {
                    inflater.finished() -> break
                    inflater.needsDictionary() -> throw BlockCodecException(
                        BlockCodecErrorKind.UnsupportedDictionary,
                        "Gzip stream unexpectedly requested preset dictionary",
                    )
                    inflater.needsInput() -> throw BlockCodecException(
                        BlockCodecErrorKind.TruncatedStream,
                        "Truncated gzip DEFLATE payload",
                    )
                    else -> throw BlockCodecException(
                        BlockCodecErrorKind.CorruptStream,
                        "Gzip inflater stalled without completing stream",
                    )
                }
            }
        }
        val trailerOffsetLong = bodyOffset.toLong() + inflater.bytesRead
        val remainingBytes = input.size.toLong() - trailerOffsetLong
        if (remainingBytes < GzipTrailerBytes.toLong()) {
            throw BlockCodecException(
                BlockCodecErrorKind.TruncatedStream,
                "Truncated gzip trailer ($remainingBytes bytes remaining)",
            )
        }
        if (remainingBytes > GzipTrailerBytes.toLong()) {
            throw BlockCodecException(
                BlockCodecErrorKind.TrailingData,
                "Trailing bytes (${remainingBytes - GzipTrailerBytes}) or concatenated gzip member is not allowed",
            )
        }
        val trailerOffset = trailerOffsetLong.toInt()
        val expectedCrc32 = readLeUInt32(input, trailerOffset)
        val expectedIsize = readLeUInt32(input, trailerOffset + 4)
        if (crc.value != expectedCrc32) {
            throw BlockCodecException(
                BlockCodecErrorKind.ChecksumMismatch,
                "Gzip CRC32 mismatch",
            )
        }
        val actualIsize = totalOut.toLong() and 0xFFFF_FFFFL
        if (actualIsize != expectedIsize) {
            throw BlockCodecException(
                BlockCodecErrorKind.LengthMismatch,
                "Gzip ISIZE mismatch",
            )
        }
        return combineBlockChunks(chunks, totalOut)
    } finally {
        inflater.end()
    }
}

private fun parseAndValidateGzipHeader(input: ByteArray): Int {
    if (input.size < GzipFixedHeaderBytes) {
        throw BlockCodecException(
            BlockCodecErrorKind.TruncatedStream,
            "Truncated gzip header (${input.size} bytes)",
        )
    }
    val id1 = input[0].toInt() and 0xFF
    val id2 = input[1].toInt() and 0xFF
    val cm = input[2].toInt() and 0xFF
    if (id1 != GzipId1 || id2 != GzipId2) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidHeader,
            "Invalid gzip magic bytes",
        )
    }
    if (cm != GzipMethodDeflate) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidHeader,
            "Unsupported gzip compression method: $cm",
        )
    }
    val flg = input[3].toInt() and 0xFF
    if ((flg and GzipFlagReservedMask) != 0) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidHeader,
            "Gzip header has reserved flag bits set",
        )
    }
    var pos = GzipFixedHeaderBytes
    if ((flg and GzipFlagExtra) != 0) {
        if (pos + 2 > input.size) {
            throw BlockCodecException(
                BlockCodecErrorKind.TruncatedStream,
                "Truncated gzip FEXTRA length",
            )
        }
        val xlen = (input[pos].toInt() and 0xFF) or ((input[pos + 1].toInt() and 0xFF) shl 8)
        pos += 2
        if (pos + xlen > input.size) {
            throw BlockCodecException(
                BlockCodecErrorKind.TruncatedStream,
                "Truncated gzip FEXTRA field",
            )
        }
        pos += xlen
    }
    if ((flg and GzipFlagName) != 0) {
        val nul = findZeroByte(input, pos)
        if (nul < 0) {
            throw BlockCodecException(
                BlockCodecErrorKind.TruncatedStream,
                "Unterminated gzip FNAME header",
            )
        }
        pos = nul + 1
    }
    if ((flg and GzipFlagComment) != 0) {
        val nul = findZeroByte(input, pos)
        if (nul < 0) {
            throw BlockCodecException(
                BlockCodecErrorKind.TruncatedStream,
                "Unterminated gzip FCOMMENT header",
            )
        }
        pos = nul + 1
    }
    if ((flg and GzipFlagHcrc) != 0) {
        if (pos + 2 > input.size) {
            throw BlockCodecException(
                BlockCodecErrorKind.TruncatedStream,
                "Truncated gzip FHCRC field",
            )
        }
        val headerCrc = CRC32()
        headerCrc.update(input, 0, pos)
        val expectedCrc16 = (headerCrc.value and 0xFFFFL).toInt()
        val actualCrc16 = (input[pos].toInt() and 0xFF) or ((input[pos + 1].toInt() and 0xFF) shl 8)
        if (actualCrc16 != expectedCrc16) {
            throw BlockCodecException(
                BlockCodecErrorKind.ChecksumMismatch,
                "Gzip header FHCRC mismatch",
            )
        }
        pos += 2
    }
    return pos
}

private fun findZeroByte(bytes: ByteArray, start: Int): Int {
    for (i in start until bytes.size) {
        if (bytes[i] == 0.toByte()) return i
    }
    return -1
}

private fun classifyJvmDataFormatException(formatName: String, ex: DataFormatException): BlockCodecException {
    val msg = ex.message.orEmpty().lowercase()
    val kind = when {
        "data check" in msg || "header crc" in msg -> BlockCodecErrorKind.ChecksumMismatch
        "length check" in msg -> BlockCodecErrorKind.LengthMismatch
        "header" in msg || "compression method" in msg || "window size" in msg || "flag" in msg ->
            BlockCodecErrorKind.InvalidHeader
        else -> BlockCodecErrorKind.CorruptStream
    }
    return BlockCodecException(
        kind = kind,
        message = "Invalid $formatName stream" + ex.message?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty(),
        cause = ex,
    )
}

private fun readLeUInt32(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

private fun writeLeUInt32(target: ByteArray, offset: Int, value: Long) {
    target[offset] = (value and 0xFFL).toByte()
    target[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
    target[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
    target[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
}
