@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.posix.memset
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_NEED_DICT
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream_s

private const val NativeStreamBufferBytes: Int = 64 * 1024
private const val NativeGzipWindowBits: Int = 31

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
    val input = ByteArray(NativeStreamBufferBytes)
    if (mode == KodexDistributionStreamMode.RawOnly) {
        streamRawNative(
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
        val count = readBoundedWireChunk(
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

    val hasGzipMagic = first == 2 && input[0] == 0x1F.toByte() && input[1] == 0x8B.toByte()
    if (hasGzipMagic) {
        inflateGzipNative(
            channel = channel,
            input = input,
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
        streamRawNative(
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

private suspend fun streamRawNative(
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
        val count = readBoundedWireChunk(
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

private suspend fun inflateGzipNative(
    channel: ByteReadChannel,
    input: ByteArray,
    initialCount: Int,
    initialWireBytes: Long,
    maxWireBytes: Long,
    maxDecodedBytes: Long,
    consume: suspend (ByteArray, Int) -> Unit,
) = memScoped {
    val stream = alloc<z_stream_s>()
    memset(stream.ptr, 0, sizeOf<z_stream_s>().convert())
    if (inflateInit2(stream.ptr, NativeGzipWindowBits) != Z_OK) {
        throw KodexDistributionStreamException(
            KodexDistributionStreamFailureKind.CorruptGzipStream,
            "Could not initialize gzip decoder.",
        )
    }
    try {
        val output = ByteArray(NativeStreamBufferBytes)
        var wireTotal = initialWireBytes
        var decodedTotal = 0L
        var count = initialCount
        var finished = false

        while (count >= 0) {
            currentCoroutineContext().ensureActive()
            if (count > 0) {
                if (finished) {
                    throw KodexDistributionStreamException(
                        KodexDistributionStreamFailureKind.TrailingBytes,
                        "Trailing bytes after gzip binary stream.",
                    )
                }
                var inOffset = 0
                var draining = true
                while (draining) {
                    currentCoroutineContext().ensureActive()
                    val remainingDecoded = maxDecodedBytes - decodedTotal
                    val outCapacity = minOf(output.size.toLong(), remainingDecoded + 1L).toInt()
                    val availInBefore = count - inOffset
                    var status = 0
                    var availInAfter = 0u
                    var availOutAfter = 0u
                    // Keep GC buffer pins strictly synchronous around C inflate(), never across suspend consume().
                    input.usePinned { source ->
                        output.usePinned { destination ->
                            stream.next_in = if (availInBefore > 0) {
                                source.addressOf(inOffset).reinterpret<UByteVar>()
                            } else {
                                null
                            }
                            stream.avail_in = availInBefore.toUInt()
                            stream.next_out = destination.addressOf(0).reinterpret<UByteVar>()
                            stream.avail_out = outCapacity.toUInt()
                            status = inflate(stream.ptr, Z_NO_FLUSH)
                            availInAfter = stream.avail_in
                            availOutAfter = stream.avail_out
                        }
                    }
                    val consumed = availInBefore - availInAfter.toInt()
                    val produced = outCapacity - availOutAfter.toInt()
                    inOffset += consumed

                    if (produced.toLong() > remainingDecoded) {
                        throw KodexDistributionStreamException(
                            KodexDistributionStreamFailureKind.DecodedSizeExceeded,
                            "Decoded binary exceeds expected size ($maxDecodedBytes bytes).",
                        )
                    }
                    if (produced > 0) {
                        decodedTotal += produced.toLong()
                        consume(output, produced)
                    }
                    when (status) {
                        Z_STREAM_END -> {
                            if (inOffset < count) {
                                throw KodexDistributionStreamException(
                                    KodexDistributionStreamFailureKind.TrailingBytes,
                                    "Trailing bytes after gzip binary stream.",
                                )
                            }
                            finished = true
                            draining = false
                        }
                        Z_OK -> {
                            if (produced == 0 && consumed == 0) {
                                throw KodexDistributionStreamException(
                                    KodexDistributionStreamFailureKind.CorruptGzipStream,
                                    "Gzip decoder stalled without making progress.",
                                )
                            }
                            draining = availInAfter > 0u || availOutAfter == 0u
                        }
                        Z_BUF_ERROR -> {
                            if (availInAfter == 0u) {
                                draining = false
                            } else {
                                throw KodexDistributionStreamException(
                                    KodexDistributionStreamFailureKind.CorruptGzipStream,
                                    "Incomplete or corrupt gzip binary stream.",
                                )
                            }
                        }
                        Z_NEED_DICT -> throw KodexDistributionStreamException(
                            KodexDistributionStreamFailureKind.CorruptGzipStream,
                            "Preset dictionary is not supported in gzip binary stream.",
                        )
                        else -> throw KodexDistributionStreamException(
                            KodexDistributionStreamFailureKind.CorruptGzipStream,
                            "Invalid gzip binary stream (zlib status $status).",
                        )
                    }
                }
            }
            if (finished) {
                val probe = channel.readAvailable(input, 0, 1)
                if (probe < 0) break
                if (probe > 0) {
                    throw KodexDistributionStreamException(
                        KodexDistributionStreamFailureKind.TrailingBytes,
                        "Trailing bytes after gzip binary stream.",
                    )
                }
                count = 0
            } else {
                count = readBoundedWireChunk(
                    channel = channel,
                    buffer = input,
                    offset = 0,
                    maxCount = input.size,
                    wireTotal = wireTotal,
                    maxWireBytes = maxWireBytes,
                )
                if (count > 0) wireTotal += count.toLong()
            }
        }
        if (!finished) {
            throw KodexDistributionStreamException(
                KodexDistributionStreamFailureKind.TruncatedGzipStream,
                "Truncated gzip binary stream.",
            )
        }
    } finally {
        inflateEnd(stream.ptr)
    }
}

private suspend fun readBoundedWireChunk(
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
