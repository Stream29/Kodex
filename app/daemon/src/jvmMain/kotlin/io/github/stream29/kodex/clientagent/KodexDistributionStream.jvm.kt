package io.github.stream29.kodex.clientagent

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

private const val JvmStreamBufferBytes: Int = 64 * 1024
private const val JvmMaxGzipHeaderBytes: Int = 64 * 1024 + 10
private const val JvmGzipId1: Int = 0x1F
private const val JvmGzipId2: Int = 0x8B
private const val JvmGzipMethodDeflate: Int = 0x08
private const val JvmGzipFlagHcrc: Int = 0x02
private const val JvmGzipFlagExtra: Int = 0x04
private const val JvmGzipFlagName: Int = 0x08
private const val JvmGzipFlagComment: Int = 0x10
private const val JvmGzipFlagReservedMask: Int = 0xE0
private const val JvmGzipTrailerBytes: Int = 8

internal actual suspend fun streamKodexDistributionBytes(
    channel: ByteReadChannel,
    mode: KodexDistributionStreamMode,
    maxWireBytes: Long,
    maxDecodedBytes: Long,
    consume: suspend (ByteArray, Int) -> Unit,
) {
    require(maxWireBytes > 0L && maxDecodedBytes > 0L) {
        "Stream size bounds must be positive."
    }
    val input = ByteArray(JvmStreamBufferBytes)
    if (mode == KodexDistributionStreamMode.RawOnly) {
        streamRawJvm(
            channel = channel,
            input = input,
            initialCount = 0,
            initialWireBytes = 0L,
            maxWireBytes = maxWireBytes,
            maxDecodedBytes = maxDecodedBytes,
            consume = consume,
        )
        return
    }

    var first = 0
    var wireTotal = 0L
    while (first < 2) {
        currentCoroutineContext().ensureActive()
        val count = readBoundedWireChunkJvm(
            channel = channel,
            buffer = input,
            offset = first,
            maxCount = 2 - first,
            wireTotal = wireTotal,
            maxWireBytes = maxWireBytes,
        )
        if (count < 0) break
        if (count == 0) continue
        wireTotal += count.toLong()
        first += count
    }

    val hasGzipMagic = first == 2 &&
        (input[0].toInt() and 0xFF) == JvmGzipId1 &&
        (input[1].toInt() and 0xFF) == JvmGzipId2
    if (hasGzipMagic) {
        inflateGzipJvm(
            channel = channel,
            initialBuffer = input,
            initialCount = first,
            initialWireBytes = wireTotal,
            maxWireBytes = maxWireBytes,
            maxDecodedBytes = maxDecodedBytes,
            consume = consume,
        )
    } else {
        if (mode == KodexDistributionStreamMode.RequireGzip) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.MissingGzipHeader,
                "Missing gzip header on static binary object.",
            )
        }
        streamRawJvm(
            channel = channel,
            input = input,
            initialCount = first,
            initialWireBytes = wireTotal,
            maxWireBytes = maxWireBytes,
            maxDecodedBytes = maxDecodedBytes,
            consume = consume,
        )
    }
}

private suspend fun streamRawJvm(
    channel: ByteReadChannel,
    input: ByteArray,
    initialCount: Int,
    initialWireBytes: Long,
    maxWireBytes: Long,
    maxDecodedBytes: Long,
    consume: suspend (ByteArray, Int) -> Unit,
) {
    var wireTotal = initialWireBytes
    var decodedTotal = 0L
    if (initialCount > 0) {
        if (initialCount.toLong() > maxDecodedBytes) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.DecodedSizeExceeded,
                "Downloaded binary exceeds expected size ($maxDecodedBytes bytes).",
            )
        }
        decodedTotal += initialCount.toLong()
        consume(input, initialCount)
    }
    while (true) {
        currentCoroutineContext().ensureActive()
        val remainingDecoded = maxDecodedBytes - decodedTotal
        val maxRead = minOf(input.size.toLong(), remainingDecoded + 1L).toInt()
        val count = readBoundedWireChunkJvm(
            channel = channel,
            buffer = input,
            offset = 0,
            maxCount = maxRead,
            wireTotal = wireTotal,
            maxWireBytes = maxWireBytes,
        )
        if (count < 0) break
        if (count == 0) continue
        wireTotal += count.toLong()
        if (count.toLong() > remainingDecoded) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.DecodedSizeExceeded,
                "Downloaded binary exceeds expected size ($maxDecodedBytes bytes).",
            )
        }
        decodedTotal += count.toLong()
        consume(input, count)
    }
}

private suspend fun inflateGzipJvm(
    channel: ByteReadChannel,
    initialBuffer: ByteArray,
    initialCount: Int,
    initialWireBytes: Long,
    maxWireBytes: Long,
    maxDecodedBytes: Long,
    consume: suspend (ByteArray, Int) -> Unit,
) {
    val reader = BoundedJvmChannelReader(
        channel = channel,
        buffer = initialBuffer,
        initialCount = initialCount,
        initialWireBytes = initialWireBytes,
        maxWireBytes = maxWireBytes,
    )
    parseSingleMemberGzipHeader(reader)

    val crc = CRC32()
    val inflater = Inflater(true)
    val output = ByteArray(JvmStreamBufferBytes)
    var decodedTotal = 0L
    try {
        while (!inflater.finished()) {
            currentCoroutineContext().ensureActive()
            if (inflater.needsInput()) {
                if (!reader.ensureBuffered()) {
                    throw KodexDistributionStreamException(
                        KodexDistributionStreamFailureKind.TruncatedGzipStream,
                        "Truncated gzip DEFLATE payload.",
                    )
                }
                val sliceStart = reader.pos
                val sliceLen = reader.limit - sliceStart
                inflater.setInput(reader.buffer, sliceStart, sliceLen)
                reader.pos = reader.limit
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                val remainingDecoded = maxDecodedBytes - decodedTotal
                val requestLen = minOf(output.size.toLong(), remainingDecoded + 1L).toInt()
                val written = try {
                    inflater.inflate(output, 0, requestLen)
                } catch (failure: DataFormatException) {
                    throw KodexDistributionStreamException(
                        KodexDistributionStreamFailureKind.CorruptGzipStream,
                        "Invalid gzip binary stream" +
                            failure.message?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty(),
                        failure,
                    )
                }
                if (written.toLong() > remainingDecoded) {
                    throw KodexDistributionStreamException(
                        KodexDistributionStreamFailureKind.DecodedSizeExceeded,
                        "Decoded binary exceeds expected size ($maxDecodedBytes bytes).",
                    )
                }
                if (written > 0) {
                    crc.update(output, 0, written)
                    decodedTotal += written.toLong()
                    consume(output, written)
                }
                if (inflater.finished()) {
                    reader.rewind(inflater.remaining)
                    break
                }
                if (written == 0) {
                    when {
                        inflater.needsDictionary() -> throw KodexDistributionStreamException(
                            KodexDistributionStreamFailureKind.CorruptGzipStream,
                            "Preset dictionary is not supported in gzip binary stream.",
                        )
                        inflater.needsInput() -> break
                        else -> throw KodexDistributionStreamException(
                            KodexDistributionStreamFailureKind.CorruptGzipStream,
                            "Gzip inflater stalled without completing stream.",
                        )
                    }
                }
            }
        }
    } finally {
        inflater.end()
    }

    val trailer = ByteArray(JvmGzipTrailerBytes)
    if (!reader.readExact(trailer, 0, JvmGzipTrailerBytes)) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.TruncatedGzipStream,
            "Truncated gzip trailer.",
        )
    }
    if (reader.hasTrailingByte()) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.TrailingBytes,
            "Trailing bytes or concatenated gzip member after gzip binary stream.",
        )
    }
    val expectedCrc32 = readTrailerUInt32Le(trailer, 0)
    val expectedIsize = readTrailerUInt32Le(trailer, 4)
    if (crc.value != expectedCrc32) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.CorruptGzipStream,
            "Gzip CRC32 mismatch.",
        )
    }
    val actualIsize = decodedTotal and 0xFFFF_FFFFL
    if (actualIsize != expectedIsize) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.CorruptGzipStream,
            "Gzip ISIZE mismatch.",
        )
    }
}

private suspend fun parseSingleMemberGzipHeader(reader: BoundedJvmChannelReader) {
    val headerCrc = CRC32()
    var headerBytes = 0

    suspend fun nextHeaderByte(errorMessage: String): Int {
        if (headerBytes >= JvmMaxGzipHeaderBytes) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.CorruptGzipStream,
                "Gzip header exceeds maximum allowed size ($JvmMaxGzipHeaderBytes bytes).",
            )
        }
        val b = reader.readByteOrEof()
        if (b < 0) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.TruncatedGzipStream,
                errorMessage,
            )
        }
        headerBytes++
        headerCrc.update(b)
        return b
    }

    val id1 = nextHeaderByte("Truncated gzip header.")
    val id2 = nextHeaderByte("Truncated gzip header.")
    val cm = nextHeaderByte("Truncated gzip header.")
    val flg = nextHeaderByte("Truncated gzip header.")
    repeat(6) { nextHeaderByte("Truncated gzip header.") }

    if (id1 != JvmGzipId1 || id2 != JvmGzipId2) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.MissingGzipHeader,
            "Invalid gzip magic bytes.",
        )
    }
    if (cm != JvmGzipMethodDeflate) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.CorruptGzipStream,
            "Unsupported gzip compression method: $cm.",
        )
    }
    if ((flg and JvmGzipFlagReservedMask) != 0) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.CorruptGzipStream,
            "Gzip header has reserved flag bits set.",
        )
    }
    if ((flg and JvmGzipFlagExtra) != 0) {
        val lo = nextHeaderByte("Truncated gzip FEXTRA length.")
        val hi = nextHeaderByte("Truncated gzip FEXTRA length.")
        val xlen = lo or (hi shl 8)
        repeat(xlen) { nextHeaderByte("Truncated gzip FEXTRA field.") }
    }
    if ((flg and JvmGzipFlagName) != 0) {
        while (nextHeaderByte("Unterminated gzip FNAME header.") != 0) {
            // Consumed into headerCrc until NUL terminator.
        }
    }
    if ((flg and JvmGzipFlagComment) != 0) {
        while (nextHeaderByte("Unterminated gzip FCOMMENT header.") != 0) {
            // Consumed into headerCrc until NUL terminator.
        }
    }
    if ((flg and JvmGzipFlagHcrc) != 0) {
        val expectedCrc16 = (headerCrc.value and 0xFFFFL).toInt()
        val lo = reader.readByteOrEof()
        val hi = reader.readByteOrEof()
        if (lo < 0 || hi < 0) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.TruncatedGzipStream,
                "Truncated gzip FHCRC field.",
            )
        }
        val actualCrc16 = lo or (hi shl 8)
        if (actualCrc16 != expectedCrc16) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.CorruptGzipStream,
                "Gzip header FHCRC mismatch.",
            )
        }
    }
}

private class BoundedJvmChannelReader(
    private val channel: ByteReadChannel,
    val buffer: ByteArray,
    initialCount: Int,
    initialWireBytes: Long,
    private val maxWireBytes: Long,
) {
    var pos: Int = 0
    var limit: Int = initialCount
    private var wireTotal: Long = initialWireBytes

    suspend fun ensureBuffered(): Boolean {
        while (pos >= limit) {
            currentCoroutineContext().ensureActive()
            val count = readBoundedWireChunkJvm(
                channel = channel,
                buffer = buffer,
                offset = 0,
                maxCount = buffer.size,
                wireTotal = wireTotal,
                maxWireBytes = maxWireBytes,
            )
            if (count < 0) return false
            if (count == 0) continue
            wireTotal += count.toLong()
            pos = 0
            limit = count
        }
        return true
    }

    suspend fun readByteOrEof(): Int {
        if (!ensureBuffered()) return -1
        return buffer[pos++].toInt() and 0xFF
    }

    suspend fun readExact(dst: ByteArray, offset: Int, length: Int): Boolean {
        var written = 0
        while (written < length) {
            if (!ensureBuffered()) return false
            val available = limit - pos
            val copyCount = minOf(available, length - written)
            buffer.copyInto(
                destination = dst,
                destinationOffset = offset + written,
                startIndex = pos,
                endIndex = pos + copyCount,
            )
            pos += copyCount
            written += copyCount
        }
        return true
    }

    fun rewind(byteCount: Int) {
        require(byteCount in 0..limit) { "Invalid rewind count $byteCount for buffer limit $limit." }
        pos = limit - byteCount
    }

    suspend fun hasTrailingByte(): Boolean {
        if (pos < limit) return true
        val probe = ByteArray(1)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = channel.readAvailable(probe, 0, 1)
            if (count < 0) return false
            if (count > 0) return true
        }
    }
}

private suspend fun readBoundedWireChunkJvm(
    channel: ByteReadChannel,
    buffer: ByteArray,
    offset: Int,
    maxCount: Int,
    wireTotal: Long,
    maxWireBytes: Long,
): Int {
    val remainingWire = maxWireBytes - wireTotal
    val toRead = minOf(maxCount.toLong(), remainingWire + 1L).toInt()
    val count = channel.readAvailable(buffer, offset, toRead)
    if (count > 0 && count.toLong() > remainingWire) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.WireSizeExceeded,
            "Downloaded payload exceeds wire size limit ($maxWireBytes bytes).",
        )
    }
    return count
}

private fun readTrailerUInt32Le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
